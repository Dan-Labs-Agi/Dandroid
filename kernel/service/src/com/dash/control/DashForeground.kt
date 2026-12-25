package com.dash.control

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PointF
import android.graphics.Rect
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import com.dash.MainActivity
import com.dash.R
import com.dash.StartWidget
import com.dash.agent.Action
import com.dash.agent.ActionExecutor
import com.dash.agent.ConfirmActivity
import com.dash.agent.Element
import com.dash.agent.Elements
import com.dash.agent.Plan
import com.dash.agent.PlanPhone
import com.dash.agent.PlanResult
import com.dash.agent.PlanRunner
import com.dash.agent.PlanScreen
import com.dash.agent.ScreenReader
import com.dash.agent.safety.CloudGate
import com.dash.agent.safety.Place
import com.dash.agent.safety.SafetyPolicy
import com.dash.agent.vault.VaultFill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

class DashForeground : android.app.Service() {
    companion object {
        private val current = MutableStateFlow<DashForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
        /** Called on the main thread when a typed-task session ends: (task, failure reason or null, last status label). */
        var onTaskEnded: ((String, String?, String?) -> Unit)? = null
        /** Called on the main thread with each status label the agent shows during a typed task. */
        var onTaskLabel: ((String) -> Unit)? = null
        /** Called on the main thread after each successful tap, typing, key press or swipe of a typed task. */
        var onTaskAction: ((String) -> Unit)? = null
        private const val CHANGED = "The screen changed. Check the newest picture and try again."
        private const val GONE = "That button is no longer on the screen. Check the newest list and picture."
        private const val CONFIRM_SETTLE_MS = 600L
        private const val SETTLE_MS = 300L
        private const val SETTLE_MAX_MS = 1_500L
    }
    private var taskText = ""
    private var lastLabel: String? = null
    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy { JSONObject(assets.open("dash/timing.json").bufferedReader()
        .use { it.readText() }) }
    private val transport get() = timing.getJSONObject("transport")
    val handshake get() = transport.getInt("skydiveHandshakeMs")
    private val deadline = Runnable { end("Connection timed out") }
    private val start = SystemClock.elapsedRealtime()
    private lateinit var ax: DashWindows
    private lateinit var screen: Rect
    private var controls: DashOverlays? = null
    private var gesture: DashGesture? = null
    private var peer: DashPeer? = null
    private var target: DashWindows.Target? = null
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var count = 0
    // Use the encoder clock. Main-thread delivery can batch several callbacks.
    private var secondStart = 0L
    private var inSecond = 0
    private var peak = 0
    /** DEMO MOCK: started from the Offline toggle; see [OfflineMock]. */
    var mock = false
        private set
    private var mockStep = 0
    private var lastActionAt = 0L
    /** When the last long (step) hold released, or 0 once its follow-up action has run. */
    private var heldStepAt = 0L
    private val ACTIONS = setOf("click", "type_text", "press_key")
    @Volatile var generation = -1L
        private set
    /**
     * True while the phone is locked. The session stays open and the voice conversation keeps
     * going, but phone control is off: [DashWindows.target] refuses the lock screen, so
     * [observe] drops the input generation and every command and frame is rejected until unlock.
     * Dash never unlocks the phone; the user does (plan2 P1, online mode).
     */
    @Volatile var paused = false
        private set
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> pause()
                // SCREEN_ON covers phones without a secure lock, where USER_PRESENT may not follow.
                Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_ON ->
                    if (!getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked) resume()
            }
        }
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val task = intent?.getStringExtra("task")
        val access = DashWindows.instance
        if (access == null || task == null || projection == null) { stopSelf(); return START_NOT_STICKY }
        ax = access
        taskText = task
        mock = OfflineMock.ENABLED && intent.getBooleanExtra(OfflineMock.EXTRA, false)
        val provider = LiveProvider.current(this)
        Log.i("Dash", "Session start: ${provider.name} mock offline=$mock voice=${task.isEmpty()}")
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val audio = if (task.isEmpty()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        startForeground(1, if (mock) note(getString(R.string.offline_active), task)
            else note(getString(R.string.session_active), "Tap to stop sharing and control"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or audio)
        current.value = this
        registerReceiver(locked, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }, RECEIVER_NOT_EXPORTED)
        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = DashOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"))
            gesture = DashGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(if (mock) R.string.offline_loading else R.string.connecting))
            StartWidget.refresh(this)
            check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            peer = DashPeer(this, provider, task, projection, screen.width() to screen.height()).also { it.start() }
            main.postDelayed(deadline, handshake.toLong())
            // Held steps make a mocked task several times slower, so it gets a longer session cap.
            main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) },
                transport.getLong("skydiveCallMs") * if (mock) 3 else 1)
        } catch (_: Exception) { end("Could not start screen sharing. Check app control and try again.") }
        return START_NOT_STICKY
    }

    private fun note(title: String, text: String): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(title).setContentText(text).setContentIntent(stop).setOngoing(true).build()
    }

    private fun pause() {
        if (active !== this || paused) return
        paused = true
        observe() // locked: target() is null, so input is interrupted and every command refused
        getSystemService(NotificationManager::class.java)!!
            .notify(1, note(getString(R.string.session_paused_title), getString(R.string.session_paused_text)))
        MainActivity.update(getString(R.string.session_paused_title))
        Log.i("Dash", "Paused: phone locked")
    }

    private fun resume() {
        if (active !== this || !paused) return
        paused = false
        observe() // unlocked: a fresh input generation, so only new pictures and commands count
        getSystemService(NotificationManager::class.java)!!
            .notify(1, note(getString(R.string.session_active), "Tap to stop sharing and control"))
        MainActivity.update(getString(R.string.listening))
        Log.i("Dash", "Resumed after unlock")
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        main.removeCallbacks(deadline)
        controls?.connected(voice)
        MainActivity.update(getString(if (voice) R.string.listening else if (mock) R.string.offline_ready_mock else R.string.working))
        observe()
        Log.i("Dash", "Connected in ${SystemClock.elapsedRealtime()-start} ms")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            // The gesture mapper shares this Rect. Invalidate old coordinates even
            // when the same app and focused view survive rotation.
            screen.set(bounds)
            w = 0
            h = 0
            peer?.resize(bounds.width() to bounds.height())
        }
        controls?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
        peer?.interrupt()
    }

    fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this || epoch != generation || epoch < 0) return false
        // The encoder can still have a picture from the previous orientation queued.
        if ((width > height) != (screen.width() > screen.height())) return false
        if (w != 0 && (w != width || h != height)) {
            end("Video resolution changed")
            return false
        }
        w = width
        h = height
        if (stamp - secondStart >= 1000) {
            secondStart = stamp
            inSecond = 0
        }
        peak = maxOf(peak, ++inSecond)
        if (++count == 1) Log.i("Dash", "First picture ${w}x$h in ${SystemClock.elapsedRealtime()-start} ms")
        return true
    }

    fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (mock && isFollowUp(method)) {
            val wait = OfflineMock.followUpDelayMs()
            Log.i("Dash", "Mock offline: short hold for $method, $wait ms")
            main.postDelayed({ run(method, p, done) }, wait)
            return
        }
        if (mock && holdsStep(method, p)) {
            val wait = OfflineMock.stepDelayMs()
            val step = ++mockStep
            controls?.announce(getString(R.string.offline_thinking, step))
            MainActivity.update(getString(R.string.offline_thinking, step))
            Log.i("Dash", "Mock offline: holding step $step ($method) for $wait ms")
            // Only a held cursor/label move earns its tap a short follow-up hold.
            main.postDelayed({
                heldStepAt = if (method in ACTIONS) 0L else SystemClock.elapsedRealtime()
                run(method, p, done)
            }, wait)
            return
        }
        run(method, p, done)
    }

    /**
     * DEMO MOCK: the tap, typing or key press that follows a held step (cursor already on the
     * target) waits only briefly. A second long hold would let the cloud's screenshot expire.
     */
    private fun isFollowUp(method: String): Boolean {
        val held = heldStepAt
        if (held == 0L || method !in ACTIONS) return false
        val now = SystemClock.elapsedRealtime()
        heldStepAt = 0L
        if (now - held > OfflineMock.FOLLOW_UP_WINDOW_MS) return false
        lastActionAt = now
        return true
    }

    /**
     * DEMO MOCK: the first command of every step waits like a local model would, labels and cursor
     * moves included, so nothing shows before the gap. Drag phases are the one exception: the JS side
     * runs a 10 s hold watchdog over them, and holding them would cancel the drag.
     */
    private fun holdsStep(method: String, p: JSONObject): Boolean {
        if (method == "drag" && p.optString("phase").isNotEmpty()) return false
        val now = SystemClock.elapsedRealtime()
        val sameStep = now - lastActionAt < OfflineMock.SAME_STEP_MS
        lastActionAt = now
        return !sameStep
    }

    private fun run(method: String, p: JSONObject, reply: (Boolean) -> Unit) {
        val acting = taskText.isNotEmpty() && (method in setOf("click", "type_text", "press_key") ||
            (method == "drag" && p.optString("phase").let { it == "up" || it.isEmpty() }))
        val done: (Boolean) -> Unit = if (!acting) reply else { ok ->
            reply(ok)
            if (ok) main.post { runCatching { onTaskAction?.invoke(method) } }
        }
        if (active !== this) return done(false)
        if (mock) lastActionAt = SystemClock.elapsedRealtime()
        if (method == "drag" && p.optString("phase") == "cancel") {
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        observe()
        val window = target ?: return done(false)
        if (p.optLong("input_window", -1) != generation || w == 0) return done(false)
        // Shortcuts and typing can start an action without moving the pointer.
        if (method == "press_key" || method == "type_text") controls?.dismissGreeting()
        try {
            when (method) {
                "skydive_label" -> {
                    lastLabel = p.getString("text")
                    if (taskText.isNotEmpty()) runCatching { onTaskLabel?.invoke(p.getString("text")) }
                    done(controls?.announce(p.getString("text")) == true)
                }
                "skydive_ink" -> done(controls?.draw(p, w, h) == true)
                "type_text" -> done(DashEditor.apply(ax, window, p, p.getString("text")))
                "press_key" -> done(when (p.getString("key").lowercase()) {
                    "back","esc","escape","browser_back","browserback","alt+left" ->
                        ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "spotlight" -> {
                        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                        val pkg = home?.activityInfo?.packageName ?: return done(false)
                        ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    }
                    else -> DashEditor.apply(ax, window, p, null)
                })
                else -> gesture!!.apply(method, p, w, h, done)
            }
        } catch (_: Exception) { done(false) }
    }

    internal class Checked(val sensitivity: CloudGate.Sensitivity, val elements: List<Element>)

    /** Whether the current screen may be sent to a model that asks for pictures, and its buttons. Unsure means no. */
    internal suspend fun look(): Checked = withContext(Dispatchers.Default) {
        var seen: ScreenReader.Seen? = null
        val sensitivity = CloudGate.judge(SystemClock.elapsedRealtime(), VaultFill.lastFillAt) {
            ScreenReader.look(ax, Rect(screen)).also { seen = it }.info
        }
        Checked(sensitivity, seen?.elements.orEmpty())
    }

    /** Waits until windows, keyboard and focus have been still for a moment. */
    internal suspend fun settle() {
        val start = SystemClock.elapsedRealtime()
        var last = generation
        var since = start
        while (true) {
            delay(50)
            val now = SystemClock.elapsedRealtime()
            if (generation != last) { last = generation; since = now }
            if (now - start >= SETTLE_MAX_MS || now - since >= SETTLE_MS) return
        }
    }

    /**
     * Runs one action for a model that calls functions. [seen] is the last picture it got, and
     * [button] the name of what it wants to touch, which beats its guess of where that is.
     * Every rule here comes from the phone's own reading of the screen, never from the model.
     */
    internal suspend fun act(wanted: Action, note: String, button: String, seen: Picture?): ActResult = withContext(Dispatchers.Main) {
        fun refuse(why: String) = ActResult(why)
        if (active !== this@DashForeground) return@withContext refuse("The session ended")
        if (paused) return@withContext refuse("The phone is locked. Wait for the owner to unlock it.")
        observe()
        val leaving = wanted == Action.Home || wanted == Action.Back || wanted == Action.Wait
        if (!leaving && seen?.window != generation) return@withContext refuse(CHANGED)
        if (note.isNotEmpty()) {
            lastLabel = note
            if (taskText.isNotEmpty()) runCatching { onTaskLabel?.invoke(note) }
            controls?.announce(note)
        }
        val now = read()
        // Reading takes a moment, and the screen may have moved on.
        if (active !== this@DashForeground) return@withContext refuse("The session ended")
        if (!leaving && seen?.window != generation) return@withContext refuse(CHANGED)
        var action = aim(wanted, button, seen, now) ?: return@withContext refuse(GONE)
        val before = touched(action)
        when (val verdict = SafetyPolicy.check(action, now.info, before?.label, note, before?.place ?: Place.BUTTON)) {
            is SafetyPolicy.Verdict.Deny -> return@withContext refuse(verdict.reason)
            is SafetyPolicy.Verdict.Confirm -> {
                val app = target?.app
                if (!ConfirmActivity.ask(ax, verdict.reason)) return@withContext refuse("The owner said no")
                delay(CONFIRM_SETTLE_MS)
                if (active !== this@DashForeground) return@withContext refuse("The session ended")
                observe()
                // The owner approved this button, so it must still be the one under the tap.
                action = aim(wanted, button, seen, read()) ?: return@withContext refuse(CHANGED)
                if (target == null || target?.app != app || touched(action) != before) return@withContext refuse(CHANGED)
            }
            SafetyPolicy.Verdict.Allow -> Unit
        }
        val touch = gesture ?: return@withContext refuse("The session ended")
        if (!ActionExecutor(ax, touch, screen).execute(action)) return@withContext refuse("The phone refused that action here")
        if (taskText.isNotEmpty()) runCatching { onTaskAction?.invoke(when (action) {
            is Action.InputText -> "type_text"
            is Action.Drag, is Action.Scroll -> "drag"
            is Action.Click, is Action.DoubleTap, is Action.LongPress -> "click"
            else -> "press_key"
        }) }
        ActResult(null)
    }

    /** Runs a plan with several cursors. [PlanRunner] holds the rules; this only reads, shows and presses. */
    internal suspend fun run(plan: Plan, seen: Picture?, stopped: () -> Boolean): PlanResult = withContext(Dispatchers.Main) {
        if (plan.note.isNotEmpty()) {
            lastLabel = plan.note
            if (taskText.isNotEmpty()) runCatching { onTaskLabel?.invoke(plan.note) }
            controls?.announce(plan.note)
        }
        val phone = object : PlanPhone {
            private var last: ScreenReader.Seen? = null
            override val stopped get() = active !== this@DashForeground || stopped()

            override suspend fun read(): PlanScreen? {
                if (active !== this@DashForeground || paused) return null
                observe()
                if (target == null) return null
                val window = generation
                // A press may have just changed the screen, so an old copy of it won't do.
                ax.clearCache()
                val now = this@DashForeground.read().also { last = it }
                observe()
                // A window that opened meanwhile gets a number no picture has, so the plan stops.
                return PlanScreen(now.info, now.elements, if (generation == window) window else -1,
                    field = target?.let { it.editor != null || it.input != null } == true)
            }

            override suspend fun point(cursors: List<Pair<String, Pair<Int, Int>>>) {
                val travel = controls?.crew(cursors.map { (name, at) -> name to PointF(
                    screen.left + at.first * screen.width() / 1000f, screen.top + at.second * screen.height() / 1000f) })
                delay(travel ?: 0)
            }

            override suspend fun press(cursor: String, element: Element): Boolean {
                if (active !== this@DashForeground || paused || target == null) return false
                val node = last?.node(element) ?: return false
                controls?.crewPress(cursor)
                val ok = withContext(Dispatchers.Default) { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                if (ok && taskText.isNotEmpty()) runCatching { onTaskAction?.invoke("click") }
                return ok
            }

            override suspend fun app(name: String): String? = withContext(Dispatchers.Default) {
                val icons = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                Elements.app(packageManager.queryIntentActivities(icons, 0).filter { it.activityInfo.packageName != packageName }
                    .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }, name)
            }

            override suspend fun open(pkg: String): Boolean {
                if (active !== this@DashForeground || paused) return false
                val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
                controls?.crewLeave()
                return runCatching { ax.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)) }.isSuccess
            }

            override suspend fun type(text: String) = edit("type_text") { DashEditor.apply(ax, it, JSONObject(), text) }

            // In a chat, Enter can send. A search field says that is what its Enter key does.
            override suspend fun search() = edit("press_key") {
                val action = ax.inputMethod?.currentInputEditorInfo?.let { info -> info.imeOptions and EditorInfo.IME_MASK_ACTION }
                (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_GO) &&
                    DashEditor.apply(ax, it, JSONObject().put("key", "enter"), null)
            }

            private fun edit(method: String, change: (DashWindows.Target) -> Boolean): Boolean {
                if (active !== this@DashForeground || paused) return false
                observe()
                val field = target ?: return false
                val ok = runCatching { change(field) }.getOrDefault(false)
                if (ok && taskText.isNotEmpty()) runCatching { onTaskAction?.invoke(method) }
                return ok
            }
        }
        try { PlanRunner(phone).run(plan, seen?.window) } finally { controls?.crewLeave() }
    }

    private suspend fun read() = withContext(Dispatchers.Default) { ScreenReader.look(ax, Rect(screen)) }

    private fun point(action: Action): Pair<Int, Int>? = when (action) {
        is Action.Click -> action.x to action.y
        is Action.DoubleTap -> action.x to action.y
        is Action.LongPress -> action.x to action.y
        else -> null
    }

    /** Moves a tap onto the button it names. Null when the model saw that button and it is gone now. */
    private fun aim(action: Action, button: String, seen: Picture?, now: ScreenReader.Seen): Action? {
        val (x, y) = point(action) ?: return action
        val found = Elements.find(now.elements, button, x, y)
            ?: return if (seen != null && Elements.named(seen.elements, button)) null else action
        val (toX, toY) = Elements.aim(now.elements, found, x, y)
        return when (action) {
            is Action.Click -> action.copy(x = toX, y = toY)
            is Action.DoubleTap -> action.copy(x = toX, y = toY)
            is Action.LongPress -> action.copy(x = toX, y = toY)
            else -> action
        }
    }

    private suspend fun touched(action: Action): ScreenReader.Touched? {
        val (x, y) = point(action) ?: return null
        return withContext(Dispatchers.Default) { ScreenReader.touchedAt(ax, Rect(screen), x, y) }
    }

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false,
            serverReason: String? = null) {
        if (active !== this) return
        current.value = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        unregisterReceiver(locked)
        peer?.close()
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("Dash", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null && count > 0) StartWidget.sessionCompleted(this)
        if (accessDenied) {
            Log.i("Dash", "Skydive access denied by the service: ${serverReason ?: "no reason given"}")
            MainActivity.dashDenied(serverReason)
            // We sent the user home for startup. Don't interrupt another app
            // if they moved on while waiting for the server.
            runCatching {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val launcher = packageManager.resolveActivity(home, 0)?.activityInfo?.packageName
                if (launcher != null && ax.target()?.app == launcher) {
                    ax.startActivity(Intent(ax, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }.onFailure { Log.w("Dash", "Could not return to Dash") }
        } else MainActivity.update(reason.orEmpty())
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown && !accessDenied) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("Dash", "$message · $count usable frames · peak $peak in one second")
        if (taskText.isNotEmpty()) runCatching { onTaskEnded?.invoke(taskText, reason, lastLabel) }
            .onFailure { Log.w("Dash", "Task-end listener failed", it) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(); super.onDestroy() }
}
