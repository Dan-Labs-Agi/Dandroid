package com.dandroid.agent

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import com.dandroid.agent.safety.SafetyPolicy
import com.dandroid.agent.vault.Placeholders
import com.dandroid.agent.vault.Vault
import com.dandroid.agent.voice.LocalVoice
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import java.io.File
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import com.dandroid.MainActivity
import com.dandroid.R
import com.dandroid.skydive.SkydiveGesture
import com.dandroid.skydive.SkydiveOverlays
import com.dandroid.skydive.SkydiveWindows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owns one offline task: screen capture, the local Sico model and the action loop. */
class AgentForeground : Service() {
    companion object {
        private const val TAG = "DandroidAgent"
        const val EXTRA_PROJECTION = "projection"
        const val EXTRA_TASK = "task"
        /** The task came from speech, so the result is spoken back. */
        const val EXTRA_SPOKEN = "spoken"
        /** Benchmark run id; each run writes one JSONL file under filesDir/bench. */
        const val EXTRA_RUN = "run"
        private const val NOTIFICATION = 2
        private val current = MutableStateFlow<AgentForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var screen: ScreenSource? = null
    private var overlays: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private val lock = LockGate()
    private var lockReceiver: BroadcastReceiver? = null
    private var spoken = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end("Stopped"); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val data = intent?.getParcelableExtra(EXTRA_PROJECTION, Intent::class.java)
        val task = intent?.getStringExtra(EXTRA_TASK)?.trim()
        val ax = SkydiveWindows.instance
        if (task.isNullOrEmpty() || ax == null) { stopSelf(); return START_NOT_STICKY }

        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("agent", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION, notification(getString(R.string.offline_active), task),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        current.value = this
        spoken = intent.getBooleanExtra(EXTRA_SPOKEN, false)

        // plan2 P1: a lock pauses the task instead of ending it.
        if (ScreenReader.locked(ax)) lock.lock()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, event: Intent) {
                when (event.action) {
                    Intent.ACTION_SCREEN_OFF -> { lock.lock(); notify(getString(R.string.agent_paused_locked), task) }
                    // SCREEN_ON covers phones with no secure lock, where USER_PRESENT may not follow.
                    Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_ON -> if (!ScreenReader.locked(ax)) {
                        lock.unlock(); notify(getString(R.string.offline_active), task)
                    }
                }
            }
        }
        registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }, RECEIVER_NOT_EXPORTED)
        lockReceiver = receiver

        try {
            val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            // DeepSeek-only build. The cloud brain is the only brain: the local Sico model is never
            // loaded and is never a fallback. No base URL means the task refuses to start, because a
            // quiet fallback would make every number this build produces meaningless.
            val cloud = CloudExecutor.fromPrefs(ax) {
                withContext(Dispatchers.Main) {
                    val info = ScreenReader.read(ax)
                    buildString {
                        append("app: ").append(info.pkg ?: "unknown").append('\n')
                        append(info.joined.take(6000).ifBlank { "(no readable text on screen)" })
                    }
                }
            }
            if (cloud == null) {
                Log.e(TAG, "no cloud brain configured; refusing to run")
                status(CloudExecutor.NOT_SET)
                end(CloudExecutor.NOT_SET)
                return START_NOT_STICKY
            }
            // Pixels are optional for a text brain: a granted projection is used when it exists, and
            // the accessibility tree alone drives the run when it does not.
            val source = data?.let { grant ->
                runCatching {
                    getSystemService(MediaProjectionManager::class.java)!!.getMediaProjection(Activity.RESULT_OK, grant)
                }.getOrNull()?.let { p -> ScreenSource(this, p, bounds.width(), bounds.height()).also { screen = it } }
            }
            val shown = SkydiveOverlays(ax, 6500).also { overlays = it }
            val touch = SkydiveGesture(ax, bounds, shown, 10_000).also { gesture = it }
            val executor = ActionExecutor(ax, touch, bounds)
            val runId = intent?.getStringExtra(EXTRA_RUN)?.trim().orEmpty()
                .ifEmpty { "run-" + System.currentTimeMillis() }
            Bench.start(this, runId)
            val taskStarted = System.currentTimeMillis()
            var steps = 0
            scope.launch {
                val outcome = try {
                    shown.connected(false)
                    ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                    if (source != null) source.settle() else delay(600)
                    Orchestrator(
                        sico = cloud,
                        snapshot = {
                            withContext(Dispatchers.IO) {
                                source?.snapshot() ?: File.createTempFile("cloud", ".bin", cacheDir)
                            }
                        },
                        // With no pixels, progress is measured on the tree: same text, same screen.
                        // Non-suspend by contract, and the orchestrator already runs on Main.
                        fingerprint = { ScreenReader.read(ax).joined.hashCode().toLong() },
                        execute = { action ->
                            shown.targetChanged(runCatching { ax.target() }.getOrNull() != null)
                            executor.execute(action)
                        },
                        settle = { if (source != null) source.settle() else delay(600) },
                        report = ::status,
                        // plan2 P3-P6: every action is checked against the screen as read on the phone.
                        // The same read feeds the benchmark: a click with no node under it is a
                        // hallucinated element, and an action equal to the previous one is a loop.
                        guard = { prediction ->
                            withContext(Dispatchers.Main) {
                                val info = ScreenReader.read(ax)
                                val target = point(prediction.action)
                                val label = target?.let { (x, y) -> ScreenReader.labelAt(ax, bounds, x, y) }
                                steps += 1
                                Bench.step(
                                    this@AgentForeground, runId, task, steps, prediction.ms,
                                    cloud.lastPromptTokens, cloud.lastCompletionTokens,
                                    prediction.action.toString(), prediction.summary,
                                    target == null || label != null,
                                )
                                SafetyPolicy.check(prediction.action, info, label, prediction.summary)
                            }
                        },
                        // Started from the accessibility service's context, which may open activities from the background.
                        confirm = { reason -> ConfirmActivity.ask(ax, reason).also { if (it) source?.settle() } },
                        awaitUsable = {
                            lock.await().also { if (it == Orchestrator.Gate.RESUMED) { status(getString(R.string.agent_resumed)); source?.settle() } }
                        },
                    ).run(task + vaultHint())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e(TAG, "Task failed", e)
                    Orchestrator.Outcome.Stopped(e.message ?: e.javaClass.simpleName)
                }
                Bench.task(
                    this@AgentForeground, runId, task,
                    when (outcome) {
                        is Orchestrator.Outcome.Done -> "Done"
                        Orchestrator.Outcome.Infeasible -> "Infeasible"
                        is Orchestrator.Outcome.Stopped -> "Stopped"
                        is Orchestrator.Outcome.HandedOff -> "HandedOff"
                    },
                    steps, System.currentTimeMillis() - taskStarted, ScreenReader.read(ax).joined,
                )
                end(when (outcome) {
                    is Orchestrator.Outcome.Done -> outcome.answer ?: getString(R.string.offline_done)
                    Orchestrator.Outcome.Infeasible -> getString(R.string.offline_infeasible)
                    is Orchestrator.Outcome.Stopped -> outcome.reason
                    is Orchestrator.Outcome.HandedOff -> getString(R.string.agent_handoff, outcome.reason)
                })
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not start offline task", e)
            end("Could not start screen capture")
        }
        return START_NOT_STICKY
    }

    private fun status(text: String) {
        scope.launch { overlays?.announce(text) }
        MainActivity.update(text)
    }

    private fun notification(title: String, text: String): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "agent").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(title).setContentText(text).setContentIntent(stop).setOngoing(true).build()
    }

    private fun notify(title: String, text: String) =
        getSystemService(NotificationManager::class.java)!!.notify(NOTIFICATION, notification(title, text))

    /** Vault labels (never values) Sico may use, only while the vault is unlocked (plan2 P9). */
    private fun vaultHint(): String {
        if (!Vault.isUnlocked(this)) return ""
        return Placeholders.hint(Vault.entries(this).map { it.id to "${it.label} (${it.kind.name.lowercase()})" })
    }

    private fun point(action: Action): Pair<Int, Int>? = when (action) {
        is Action.Click -> action.x to action.y
        is Action.DoubleTap -> action.x to action.y
        is Action.LongPress -> action.x to action.y
        else -> null
    }

    fun end(reason: String? = null) {
        if (active !== this) { stopSelf(); return }
        current.value = null
        lockReceiver?.let { runCatching { unregisterReceiver(it) } }
        lockReceiver = null
        // A spoken task gets a spoken answer, on the phone, unless it could carry a secret.
        if (spoken && !reason.isNullOrBlank()) LocalVoice.speakIfSafe(applicationContext, reason)
        scope.cancel()
        gesture?.cancel()
        overlays?.close()
        runCatching { screen?.close() }
        reason?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        MainActivity.update(reason.orEmpty())
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { end(); super.onDestroy() }
}
