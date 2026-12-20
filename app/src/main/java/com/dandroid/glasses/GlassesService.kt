package com.dandroid.glasses

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.dandroid.ChatLogin
import com.dandroid.MainActivity
import com.dandroid.R
import com.dandroid.agent.AgentForeground
import com.dandroid.skydive.OfflineMock
import com.dandroid.skydive.SkydiveForeground
import com.dandroid.skydive.SkydiveWindows
import kotlinx.coroutines.*
import kotlin.math.log10

// Review hands the activity this same revocable request, never a fresh 90-second window.
internal class PhoneTask(val text: String, val auto: Boolean = false, private val now: () -> Long = SystemClock::elapsedRealtime) {
    companion object { const val LIFETIME_MS = 90_000L }

    private enum class Stage { PENDING, REQUESTED, DISPLAYED, APPROVED }
    private var stage = Stage.PENDING
    private val expiresAt = now() + LIFETIME_MS
    val cancellation = CancellationSignal()
    val valid get() = !cancellation.isCanceled && now() < expiresAt
    val pendingText get() = if ((stage == Stage.PENDING || stage == Stage.REQUESTED) && valid) text else null
    val approvedText get() = if (stage == Stage.APPROVED && valid) text else null

    fun requestReview(): Boolean {
        if (stage != Stage.PENDING || !valid) return false
        stage = Stage.REQUESTED
        return true
    }

    fun takeReview(): PhoneTask? {
        if (stage != Stage.REQUESTED || !valid) return null
        stage = Stage.DISPLAYED
        return this
    }

    fun approve(): Boolean {
        if (stage != Stage.DISPLAYED || !valid) return false
        stage = Stage.APPROVED
        return true
    }
}

private val WAKE = Regex("^\\s*(hey|hi|okay|ok)?[ ,]*(dani|danny|dany|daniel|dan)\\b[ ,.!?]*", RegexOption.IGNORE_CASE)
private val STEP_PHRASES = listOf("Okay, done.", "Done, next.", "Okay, got it.", "Done.")
// Words that never make a phone request on their own: greetings, fillers, the glasses' name.
private val FILLERS = setOf("hey", "hi", "hello", "hallo", "ok", "okay", "yes", "yeah", "yep", "no", "nope", "thanks",
    "thank", "you", "hmm", "hm", "uh", "um", "ah", "oh", "bye", "good", "morning", "night", "dani", "danny", "dany",
    "dan", "daniel", "so", "well", "right", "cool", "nice", "great", "the", "a", "and")
private val STOP_WORDS = Regex("^\\W*(please\\s+)?(stop|cancel|stop it|cancel it|that's enough|never ?mind)\\b", RegexOption.IGNORE_CASE)
private const val STUCK_MS = 60_000L

internal fun Conversation.beginIfAllowed(now: Long, keyword: Boolean, offlineSelected: Boolean, phoneBusy: Boolean) =
    !offlineSelected && !phoneBusy && begin(now, keyword)

/** Only this service owns GATT. A cloud conversation has a shorter lifetime than its BLE link. */
class GlassesService : Service(), GlassesLink.Listener, VoiceSocket.Listener {
    companion object {
        const val ACTION_CONNECT = "com.dandroid.glasses.CONNECT"
        const val EXTRA_ADDRESS = "address"
        private const val PREFS = "glasses"
        private const val KEY_ADDRESS = "address"

        /**
         * Reconnects the last glasses after the app process was killed (on realme, clearing Recents
         * kills it even mid-task). Called when Android restarts the accessibility service or the
         * app opens. Does nothing if the user disconnected the glasses themselves.
         */
        fun resume(context: Context) {
            if (current != null) return
            val address = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ADDRESS, null) ?: return
            runCatching {
                context.startForegroundService(Intent(context, GlassesService::class.java)
                    .setAction(ACTION_CONNECT).putExtra(EXTRA_ADDRESS, address))
                Log.i("DandroidGlasses", "Reconnecting the glasses after a restart")
            }.onFailure { Log.w("DandroidGlasses", "Couldn't reconnect the glasses: ${it.javaClass.simpleName}") }
        }
        private const val STOP = "com.dandroid.glasses.STOP"
        private const val END = "com.dandroid.glasses.END"
        private const val CHANNEL = "dan_glasses"
        private const val NOTE = 23
        var current: GlassesService? = null; private set
    }

    interface Ui { fun onStateChanged() }
    inner class LocalBinder : Binder() { val service get() = this@GlassesService }
    private val binder = LocalBinder()
    override fun onBind(intent: Intent?) = binder
    var ui: Ui? = null
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val conversation = Conversation()
    private val login by lazy { ChatLogin(applicationContext) }
    private val settings by lazy { VoiceSettings(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private lateinit var link: GlassesLink
    private lateinit var power: PowerManager.WakeLock
    private var address: String? = null
    private var draining = false
    private var foreground = false
    private var detector: HeyDani? = null
    private var detectorReady = false
    private var session: VoiceSocket? = null
    private var opening: Job? = null
    private val duplex = DuplexGate()
    private var proposal: PhoneTask? = null
    private var lastUi = 0L
    val running get() = address != null
    val glassesConnected get() = running && !draining && link.connected
    val talking get() = conversation.active
    val wakeEnabled get() = conversation.handsFree
    val micPackets get() = if (glassesConnected) link.micPackets else 0
    val micLost get() = if (glassesConnected) link.micLost else 0
    val speakerDropped get() = if (glassesConnected) link.speakerDropped else 0
    val mtu get() = if (glassesConnected) link.mtu else 0
    var glassesName: String? = null; private set
    var status = "Not connected"; private set
    var voiceStatus = ""; private set
    var lastEvent = ""; private set
    var micLevel = 0; private set
    val pendingTask get() = proposal?.pendingText

    override fun onCreate() {
        super.onCreate()
        link = GlassesLink(this, this)
        // Also cover a voice attempt between consent returning and the foreground service starting.
        scope.launch { AgentForeground.session.collect { if (it != null) stopTalk() } }
        scope.launch { SkydiveForeground.session.collect { if (it != null) stopTalk() } }
        SkydiveForeground.onTaskEnded = { task, reason, _ -> taskEnded(task, reason) }
        SkydiveForeground.onTaskLabel = { label -> if (runningTask != null) say(feedback(label)) }
        SkydiveForeground.onTaskAction = { method -> if (runningTask != null) stepDone(method) }
        scope.launch { SkydiveForeground.session.collect { if (it != null) { main.removeCallbacks(startTimeout); lastStepAt = SystemClock.elapsedRealtime() } } }
        power = getSystemService(PowerManager::class.java)!!.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
            "Dandroid:glasses").apply { setReferenceCounted(false) }
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel(CHANNEL, "Dan glasses", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(): Notification {
        fun action(name: String) = PendingIntent.getService(this, 0,
            Intent(this, GlassesService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, GlassesActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val title = when {
            talking -> "Dan glasses · ${session?.provider?.label ?: settings.provider.label} voice active"
            conversation.standby -> "Dan glasses · Local wake listening"
            else -> "Dan glasses"
        }
        val note = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.notification_cursor)
            .setContentIntent(open).setContentTitle(title).setOnlyAlertOnce(true).setOngoing(true)
            .setContentText(if (pendingTask != null) "Review a phone task in Dandroid" else status)
        if (talking) note.addAction(Notification.Action.Builder(null, "End voice", action(END)).build())
        return note.addAction(Notification.Action.Builder(null, "Disconnect", action(STOP)).build()).build()
    }

    private fun refresh() {
        if (foreground) getSystemService(NotificationManager::class.java)!!.notify(NOTE, notification())
        ui?.onStateChanged()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val target = intent.getStringExtra(EXTRA_ADDRESS)
                if (target == null || !BluetoothAdapter.checkBluetoothAddress(target) || !permitted()) {
                    shutdown("Allow Nearby devices and select the glasses again.")
                } else if (target != address) {
                    try {
                        selectDevice(target, "Connecting…")
                    } catch (_: SecurityException) {
                        shutdown("Bluetooth access was refused. Check Nearby devices.")
                    } catch (_: IllegalStateException) {
                        shutdown("Open Dandroid to connect the glasses.")
                    }
                }
            }
            END -> if (running) stopTalk() else if (!draining) stopSelf()
            else -> stopEverything()
        }
        return START_NOT_STICKY
    }

    private fun permitted() = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
        checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED

    private val stable = Runnable { conversation.stable() }
    private val reconnect = Runnable {
        val target = address ?: return@Runnable
        if (!permitted()) return@Runnable shutdown("Nearby devices access was removed.")
        status = "Reconnecting…"
        refresh()
        link.connect(target)
    }

    override fun onConnection(connected: Boolean, name: String?) {
        if (!running || draining || connected != link.connected) return
        main.removeCallbacks(reconnect)
        main.removeCallbacks(stable)
        releasePower()
        if (connected) {
            address?.let { getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_ADDRESS, it).apply() }
            conversation.connected()
            duplex.reset()
            glassesName = name?.take(54) ?: "Dan glasses"
            status = "Connected"
            main.postDelayed(stable, 15_000)
            link.command("status")
            link.command("gate on")
            idleAudio()
        } else {
            if (link.incompatible) return shutdown("These glasses don’t expose the required audio profile.")
            conversation.disconnected(userStopped = false)
            releaseSession()
            detector?.setListening(false)
            micLevel = 0
            voiceStatus = ""
            clearTask()
            val awakeMs = conversation.retryAwakeMs(SystemClock.elapsedRealtime())
            if (awakeMs > 0L) power.acquire(awakeMs)
            val delay = conversation.reconnectDelayMs()
            status = "Glasses disconnected. Retrying in ${delay / 1000} s."
            main.postDelayed(reconnect, delay)
        }
        refresh()
    }

    override fun onLog(text: String) {
        if (!running || draining) return
        lastEvent = text
        ui?.onStateChanged()
    }

    override fun onEvent(text: String) {
        if (!glassesConnected) return
        when (text) {
            "ok gate=on", "ok gate on" -> {
                if (duplex.gateOn(SystemClock.elapsedRealtime(), link.micPackets)) requestDuplex()
            }
            "ok gate=off", "ok gate off" -> {
                duplex.gateOff()
                openIfDuplex()
            }
            "button down" -> conversation.buttonDown(SystemClock.elapsedRealtime())
            "button up" -> when (conversation.buttonUp(SystemClock.elapsedRealtime())) {
                Conversation.Button.TALK -> startTalk()
                Conversation.Button.INTERRUPT -> session?.interrupt()
                Conversation.Button.END -> stopTalk()
                null -> return
            }
            else -> onLog(text.take(180))
        }
    }

    override fun onStat(level: Int, bufferMs: Int) {
        if (!glassesConnected || (!talking && !conversation.standby)) return
        if (talking) {
            val queued = link.queuedMs()
            conversation.playbackProgress(SystemClock.elapsedRealtime(), queued, bufferMs)
            session?.backlog(queued + bufferMs.coerceIn(0, 8_000))
        }
        micLevel = if (level <= 100) 0 else (log10(level / 100.0) * 44).toInt().coerceIn(0, 100)
        ui?.onStateChanged()
    }

    override fun onMicAudio(pcm: ShortArray, count: Int) {
        if (!glassesConnected) return
        if (alwaysOn && !talking) {
            // Ignore the glasses' own voice and anything said while the phone is still working.
            // While the phone works, keep listening only for "stop"; the starting gap and our own voice are ignored.
            val starting = runningTask != null && SkydiveForeground.active == null
            val busy = starting || announcer.speaking
            if (busy || count <= 0) listener.reset() else listener.accept(pcm, count)
            return
        }
        if (conversation.standby) detector?.accept(pcm, count)
        else if (talking && count > 0 && duplex.audio(link.micPackets)) {
            if (conversation.remaining(SystemClock.elapsedRealtime()) == 0L) return
            session?.input(pcm, count)
            if (opening == null) openIfDuplex()
        } else return
        val now = SystemClock.uptimeMillis()
        if (ui != null && now - lastUi >= 500) {
            lastUi = now
            ui?.onStateChanged()
        }
    }

    fun ping() { if (glassesConnected) link.command("ping") }
    fun beep() { if (glassesConnected) link.command("tone") }
    fun setVolume(percent: Int) { if (glassesConnected) link.command("volume ${percent.coerceIn(0, 100)}") }

    private val renewPower = object : Runnable {
        override fun run() {
            if (glassesConnected && (talking || wakeEnabled || alwaysOn)) {
                power.acquire(600_000L)
                main.postDelayed(this, 540_000L)
            }
        }
    }
    private fun releasePower() {
        main.removeCallbacks(renewPower)
        if (power.isHeld) power.release()
    }
    private fun keepAwake() { if (!power.isHeld) renewPower.run() }

    private fun closeDetector() {
        detector?.close()
        detector = null
        detectorReady = false
    }

    fun setWakeEnabled(enabled: Boolean) {
        if (enabled == wakeEnabled || (enabled && !glassesConnected)) return
        val wasTalking = talking
        conversation.enableWake(enabled)
        if (!enabled) {
            closeDetector()
            if (wasTalking) endSession()
        } else {
            detector = HeyDani(this, onReady = {
                detectorReady = true
                if (conversation.standby) { listenLocally(); refresh() }
            }, onWake = { beginTalk(keyword = true) }, onFailure = { message ->
                setWakeEnabled(false)
                voiceStatus = message
                refresh()
            })
        }
        if (!talking) idleAudio()
        refresh()
    }

    private fun listenLocally() {
        detector?.setListening(detectorReady)
        voiceStatus = if (detectorReady) "Standby · Say “Hey Dani”" else "Loading offline wake detection…"
    }

    private fun idleAudio() {
        if (!glassesConnected) return
        if (alwaysOn) {
            // Fish Audio voice: the glasses mic stays on while connected; no Talk or wake word.
            keepAwake()
            Log.i("DandroidGlasses", "Always-on listening: mic on (task running=${runningTask != null})")
            detector?.setListening(false)
            link.command("mic on")
            voiceStatus = runningTask?.let { "Working on: $it" } ?: "Listening · just speak to the glasses"
            return
        }
        if (conversation.standby) {
            keepAwake()
            listenLocally()
            link.command("mic on")
        } else {
            detector?.setListening(false)
            micLevel = 0
            releasePower()
            voiceStatus = "Mic off · Tap Talk or enable hands-free voice."
            link.command("mic off")
        }
    }

    fun startTalk() = beginTalk(keyword = false)

    private fun beginTalk(keyword: Boolean) {
        if (alwaysOn) {
            if (glassesConnected) { idleAudio(); refresh() }
            return
        }
        if (!glassesConnected || talking || (keyword && !conversation.standby)) return
        // DEMO MOCK: Offline is really Online underneath, so glasses voice still works.
        val offlineSelected = setup.getBoolean("offline", false) && !OfflineMock.ENABLED
        val phoneBusy = MainActivity.phoneBusy || SkydiveForeground.active != null || AgentForeground.active != null
        val now = SystemClock.elapsedRealtime()
        val issue = when {
            !login.signedIn -> "Sign in with ChatGPT in Dandroid first."
            !settings.keyAvailable -> "Add a Gemini or OpenAI API key in More options to use glasses voice."
            !settings.hasKey -> "Enable ${settings.provider.label} voice below to use glasses voice."
            conversation.beginIfAllowed(now, keyword, offlineSelected, phoneBusy) -> null
            offlineSelected -> "Switch Dandroid to Online to start glasses voice."
            else -> "Finish the phone task before starting voice."
        }
        if (issue != null) {
            if (keyword) detector?.setListening(true)
            voiceStatus = issue
            refresh()
            return
        }
        detector?.setListening(false)
        keepAwake()
        // A control write can synchronously drop the link. Install everything it must cancel first.
        voiceStatus = "Checking glasses audio…"
        main.postDelayed(duplexDeadline, DuplexGate.TIMEOUT_MS)
        deadline.run()
        if (duplex.begin(now, link.micPackets)) requestDuplex()
        refresh()
    }

    private fun requestDuplex() {
        session = VoiceSocket(this, settings.provider)
        link.command("mic on")
        link.command("gate off")
    }

    private val duplexDeadline = Runnable {
        val missingAck = !duplex.confirmed
        onVoiceError(if (missingAck) "The glasses didn’t confirm duplex audio." else "No audio received from the glasses.")
        if (missingAck && glassesConnected) {
            // A lost ordered reply cannot safely be guessed. Drain the stop writes and get a
            // fresh notification stream, without automatically restarting the cancelled call.
            val target = address
            draining = true
            link.disconnectAfterWrites {
                draining = false
                if (address == target) onConnection(false, null) else connectSelected()
            }
        }
    }

    // No paid session until real MIC data and the firmware's echo-gate acknowledgement arrive.
    private fun openIfDuplex() {
        val voice = session ?: return
        if (opening != null || !duplex.authorized(SystemClock.elapsedRealtime())) return
        main.removeCallbacks(duplexDeadline)
        voiceStatus = "Connecting to ${voice.provider.label}…"
        opening = scope.launch {
            try {
                val request = withContext(Dispatchers.IO) { settings.request(voice.provider) }
                if (session !== voice || !glassesConnected) return@launch
                when {
                    !settings.hasKey || settings.provider != voice.provider ||
                        (setup.getBoolean("offline", false) && !OfflineMock.ENABLED) -> stopTalk()
                    conversation.remaining(SystemClock.elapsedRealtime()) == 0L -> onVoiceError("Voice connection timed out.")
                    else -> voice.open(request)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (session === voice) onVoiceError("Unlock your phone and check your ${voice.provider.label} API key in More options.")
            }
        }
        refresh()
    }

    private val deadline = object : Runnable {
        override fun run() {
            if (!talking) return
            val remaining = conversation.remaining(SystemClock.elapsedRealtime())
            // A subsequent drain report can move the projected end of playback earlier.
            if (remaining > 0) main.postDelayed(this, minOf(remaining, Conversation.SILENCE_MS))
            else if (conversation.state == Conversation.State.OPENING) onVoiceError("Voice connection timed out.")
            else stopTalk()
        }
    }

    override fun onReady(model: String) {
        if (!glassesConnected || conversation.state != Conversation.State.OPENING) return
        if (!conversation.ready(SystemClock.elapsedRealtime())) return onVoiceError("Voice connection timed out.")
        voiceStatus = "Listening and speaking · $model"
        refresh()
    }
    override fun onSpeech(active: Boolean) {
        val wasSpeaking = conversation.speaking
        conversation.speech(SystemClock.elapsedRealtime(), active)
        if (wasSpeaking != conversation.speaking) {
            if (conversation.speaking) main.removeCallbacks(deadline) else deadline.run()
        }
    }
    override fun onPlayback(samples: ShortArray): Int {
        val now = SystemClock.elapsedRealtime()
        if (!glassesConnected || !conversation.liveAt(now)) return 0
        link.streamAudio(samples)
        return conversation.playback(now, samples, link.queuedMs(), link.bufferMs)
    }
    override fun onInterrupt() {
        if (!glassesConnected || !talking) return
        val now = SystemClock.elapsedRealtime()
        if (conversation.remaining(now) == 0L) return deadline.run()
        link.stop()
        if (conversation.state == Conversation.State.LIVE) {
            conversation.interrupted(now)
            main.removeCallbacks(deadline)
            if (!conversation.speaking) deadline.run()
        }
    }
    override fun onVoiceError(message: String) {
        if (!glassesConnected || !talking) return
        stopTalk()
        if (!glassesConnected) return
        voiceStatus = message
        refresh()
    }
    private fun releaseSession() {
        main.removeCallbacks(deadline)
        main.removeCallbacks(duplexDeadline)
        opening?.cancel()
        opening = null
        session?.close()
        session = null
    }
    private fun endSession() {
        releaseSession()
        if (glassesConnected) {
            val restore = duplex.end()
            link.stop()
            if (restore) link.command("gate on")
        }
    }
    fun stopTalk() {
        val wasTalking = talking
        conversation.sleep()
        if (!wasTalking) return
        endSession()
        idleAudio()
        refresh()
    }
    fun credentialsChanged() {
        clearTask()
        if (talking) return stopTalk()
        conversation.sleep()
        idleAudio()
        refresh()
    }

    private val expireTask = Runnable { declineTask() }
    private fun clearTask() {
        main.removeCallbacks(expireTask)
        proposal?.cancellation?.cancel()
        proposal = null
    }
    override fun onTask(text: String) {
        if (!glassesConnected || !talking || proposal?.valid == true) return
        clearTask()
        // With Gemini, the wearer's spoken request goes straight to the Online phone agent.
        val auto = session?.provider == VoiceProvider.GEMINI
        val task = PhoneTask(text, auto = auto)
        proposal = task
        main.postDelayed(expireTask, PhoneTask.LIFETIME_MS)
        if (auto) startPhoneTask(task)
        refresh()
    }

    // Glasses task flow: start the phone's Online session with the spoken request, then speak a
    // short result in the glasses when that session ends.
    private val announcer by lazy { FishAnnouncer { samples ->
        if (glassesConnected && !talking) link.streamAudio(samples)
    } }
    private var runningTask: String? = null

    /** Fish Audio is configured: the glasses always listen and speak without Talk. */
    private val alwaysOn get() = FishAudio.available
    private val listener by lazy { FishListener(::heard) }

    // A spoken request from the always-on glasses mic, transcribed by Fish Audio.
    private fun heard(text: String) {
        // "Hey Dani" is the glasses' name, not part of the request.
        val request = text.trim().replace(WAKE, "").trim().trimStart(',', '.', '!', ' ').trim()
        Log.i("DandroidGlasses", "Request heard: \"$request\" (task running=${runningTask != null}, signed in=${login.signedIn})")
        if (!glassesConnected) return
        if (runningTask != null || SkydiveForeground.active != null) {
            if (STOP_WORDS.containsMatchIn(request)) stopRunningTask("Okay, stopped.")
            return
        }
        // Just "Hey Dani": answer, then listen for the request.
        if (request.isEmpty() && WAKE.containsMatchIn(text)) return say("Yes?")
        val words = request.lowercase().split(Regex("[^a-z0-9']+")).filter { it.isNotEmpty() }
        if (words.isEmpty() || words.all { it in FILLERS }) {
            // "Hey Dani", "hello": a greeting, not a task.
            if (words.any { it in setOf("hey", "hi", "hello", "dani", "danny", "dany", "dan") }) say("Yes?")
            return
        }
        // Skip noise and one-word fragments so only real requests start a task.
        if (request.count { it.isLetter() } < 4 || words.size < 2) return
        if (!login.signedIn) return say("Sign in to Dandroid on the phone first.")
        clearTask()
        val task = PhoneTask(request, auto = true)
        proposal = task
        main.postDelayed(expireTask, PhoneTask.LIFETIME_MS)
        voiceStatus = "Heard: $request"
        startPhoneTask(task)
        idleAudio()
        refresh()
    }

    private fun startPhoneTask(task: PhoneTask) {
        if (!login.signedIn || !task.requestReview()) return
        stopTalk()
        if (!glassesConnected || !task.valid) return
        runningTask = task.text
        lastApp = null
        say("On it.")
        // If the phone never starts the task (prompt cancelled, phone locked), listen again.
        main.removeCallbacks(startTimeout)
        main.postDelayed(startTimeout, 40_000)
        lastStepAt = SystemClock.elapsedRealtime() + 40_000
        main.removeCallbacks(stuckCheck)
        main.postDelayed(stuckCheck, 10_000)
        val open = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        // The accessibility service may open activities from the background; this service may not.
        val launcher = SkydiveWindows.instance ?: this
        runCatching { launcher.startActivity(open) }.onFailure {
            voiceStatus = "Open Dandroid on the phone to start the task."
            refresh()
        }
    }

    private var lastStepAt = 0L
    // A glasses task that makes no move for a minute is stuck: stop it and listen again.
    private val stuckCheck = object : Runnable {
        override fun run() {
            if (runningTask == null) return
            if (SkydiveForeground.active != null && SystemClock.elapsedRealtime() - lastStepAt > STUCK_MS)
                return stopRunningTask("I got stuck, so I stopped.")
            main.postDelayed(this, 10_000)
        }
    }

    private var stopLine: String? = null
    private fun stopRunningTask(line: String) {
        val session = SkydiveForeground.active ?: return abandonTask(line)
        Log.i("DandroidGlasses", "Stopping the glasses task: $line")
        stopLine = line
        session.end()
    }

    private val startTimeout = Runnable {
        if (runningTask != null && SkydiveForeground.active == null) abandonTask("I couldn't start that on the phone.")
    }

    /** MainActivity: the screen-share prompt for a glasses task was cancelled. */
    fun phoneTaskCancelled() = abandonTask("Okay, cancelled.")

    private fun abandonTask(line: String) {
        if (runningTask == null) return
        Log.i("DandroidGlasses", "Glasses task did not start: $line")
        main.removeCallbacks(startTimeout)
        runningTask = null
        clearTask()
        say(line)
        idleAudio()
        refresh()
    }

    private var lastApp: String? = null
    private var stepPhrase = 0

    // Small spoken feedback after each action: the app that opened, or a short "done".
    private fun stepDone(method: String) {
        lastStepAt = SystemClock.elapsedRealtime()
        main.postDelayed({
            if (runningTask == null || announcer.speaking) return@postDelayed
            val pkg = SkydiveWindows.instance?.target()?.app
            val app = pkg?.takeIf { it != packageName }?.let { appLabel(it) }
            if (app != null && app != lastApp) {
                lastApp = app
                say("Okay, $app is open.")
            } else {
                say(STEP_PHRASES[stepPhrase++ % STEP_PHRASES.size])
            }
        }, 900)
    }

    private fun appLabel(pkg: String): String? = runCatching {
        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
        if (home?.activityInfo?.packageName == pkg) "the home screen"
        else packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()

    private fun say(line: String) {
        // Spoken with Android's built-in text-to-speech (free, on the phone).
        if (glassesConnected) announcer.say(line)
    }

    private fun taskEnded(task: String, reason: String?) {
        if (task != runningTask) return
        main.removeCallbacks(startTimeout)
        main.removeCallbacks(stuckCheck)
        runningTask = null
        val stopped = stopLine
        stopLine = null
        say(stopped ?: if (reason == null) "Okay, that's done." else "Couldn't finish that. ${reason.take(40)}.")
        idleAudio()
        refresh()
    }

    /** Turns an agent status label into small spoken feedback: "Okay, opening Settings." */
    private fun feedback(label: String): String {
        val text = label.trim().trimEnd('.', '…')
        if (text.isEmpty()) return ""
        val lower = text.replaceFirstChar { it.lowercase() }
        return if (text.startsWith("I ") || text.startsWith("I'") || text.startsWith("Okay", true)) "$text." else "Okay, $lower."
    }

    private fun shortTask(task: String): String {
        val words = task.trim().trimEnd('.', '!', '?').split(Regex("\\s+"))
        return words.take(6).joinToString(" ").replaceFirstChar { it.lowercase() }
    }
    fun declineTask() { clearTask(); refresh() }
    fun reviewTask() {
        val task = proposal ?: return
        if (!glassesConnected || ui == null || !login.signedIn || !task.requestReview()) return
        stopTalk()
        if (!glassesConnected || !task.valid) return
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }
    internal fun takeReview(): PhoneTask? {
        val task = proposal ?: return null
        // Handler delays use uptime, so also expire on returning from deep sleep.
        if (!task.valid || !glassesConnected || !login.signedIn) {
            declineTask()
            return null
        }
        val review = task.takeReview() ?: return null
        refresh()
        return review
    }

    fun stopEverything() {
        // The user disconnected: don't reconnect on the next restart.
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_ADDRESS).apply()
        shutdown("Not connected")
    }
    private fun shutdown(reason: String) = selectDevice(null, reason)

    private fun selectDevice(target: String?, reason: String) {
        val restoreGate = glassesConnected
        main.removeCallbacksAndMessages(null)
        conversation.disconnected(userStopped = true)
        releaseSession()
        clearTask()
        closeDetector()
        releasePower()
        address = target
        glassesName = null
        status = reason
        voiceStatus = ""
        lastEvent = ""
        micLevel = 0
        if (target == null) {
            if (current === this) current = null
            if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        } else {
            current = this
            if (!foreground) {
                startForeground(NOTE, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                foreground = true
            }
        }
        // A second selection during teardown replaces the destination, not the pending writes.
        if (restoreGate) {
            draining = true
            link.stop()
            link.command("gate on")
            link.command("mic off")
            link.disconnectAfterWrites {
                draining = false
                connectSelected()
            }
        } else if (!draining) {
            if (target == null) link.disconnect()
            connectSelected()
        }
        refresh()
    }

    private fun connectSelected() {
        val target = address
        if (target == null) stopSelf() else link.connect(target)
    }

    override fun onDestroy() {
        if (running) shutdown("Not connected")
        SkydiveForeground.onTaskEnded = null
        SkydiveForeground.onTaskLabel = null
        SkydiveForeground.onTaskAction = null
        announcer.close()
        listener.close()
        main.removeCallbacksAndMessages(null)
        link.close()
        scope.cancel()
        super.onDestroy()
    }
}
