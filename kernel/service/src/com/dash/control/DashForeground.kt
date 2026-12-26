package com.dash.control

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.*
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import com.dash.CustomEndpointSettings
import com.dash.MainActivity
import com.dash.R
import com.dash.StartWidget
import com.dash.TalkRequest
import com.dash.agent.Action
import com.dash.agent.ActionExecutor
import com.dash.agent.AppLauncher
import com.dash.agent.ConfirmActivity
import com.dash.agent.Element
import com.dash.agent.Elements
import com.dash.agent.ScreenReader
import com.dash.agent.safety.CloudGate
import com.dash.agent.safety.Place
import com.dash.agent.safety.ScreenInfo
import com.dash.agent.safety.SafetyLists
import com.dash.agent.safety.SafetyPolicy
import com.dash.agent.vault.VaultFill
import com.dash.agent.voice.LocalVoice
import com.dash.agent.voice.SpeechFailure
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

class DashForeground : android.app.Service() {
    companion object {
        private const val WAKE_RETRY_MS = 300L
        private val current = MutableStateFlow<DashForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
        /** Called on the main thread when a typed-task session ends: (task, failure reason or null, last status label). */
        var onTaskEnded: ((String, String?, String?) -> Unit)? = null
        /** Called on the main thread with each status label the agent shows during a typed task. */
        var onTaskLabel: ((String) -> Unit)? = null
        /** Called on the main thread after each successful tap, typing, key press or swipe of a typed task. */
        var onTaskAction: ((String) -> Unit)? = null
        /** A debug build's test harness can stand in for the recogniser here. Nothing in a release build sets it. */
        @Volatile internal var hear: ((partial: (String) -> Unit, done: (String?, SpeechFailure?) -> Unit) -> (() -> Unit)?)? = null
        /** A debug build's test harness can keep each screen Dash reads here, for scoring. Nothing in a release build sets it. */
        @Volatile internal var onScreen: ((app: String, shown: List<String>) -> Unit)? = null
        /** A debug build's test harness can answer in the model's place here. Nothing in a release build sets it. */
        @Volatile internal var script: ((input: String) -> String)? = null
        /** The settings file that says, app by app, whether a picture of its screen may go to the model. */
        const val PICTURES = "pictures"
        /** One switch in [PICTURES]: may the model be sent a picture of a screen it cannot read. */
        const val LOOK = "look"
        /** How long a tap's finger stays down, in ms. */
        private const val TAP_MS = 45L
        /** How long a touch waits for a window over its spot to go before it is refused. A banner stays about five seconds. */
        private const val COVER_WAIT_MS = 6_000L
        /** The same for the later taps of a sequence on one screen. A debug build's test harness may change it to measure. */
        @Volatile internal var sequenceTapMs = 20L
        private const val CHANGED = "The screen changed. Check the newest picture and try again."
        private const val GONE = "That button is no longer on the screen. Check the newest list and picture."
        private const val CONFIRM_SETTLE_MS = 600L
        private const val SETTLE_MS = 300L
        private const val SETTLE_MAX_MS = 1_500L
        internal const val CUSTOM_TASK = "com.dash.control.CUSTOM_TASK"
        /** A session that listens, runs what it heard and listens again until it is stopped. */
        internal const val CUSTOM_VOICE = "com.dash.control.CUSTOM_VOICE"
        private const val TALK = "talk"
        internal const val RESUMED = "resumed"
        private const val TALK_MS = 60_000L
        private const val MEDIA_CHECKS = 10
        private const val MEDIA_CHECK_MS = 150L
        private const val DRAW_MS = 15_000L
        /** Short commands that the transcription otherwise takes for other words: "pause" came back as "pass" and "piece". */
        private val COMMANDS = listOf("pause", "play", "next song", "stop", "go back", "go home", "scroll down", "selfie", "screenshot")
        private const val RESUME_MS = 15 * 60_000L
        private const val CUSTOM_TICK_MS = 250L
        /** How long the orchestrator may take before the request is simply carried out. */
        private const val DECIDE_MS = 2_500L
        /** How many app names the recognizer is told to expect. */
        private const val MAX_BIAS = 100
        /** The same for the cloud transcription: the name and 60 apps. */
        private const val MAX_KEYTERMS = 61
        /**
         * One request. A voice session goes on after it. A backstop only: CustomTask ends a request at its own
         * time limit, three minutes for a short one.
         */
        private const val CUSTOM_TIMEOUT_MS = CustomTask.LONG_MS + 30_000L
        /**
         * How long the window and its readable tree must both hold still once an action has visibly changed
         * them. Android batches view changes into accessibility updates up to 100 ms apart, so this spans a
         * whole batch. Settling early cannot misplace a tap: act() reads the screen again and refuses if
         * anything differs from this observation.
         */
        private const val CUSTOM_QUIET_MS = 150L
        private const val CUSTOM_POLL_MS = 30L
        /** Longest wait for a screen that can't be read yet, such as an app still starting. */
        private const val CUSTOM_READ_MAX_MS = 3 * SETTLE_MAX_MS
    }
    private var taskText = ""
    private var lastLabel: String? = null
    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy { JSONObject(assets.open("dash/timing.json").bufferedReader()
        .use { it.readText() }) }
    private val transport get() = timing.getJSONObject("transport")
    val handshake get() = transport.getInt("handshakeMs")
    private val deadline = Runnable { end("Connection timed out") }
    private val start = SystemClock.elapsedRealtime()
    private lateinit var ax: DashWindows
    private lateinit var screen: Rect
    private var controls: DashOverlays? = null
    private var gesture: DashGesture? = null
    private var peer: DashPeer? = null
    /** Set only for a custom model, along with [customScope], which holds all of its work. */
    private var custom: CustomSession? = null
    private var customScope: CoroutineScope? = null
    /** Set for a voice session with a Sarvam key: it takes the place of the on-device recognizer. */
    private var ears: DashEars? = null
    /** The notification title last posted for the session. */
    private var customShown: Int? = null
    /** The request that is running and its words, so that "Hey Dani" can stop it. */
    private var running: Job? = null
    private var working: String? = null
    private var customEndpoint: CustomEndpoint? = null
    private var speechLocale = Locale.getDefault()
    private var talk: TalkRequest? = null
    private var speechFailure: String? = null
    /** Whether the microphone is open or about to be, so nothing should be read out loud. */
    internal val listening get() = custom?.state == CustomSession.State.LISTENING
    private val steps by lazy { StepLog(this) }
    private val transcript by lazy { Transcript(this) { customEndpoint?.containsCredential(it) == true } }
    /** The language tag the recognizer detected for what it is hearing, when it says. */
    private var heardLanguage: String? = null
    private var target: DashWindows.Target? = null
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var count = 0
    // Use the encoder clock. Main-thread delivery can batch several callbacks.
    private var secondStart = 0L
    private var inSecond = 0
    private var peak = 0
    @Volatile var generation = -1L
        private set
    /** When [generation] last changed. */
    @Volatile private var generationAt = 0L
    /** When something inside a window last changed, as Android reported it. */
    @Volatile internal var contentAt = 0L
    /**
     * True while the phone is locked. The session stays open and the voice conversation keeps
     * going, but phone control is off: [DashWindows.target] refuses the lock screen, so
     * [observe] drops the input generation and every command and frame is rejected until unlock.
     * Dash never unlocks the phone; the user does.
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
        if (intent?.action == TALK) {
            if (active !== this) stopSelf()
            else {
                // The owner tapped inside the notification shade; the request is about the app behind it.
                ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
                tapCustom()
            }
            return START_NOT_STICKY
        }
        if (active != null) return START_NOT_STICKY
        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val voice = intent?.action == CUSTOM_VOICE
        val task = if (voice) "" else intent?.getStringExtra("task")
        val access = DashWindows.instance
        val custom = voice || intent?.action == CUSTOM_TASK
        if (intent == null || access == null || task == null || (custom && !voice && task.isBlank()) || (!custom && projection == null)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val provider = if (custom) LiveProvider.CUSTOM else LiveProvider.current(this)
        if (!custom && provider == LiveProvider.CUSTOM) { stopSelf(); return START_NOT_STICKY }
        ax = access
        taskText = task
        Log.i("Dash", "Session start: ${provider.name} voice=${task.isEmpty()}")
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val microphone = voice && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val type = if (custom) {
            (if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0) or
                if (microphone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        } else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            if (task.isEmpty()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val notice = if (custom) note(getString(R.string.custom_task_title), getString(R.string.custom_task_stop))
            else note(getString(R.string.session_active), "Tap to stop sharing and control")
        try {
            startForeground(1, notice, type)
        } catch (e: SecurityException) {
            // Android may refuse the microphone to a session nobody tapped for. A started service must still show itself.
            Log.w("Dash", "No microphone for this start", e)
            startForeground(1, notice, type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE.inv())
            stopForeground(STOP_FOREGROUND_REMOVE)
            PayWatch.askTap(this)
            stopSelf()
            return START_NOT_STICKY
        }
        current.value = this
        CoroutineScope(Dispatchers.IO).launch { runCatching { AppLauncher.load(applicationContext) } }
        registerReceiver(locked, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }, RECEIVER_NOT_EXPORTED)
        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = DashOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"))
            gesture = DashGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("holdMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            // A voice session listens first, over whatever is open.
            if (!voice) check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            if (voice && !microphone) {
                end(getString(R.string.custom_task_no_microphone).also(MainActivity::offerTyping))
            } else if (custom) {
                startCustom(task, voice, intent.getBooleanExtra(RESUMED, false))
            } else {
                peer = DashPeer(this, provider, task, checkNotNull(projection), screen.width() to screen.height())
                    .also { it.start() }
                main.postDelayed(deadline, handshake.toLong())
                main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) }, transport.getLong("callMs"))
            }
        } catch (_: Exception) {
            end(if (custom) getString(R.string.custom_task_start_failed)
                else "Could not start screen sharing. Check app control and try again.")
        }
        return START_NOT_STICKY
    }

    private fun startCustom(task: String, voice: Boolean, resumed: Boolean) {
        // A debug build's stand-in recognizer keeps the on-device path.
        val cloud = voice && hear == null && com.dash.BuildConfig.SARVAM_API_KEY.isNotBlank()
        val session = CustomSession(voice, cloud).also { custom = it }
        ax.watchContent(true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { customScope = it }
        scope.launch {
            customEndpoint = withContext(Dispatchers.IO) { CustomEndpointSettings.load(this@DashForeground) }
                ?: return@launch end(getString(R.string.custom_task_configure))
            if (voice && !cloud) speechLocale = LocalVoice.sessionLocale(this@DashForeground)
            connected(voice = false)
            // connected() may have ended the session, for a payment app: then no microphone is opened.
            ensureActive()
            steps.add("custom session: ready, voice=$voice" + if (voice) ", listening in ${speechLocale.toLanguageTag()}" else "")
            transcript.add("start", "voice" to voice, "locale" to speechLocale.toLanguageTag())
            if (cloud) {
                val opened = DashEars(this@DashForeground, com.dash.BuildConfig.SARVAM_API_KEY,
                    com.dash.BuildConfig.FISHAUDIO_API_KEY, ::keyterms, hearing)
                ears = opened
                if (!opened.start()) return@launch end(getString(R.string.custom_task_no_microphone).also(MainActivity::offerTyping))
                if (!resumed) {
                    opened.capture()
                    talkedAt = SystemClock.elapsedRealtime()
                }
            }
            follow(if (voice) session.startVoice(SystemClock.elapsedRealtime(), resumed) else session.startTask(task))
            if (!voice) return@launch
            val audio = getSystemService(AudioManager::class.java)!!
            while (true) {
                delay(CUSTOM_TICK_MS)
                val standby = session.standby
                val playing = audio.isMusicActive
                follow(session.tick(SystemClock.elapsedRealtime(), playing))
                // Not over music: its words would be taken for the owner's.
                ears?.let { val on = !playing && !paused && talking(session); if (it.talking != on) { it.talking = on; showCustom() } }
                // Standby begins without a step, and the owner must see that only "Hey Dani" is heard now.
                if (session.standby != standby) showCustom()
            }
        }
    }

    /** Whether the owner is in conversation with Dash, so that the wake word is not needed. */
    private fun talking(session: CustomSession) = session.state == CustomSession.State.WORKING ||
        SystemClock.elapsedRealtime() - talkedAt < TALK_MS

    private fun tapCustom() { custom?.let { follow(it.tap(SystemClock.elapsedRealtime())) } }

    private fun keyterms() = (sequenceOf("Dani") + COMMANDS + AppLauncher.known.asSequence().map { it.label })
        .distinct().take(MAX_KEYTERMS).toList()

    /** Music stops while the owner speaks: over it, the end of a sentence cannot be heard. It goes on when this is given back. */
    private val quiet = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener {}.build()
    private fun hush(on: Boolean) {
        val audio = getSystemService(AudioManager::class.java)!!
        if (on) audio.requestAudioFocus(quiet) else audio.abandonAudioFocusRequest(quiet)
    }

    private val hearing = object : DashEars.Listener {
        override fun onSpeech() { custom?.overhear() }

        override fun onWake(within: Boolean) {
            val session = custom ?: return
            transcript.add("wake")
            musicPlayed = getSystemService(AudioManager::class.java)!!.isMusicActive
            hush(true)
            if (session.state == CustomSession.State.WORKING) cancelRunning("")
            follow(session.wake(SystemClock.elapsedRealtime(), within))
            getSystemService(Vibrator::class.java)?.let { vibrator -> runCatching {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK),
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ACCESSIBILITY))
            } }
            customScope?.launch(Dispatchers.IO) { customEndpoint?.warm() }
        }

        override fun onPartial(text: String) {
            val session = custom?.takeIf { it.state == CustomSession.State.LISTENING } ?: return
            session.speaking(SystemClock.elapsedRealtime())
            // What was not said to Dash is not kept.
            if (session.addressed(text)) transcript.add("partial", "text" to text)
            showCustom(text)
        }

        override fun onHeard(text: String, language: String?, other: String?) {
            hush(false)
            val session = custom ?: return
            // The recognizer that caught the wake word caught the owner, not the television.
            if (other != null && !session.addressed(text) && session.addressed(other)) return onHeard(other, null, text)
            heardLanguage = language
            alsoHeard = other?.let(session::command)?.takeIf { it.isNotEmpty() && CustomTask.allowed(it) }
            // What may have been meant for someone else is written down only once it is known to be for Dash.
            if (session.named && session.addressed(text) || CustomSession.calls(text)) {
                transcript.add("other", "text" to other)
                transcript.add("heard", "text" to text, "language" to language)
            }
            // Debug builds only: the first words, enough to see how the wake word was spelt.
            else if (!session.addressed(text)) transcript.add("not for Dash", "text" to text.split(' ').take(3).joinToString(" "), "language" to language)
            if (session.state == CustomSession.State.WORKING) return overheard(session, text, language)
            val held = suspended
            suspended = null
            // It only sounded like the name: the request it cut into goes on.
            if (held != null && !session.addressed(text)) {
                corrected = held
                return follow(session.carryOn())
            }
            corrected = held
            follow(session.said(text))
        }

        /** Nothing more can be heard, so the session ends rather than wait for a wake word that cannot arrive. */
        override fun onBroken(message: String) {
            if (custom == null) return
            steps.add("custom session: hearing stopped")
            transcript.add("error", "text" to message)
            MainActivity.offerTyping(message)
            end(message)
        }

        override fun onTrouble(message: String) {
            hush(false)
            val session = custom ?: return
            steps.add("custom session: cloud hearing failed")
            transcript.add("error", "text" to message)
            controls?.announce(message)
            follow(session.said(""))
        }
    }

    /** Something said without the wake word while a request runs. The request goes on unless that was meant for Dash. */
    private fun overheard(session: CustomSession, text: String, language: String?) {
        val also = alsoHeard
        alsoHeard = null
        if (text.isBlank()) return
        val endpoint = customEndpoint ?: return
        val current = working?.let { Orchestrator.Current(it, doneSoFar.toList()) }
        customScope?.launch {
            val decision = judge(endpoint, text, also, current, sure = false) ?: return@launch
            if (decision.kind == Orchestrator.Kind.IGNORE) return@launch
            transcript.add("heard", "text" to text, "language" to language)
            when (decision.kind) {
                Orchestrator.Kind.STOP -> stopRequest()
                // An answer needs nothing of the phone, so what is running need not stop for it.
                Orchestrator.Kind.ANSWER -> controls?.announce(decision.say.take(160))
                else -> {
                    if (session.state == CustomSession.State.WORKING) cancelRunning(text)
                    suspended = null
                    session.wake(SystemClock.elapsedRealtime(), within = true)
                    corrected = current
                    judged = decision
                    follow(session.said(text))
                }
            }
        }
    }

    /** What the orchestrator makes of [text]. [sure]: it was said to Dash. Null when it could not or may not be asked. */
    private suspend fun judge(endpoint: CustomEndpoint, text: String, also: String?, current: Orchestrator.Current?, sure: Boolean): Orchestrator.Decision? {
        val conversation = CustomConversation.active
        val memory = conversation.memory(endpoint) ?: return null
        if (!CustomTask.allowed(text) || endpoint.containsCredential(text) ||
            customSensitivity(read().info) != CloudGate.Sensitivity.NOT_SENSITIVE) return null
        var raw = ""
        return withTimeoutOrNull(DECIDE_MS) {
            Orchestrator.decide(text, conversation.recall(endpoint, text), memory, !sure, musicPlayed, also, current,
                sure || CustomSession.calls(text)) { system, input ->
                endpoint.complete(system, input, effort = "none").also { raw = it }
            }
        }?.also {
            if (it.kind != Orchestrator.Kind.IGNORE) transcript.reply(raw)
            steps.add("custom task: orchestrator ${it.kind}" + if (sure) "" else ", overheard")
        }
    }

    /** Carries out what [CustomSession] decided. */
    private fun follow(step: CustomSession.Step) {
        if (active !== this) return
        when (step) {
            CustomSession.Step.None -> return
            is CustomSession.Step.Listen -> listenCustom(step.turn)
            CustomSession.Step.Pause -> { talk?.cancel(); talk = null }
            CustomSession.Step.Idle -> Unit
            is CustomSession.Step.Run -> {
                talk?.cancel()
                talk = null
                val heardAt = SystemClock.elapsedRealtime()
                working = step.text
                running = customScope?.launch { runCustom(step.text, heardAt) }
                listenForWake()
            }
            is CustomSession.Step.Stop -> {
                steps.add("custom session: stopped, ${step.why}")
                val reason = when (step.why) {
                    CustomSession.Why.DONE -> null
                    CustomSession.Why.SILENCE -> getString(R.string.custom_session_silence)
                    CustomSession.Why.RECOGNIZER -> getString(R.string.custom_session_recognizer)
                    CustomSession.Why.NO_RECOGNIZER -> getString(R.string.custom_task_speech_failed_reason, speechFailure.orEmpty())
                        .also(MainActivity::offerTyping)
                }
                return end(reason, timedOut = true)
            }
        }
        showCustom()
    }

    /**
     * While a request runs, the on-device recognizer keeps listening for "Hey Dani". Anything said without it
     * is dropped on the phone. With it, the request stops and what followed takes its place.
     */
    private fun listenForWake() {
        val session = custom?.takeIf { ears == null && it.loop && it.state == CustomSession.State.WORKING } ?: return
        lateinit var request: TalkRequest
        fun again() { main.postDelayed({ if (active === this && talk === request) listenForWake() }, WAKE_RETRY_MS) }
        request = TalkRequest(show = {}, run = { said ->
            val after = CustomSession.afterWake(said)
            if (after == null) again() else interrupt(session, after)
        }, failed = { failure -> if (failure?.kind != SpeechFailure.Kind.UNUSABLE) again() }, warm = {},
            later = { delay, block -> main.postDelayed(block, delay) })
        talk = request
        request.begin(::recognize)
    }

    /** Opens the recognizer, told the installed apps' names so that it can spell them. Returns how to release it. */
    private fun recognize(partial: (String) -> Unit, done: (String?, SpeechFailure?) -> Unit): (() -> Unit)? {
        heardLanguage = null
        val standIn = hear
        return if (standIn != null) standIn(partial, done) else LocalVoice.listenOnDevice(this, partial, speechLocale,
            bias = AppLauncher.known.asSequence().map { it.label }.distinct().take(MAX_BIAS).toList(),
            language = { heardLanguage = it }, done = done)?.let { it::cancel }
    }

    private fun interrupt(session: CustomSession, said: String) {
        cancelRunning(said)
        follow(session.interrupt(said, SystemClock.elapsedRealtime()))
    }

    /** The volume-down key: stops the request that is running. False when none is. */
    internal fun stopRequest(): Boolean {
        val session = custom?.takeIf { it.state == CustomSession.State.WORKING } ?: return false
        if (!session.loop) {
            end(getString(R.string.custom_task_stopped))
            return true
        }
        // The on-device recognizer is still waiting for the wake word.
        talk?.cancel()
        talk = null
        interrupt(session, "")
        suspended = null
        return true
    }

    private fun cancelRunning(said: String) {
        steps.add("custom session: request interrupted")
        transcript.add("interrupt", "text" to said, "language" to heardLanguage)
        running?.cancel()
        suspended = working?.let { Orchestrator.Current(it, doneSoFar.toList()) }
        // A gesture already under way stops too.
        interruptInput()
        // Nothing interrupted over a private screen is remembered. A screen that cannot be read counts as private.
        val open = runCatching { customSensitivity(ScreenReader.look(ax, Rect(screen)).info) }.getOrNull() ==
            CloudGate.Sensitivity.NOT_SENSITIVE
        // What was being done travels with the correction, so "go down" or "search this instead" make sense.
        customEndpoint?.takeIf { open }?.let { endpoint -> working?.let { CustomConversation.active.taskMemory(endpoint)(it,
            "The owner stopped this before it finished, to correct or guide it. If the next request reads as a correction, carry this one on with that change.") } }
    }

    private fun listenCustom(turn: Int) {
        val session = custom ?: return
        talk?.cancel()
        val request = TalkRequest(
            show = { words ->
                session.partial(turn, SystemClock.elapsedRealtime())
                // In standby, what is overheard is neither shown nor kept.
                if (!session.standby) {
                    transcript.add("partial", "text" to words, "language" to heardLanguage)
                    showCustom(words)
                }
            },
            run = { text ->
                if (!session.standby || CustomSession.afterWake(text) != null)
                    transcript.add("heard", "text" to text, "language" to heardLanguage)
                follow(session.heard(turn, text))
            },
            failed = { failure ->
                val kind = failure?.kind ?: SpeechFailure.Kind.RETRY
                if (kind != SpeechFailure.Kind.NO_SPEECH) {
                    steps.add("custom session: recognizer failed, $kind")
                    transcript.add("error", "text" to "recognizer failed, $kind")
                }
                speechFailure = failure?.message
                follow(session.missed(turn, kind, SystemClock.elapsedRealtime()))
            },
            warm = { if (!session.standby) customScope?.launch(Dispatchers.IO) { customEndpoint?.warm() } },
            later = { delay, block -> main.postDelayed(block, delay) },
        )
        talk = request
        request.begin(::recognize)
    }

    /** Shows a voice session's state in the bubble by the cursor, on Dash's home screen and in the notification. */
    private fun showCustom(words: String = "") {
        val session = custom?.takeIf { it.loop } ?: return
        val state = session.state
        val paused = state == CustomSession.State.PAUSED
        val label = when {
            paused -> getString(R.string.custom_session_paused)
            state == CustomSession.State.WORKING -> getString(R.string.working)
            state != CustomSession.State.LISTENING -> return
            session.standby && ears?.talking != true -> getString(idleTitle())
            words.isEmpty() -> getString(R.string.custom_task_listening)
            else -> getString(R.string.custom_task_heard, words)
        }
        controls?.status(label, if (paused) ::tapCustom else null)
        MainActivity.update(label)
        val title = when {
            paused -> R.string.custom_session_paused_title
            state == CustomSession.State.WORKING -> R.string.working
            session.standby && ears?.talking != true -> idleTitle()
            else -> R.string.custom_task_listening
        }
        if (title == customShown) return
        customShown = title
        getSystemService(NotificationManager::class.java)!!.notify(1, note(
            getString(title), getString(R.string.custom_session_stop), talk = paused))
    }

    private fun idleTitle() = if (ears != null) R.string.custom_session_say else R.string.custom_session_standby

    /** Dash never acts on itself, so only its own screen has to be left before a request can run. */
    private fun dashInFront() = MainActivity.inFront ||
        runCatching { ax.windows.firstOrNull { it.isFocused }?.root?.packageName?.toString() == packageName }.getOrDefault(false)

    /** Runs one request. A voice session shows how it went and goes on; any other session ends. */
    private suspend fun runCustom(said: String, heardAt: Long) {
        val session = custom ?: return
        var task = said
        val also = alsoHeard?.takeIf { it.filter(Char::isLetterOrDigit).lowercase() != said.filter(Char::isLetterOrDigit).lowercase() }
        alsoHeard = null
        val held = corrected
        corrected = null
        val before = judged
        judged = null
        // Said to Dash for certain: by the wake word, by typing, or as a request that goes on.
        val sure = !session.loop || session.named || said == CustomSession.CARRY_ON
        val endpoint = customEndpoint ?: return
        fun sinceSpeech(event: String) {
            if (session.loop) steps.add("custom task: speech-final to $event ${SystemClock.elapsedRealtime() - heardAt} ms")
        }
        var requested = false
        var delivered = false
        var succeeded = false
        var timedOut = false
        var fatal = false
        var ignored = false
        var remember: ((String, String) -> Unit)? = null
        // A request that failed is one the owner may well come back to.
        fun failed(why: String) = why.also {
            transcript.add("error", "text" to it)
            // A request refused because the screen is private leaves nothing in memory.
            if (it != getString(R.string.custom_task_private)) remember?.invoke(task, "Not completed. $it")
        }
        val message = try {
            if (endpoint.containsCredential(task))
                throw LiveError("Remove the endpoint key from the task before sending it.")
            if (sure) transcript.add("request", "text" to task)
            doneSoFar.clear()
            val conversation = CustomConversation.active
            conversation.keptIn(this)
            remember = conversation.taskMemory(endpoint)
            var history = conversation.recall(endpoint, task)
            val apps = AppLauncher.known
            // Two versions that differ are for the orchestrator to weigh, and so is a correction or something overheard.
            val open = SystemClock.elapsedRealtime() - talkedAt < TALK_MS
            val local = also == null && held == null && before == null && (sure || !open) &&
                (CustomTask.local(task) != null || CustomTask.opens(task, apps) != null)
            // Decided before anything on the phone moves. Too slow counts as "do it", but only for what was said to Dash.
            // A debug [script] holds the replies for the steps, so none of them goes to this call.
            val decision = before ?: (if (local || script != null) null else judge(endpoint, task, also, held, sure))
                ?.let { if (it.kind == Orchestrator.Kind.IGNORE && held != null) Orchestrator.Decision(Orchestrator.Kind.DO, task = held.request) else it }
                ?: held?.takeIf { said == CustomSession.CARRY_ON }?.let { Orchestrator.Decision(Orchestrator.Kind.DO, task = it.request) }
                ?: Orchestrator.Decision(Orchestrator.Kind.IGNORE).takeIf { !local && !sure && open && script == null }
            if (decision?.kind != Orchestrator.Kind.IGNORE && !sure) transcript.add("heard", "text" to said, "language" to heardLanguage)
            (decision?.task ?: decision?.heard)?.let { task = it; working = it; transcript.add("meant", "text" to it) }
            if (decision != null && decision.forgotten.isNotEmpty()) {
                conversation.forget(decision.forgotten)
                history = conversation.recall(endpoint, task)
                // The request to forget may say the value itself, so it is not remembered, even if cut short.
                remember = null
                working = null
            }
            decision?.takeIf { it.kind != Orchestrator.Kind.IGNORE }?.let {
                transcript.add("decision", "kind" to it.kind.name, "say" to it.say,
                    "goals" to it.goals.joinToString("; "), "facts" to it.facts.joinToString("; "))
            }
            askedRisky = decision?.risky ?: CustomTask.risky(task)
            if (decision?.kind == Orchestrator.Kind.IGNORE) {
                ignored = true
                ""
            } else if (decision?.kind == Orchestrator.Kind.STOP) {
                succeeded = true
                getString(R.string.custom_task_stopped)
            } else if (decision?.kind == Orchestrator.Kind.ANSWER) {
                succeeded = true
                remember?.invoke(task, decision.say)
                decision.say
            } else if (decision?.media != null && media(decision.media)) {
                succeeded = true
                remember?.invoke(task, "Done.")
                getString(R.string.done)
            } else if (decision?.kind == Orchestrator.Kind.DRAW) {
                succeeded = draw(endpoint, decision.say)
                getString(if (succeeded) R.string.drawn else R.string.not_drawn, decision.say)
                    .also { remember?.invoke(task, it) }
            } else {
                controls?.clearPicture()
                val wentHome = session.loop && dashInFront()
                if (wentHome) check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                // Dash has touched nothing since the screen last changed, so stillness counts from that change.
                var idle = session.loop && !wentHome
                // The last delivered action and the screen it ran on; null when nothing is known to have run.
                var acted: Pair<CustomScreen, Action>? = null
                // The screen the next model request describes.
                var sent: CustomScreen? = null
                // Nothing was touched for this request yet, and its first touch is judged from the windows as they are now.
                touchedIn = null
                windowsMoved()
                stirsRead = stirs
                val result = withTimeout(CUSTOM_TIMEOUT_MS) {
                    suspend fun ask(system: String, input: String, effort: String?, schema: String? = null, jpeg: ByteArray? = null): String {
                        if (!requested) sinceSpeech("first model request")
                        requested = true
                        val began = SystemClock.elapsedRealtime()
                        return (script?.invoke(input) ?: endpoint.complete(system, input, jpeg, effort, schema)).also {
                            transcript.reply(it)
                            steps.add("custom task: model ${SystemClock.elapsedRealtime() - began} ms (${endpoint.lastCall})" +
                                ", planned ${Regex("\"action\"").findAll(it).count()}" + effort?.let { ", effort $it" }.orEmpty() + if (schema != null) ", forced shape" else "")
                        }
                    }
                    CustomTask({ system, input -> ask(system, input, com.dash.BuildConfig.STEP_EFFORT.ifEmpty { null }) }, { quick ->
                        // Between two taps of a sequence on one screen nothing is read here: act() reads the screen
                        // itself and checks the window, the control and every safety rule before it taps.
                        val shown = acted?.first
                        fast = quick && shown != null
                        // [sent] is null only for the request's first reading.
                        (if (fast) shown!! else observeCustom(acted, idle, quick, first = sent == null).also { idle = false }
                            .also { read ->
                                windowsMoved()
                                // The windows may have been read a moment too early at the touch, or the banner was
                                // gone again right after it. Then an app nobody asked for, in front after a touch
                                // during which the system's windows moved, gives it away. No more touches, no Back.
                                // An icon on the home screen is there to open another app, and that redraws the bars.
                                if (Panes.strayed(touchedIn, read.app, stirs != touchedStirs) && touchedIn != ScreenReader.home(ax)) {
                                    touchedIn = null
                                    steps.add("custom task: stopped (another app opened)")
                                    throw LiveError("Dash stopped: another app opened as something came over the screen. Check the phone.")
                                }
                                touchedIn = null
                                stirsRead = stirs
                            }
                            .also { read -> onScreen?.invoke(read.app, read.texts + read.elements.map { it.label }) }).also { sent = it }
                    }) { snapshot, move ->
                        val began = SystemClock.elapsedRealtime()
                        val input = move.action as? Action.InputText
                        actParts = ""
                        // A calculator keeps its display focused and never shows a keyboard: no key press there brings one.
                        val waiting = target?.editor != null && target?.keyboard == null
                        val result = if (input != null && endpoint.containsCredential(input.text))
                            ActResult("Dash will not type the endpoint key", Refusal.SAFETY)
                        else act(move.action, move.name.orEmpty(), "", null, snapshot, move.target, fast)
                        acted = if (result.problem == null) snapshot to move.action else null
                        transcript.action(move, snapshot.app in SafetyLists.paymentPackages || result.refusal == Refusal.PRIVATE,
                            result.refusal?.name ?: "delivered")
                        keyboardExpected = CustomTask.keyboardExpected(move, waiting)
                        // "other" is nearly always Android saying no to the action itself, so the log names the kind of action.
                        steps.add("custom task: action ${result.refusal?.let { "refused (${it.name.lowercase()}${if (it == Refusal.OTHER) ", " + when (move.action) { is Action.Scroll -> "scroll"; is Action.InputText -> "type"; else -> "press" } else ""})" } ?: "delivered"}, " +
                            "act ${SystemClock.elapsedRealtime() - began} ms${if (fast) " in sequence" else ""} ($actParts)")
                        if (result.problem == null && result.refusal == null) (move.target?.label ?: move.name ?: (move.action as? Action.OpenApp)?.name)
                            ?.takeIf { move.target?.place != Place.FIELD && allowed(it) }
                            ?.let { doneSoFar += "${move.action.javaClass.simpleName} ${it.take(60)}"; if (doneSoFar.size > 15) doneSoFar.removeAt(0) }
                        if (result.problem == null && !delivered) {
                            delivered = true
                            sinceSpeech("first action delivered")
                        }
                        result
                    }.apply {
                        onRefused = { steps.add("custom task: reply refused ($it)") }
                        supervise = true
                        // The owner's one switch. Off, the model is never told it could look.
                        if (getSharedPreferences(PICTURES, MODE_PRIVATE).getBoolean(LOOK, false)) {
                            shoot = ::shot
                            // Without reasoning: it points well, and a screen that moves does not wait for thought.
                            show = { system, input, jpeg -> ask(system, input, "none", jpeg = jpeg) }
                        }
                        onRecord = { steps.add("custom task: $it") }
                        if (endpoint.strict) brief = { system, input, schema -> ask(system, input, "none", schema) }
                        onSought = { ended, scrolls, ms -> steps.add("custom task: scroll search ended after $scrolls scrolls, $ms ms ($ended)") }
                        routes = Routes(this@DashForeground, "${endpoint.baseUrl} ${endpoint.model}")
                    }.run(task, history, apps, decision?.goals.orEmpty(), decision?.facts.orEmpty())
                }
                succeeded = result.success
                // Kept whether it worked or not: the owner may well mean it again, or want it done differently.
                remember?.invoke(task, if (succeeded) result.message else "Not completed. " + result.message)
                // A local rule is Dash's own doing, and is reported apart from what the model decided. An "open X"
                // whose app did not come to the front went to the model after all.
                val byRule = local && !requested
                if (byRule) steps.add("custom task: local rule, no model request")
                steps.add("custom task: " + (if (byRule) "local rule" else "model") + if (succeeded) " reported completion" else " did not complete")
                result.message
            }
        } catch (_: TimeoutCancellationException) {
            timedOut = true
            steps.add("custom task: timed out")
            failed(getString(R.string.custom_task_timeout))
        } catch (e: CancellationException) {
            throw e
        } catch (e: LiveError) {
            fatal = e.denied
            steps.add("custom task: stop reason: ${e.message?.take(80)}")
            steps.add("custom task: stopped safely")
            failed(e.message ?: getString(R.string.custom_task_start_failed))
        } catch (e: Exception) {
            steps.add("custom task: ${e.javaClass.simpleName}")
            transcript.add("error", "text" to e.javaClass.simpleName)
            getString(R.string.custom_task_start_failed)
        }
        // A request that "Hey Dani" cut into may still be here: it must not end the one that replaced it.
        kotlin.coroutines.coroutineContext.ensureActive()
        if (!ignored) transcript.add("result", "text" to message, "success" to succeeded)
        if (!ignored) talkedAt = SystemClock.elapsedRealtime()
        working = null
        val next = session.finished(SystemClock.elapsedRealtime(), fatal)
        if (next is CustomSession.Step.Stop) {
            return if (succeeded) end(summary = message) else end(message, timedOut = timedOut)
        }
        follow(next)
        if (!ignored) controls?.announce(message.take(160))
    }

    /** Presses a headset key, so no screen is needed. False when it visibly did nothing: then the player's own buttons are tried. */
    private suspend fun media(key: String): Boolean {
        val audio = getSystemService(AudioManager::class.java)!!
        val code = when (key) {
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            else -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        if ((key == "next" || key == "previous") && !musicPlayed && !audio.isMusicActive) return false
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) audio.dispatchMediaKeyEvent(KeyEvent(action, code))
        repeat(MEDIA_CHECKS) {
            delay(MEDIA_CHECK_MS)
            if (audio.isMusicActive != (key == "pause")) {
                steps.add("custom task: media key $key")
                return true
            }
        }
        steps.add("custom task: media key $key did nothing")
        return false
    }

    /** Has the model draw [what] and shows it over the screen. With a little thought it draws better, but may run out of room. */
    private suspend fun draw(endpoint: CustomEndpoint, what: String): Boolean {
        for (effort in arrayOf("low", "none")) {
            val began = SystemClock.elapsedRealtime()
            val picture = try {
                withTimeoutOrNull(DRAW_MS) { endpoint.complete(Orchestrator.DRAW, what, effort = effort) }
                    ?.let { JSONObject(it.trim().removePrefix("```json").removeSuffix("```")) }
            } catch (e: LiveError) {
                if (e.denied) throw e
                null
            } catch (_: org.json.JSONException) {
                null
            }
            steps.add("custom task: drawing ${if (picture == null) "failed" else "made"}, effort $effort, ${SystemClock.elapsedRealtime() - began} ms")
            if (picture != null && controls?.picture(picture) == true) return true
        }
        return false
    }

    /**
     * Waits for the effect of [acted] to finish drawing and returns that screen. Until something visibly
     * changes it waits [SETTLE_MS], as other models do, and after a launch it waits for the new app.
     * An [idle] screen has been waiting since its window last changed, not since this call. A [quick] look
     * returns the first reading that the next poll repeats: act() checks it again before the tap. A request's
     * [first] reading waits no longer than [SETTLE_MAX_MS] for a screen that never rests: nothing was touched yet.
     */
    private suspend fun observeCustom(acted: Pair<CustomScreen, Action>?, idle: Boolean = false, quick: Boolean = false,
                                      first: Boolean = false): CustomScreen {
        val began = SystemClock.elapsedRealtime()
        var window = generation
        var windowSince = if (idle) generationAt else began
        var last: CustomScreen? = null
        var lastSince = if (idle) maxOf(generationAt, contentAt) else began
        // For the step log: how many readings it took, how long they ran, and when the screen was first seen changed.
        var reads = 0
        var reading = 0L
        var changedAt = -1L
        while (true) {
            observe()
            val now = SystemClock.elapsedRealtime()
            if (generation != window) { window = generation; windowSince = now }
            val current = read()
            reads++
            reading += SystemClock.elapsedRealtime() - now
            if (generation == window) {
                val seen = customScreen(window, current)
                // A playing song's clock is not a change. An idle screen's first reading keeps its head start.
                if (last?.controls(seen) != true) { if (last != null || !idle) lastSince = now; last = seen }
                val before = acted?.first
                val changed = before != null && !before.matches(seen)
                if (changed && changedAt < 0) changedAt = now - began
                val launching = acted?.second is Action.OpenApp && seen.app == before?.app
                val blank = seen.texts.isEmpty() && seen.elements.isEmpty()
                // A field was focused but its keyboard, which counts as a window change, is not up yet.
                val keyboardDue = keyboardExpected && target?.editor != null && target?.keyboard == null
                val still = now - windowSince
                // The controls must have held still too: a list still scrolling would be stale by the tap.
                val settled = window >= 0 && !launching && !blank && (quick && now > lastSince ||
                    now - lastSince >= CUSTOM_QUIET_MS && (still >= SETTLE_MS ||
                        changed && !keyboardDue && CustomTask.restsQuickly(acted?.second) && still >= CUSTOM_QUIET_MS))
                // At the cap, a screen whose controls are still moving would be refused by act() a moment later.
                // Wait for a short stillness, but only so long: some screens never rest.
                if (settled || now - began >= SETTLE_MAX_MS && now - lastSince >= CUSTOM_QUIET_MS ||
                    now - began >= (if (first) 1 else 2) * SETTLE_MAX_MS) {
                    val safety = customSensitivity(current.info)
                    if (safety == CloudGate.Sensitivity.SENSITIVE)
                        throw LiveError(getString(R.string.custom_task_private))
                    if (window >= 0 && safety == CloudGate.Sensitivity.NOT_SENSITIVE) {
                        steps.add("custom task: settle ${SystemClock.elapsedRealtime() - began} ms ($reads reads taking $reading ms, " +
                            "changed at $changedAt, window still ${now - windowSince}, text still ${now - lastSince})")
                        return seen
                    }
                }
            }
            if (now - began >= CUSTOM_READ_MAX_MS) throw LiveError(getString(R.string.custom_task_cant_read))
            delay(CUSTOM_POLL_MS)
        }
    }

    /**
     * A picture of [screen] for the model: only the app's own window, never a
     * payment app or a private screen. Checked before the picture is taken and again before it is sent; never stored.
     */
    private suspend fun shot(screen: CustomScreen): CustomTask.Shot? {
        if (screen.app in SafetyLists.paymentPackages) return null
        val area = ax.appBounds() ?: return null
        val jpeg = CustomTask.picture({
            observe()
            val now = read()
            generation == screen.window && now.info.pkg == screen.app && ax.appBounds() == area &&
                customSensitivity(now.info) == CloudGate.Sensitivity.NOT_SENSITIVE &&
                // The words as read, before any were filtered out: a key on screen is in the picture too.
                now.info.texts.none { CustomTask.CREDENTIAL.containsMatchIn(it) }
        }) { ax.jpeg() }
        val size = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        jpeg?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size, size) }
        steps.add("custom task: picture ${if (jpeg == null) "not sent" else "sent, ${jpeg.size / 1024} KB"}")
        // A window may be less than the screen, above a keyboard for one: its points are placed where the window is.
        fun x(pixels: Int) = pixels * 1000 / this.screen.width()
        fun y(pixels: Int) = pixels * 1000 / this.screen.height()
        return if (jpeg != null && size.outWidth > 0) CustomTask.Shot(jpeg, size.outWidth, size.outHeight,
            x(area.left - this.screen.left), y(area.top - this.screen.top), x(area.width()), y(area.height())) else null
    }

    private fun customEnterAllowed(): Boolean {
        val editor = ax.inputMethod?.currentInputEditorInfo ?: return false
        return CustomTask.enterAllowed(editor.imeOptions, editor.actionLabel?.toString())
    }

    private fun customSensitivity(info: ScreenInfo): CloudGate.Sensitivity {
        val lastFill = VaultFill.lastFillAt
        return if (lastFill != null && SystemClock.elapsedRealtime() - lastFill < CloudGate.VAULT_HOLD_MS)
            CloudGate.Sensitivity.SENSITIVE else CloudGate.sensitivity(info)
    }

    private fun customScreen(window: Long, current: ScreenReader.Seen) = CustomScreen(window,
        current.info.pkg.orEmpty(), current.info.texts.asSequence().filter(::allowed)
            .distinct().take(40).map { it.take(120) }.toList(),
        current.elements.asSequence().filter { allowed(it.label) }.distinct()
            .take(CustomScreen.MAX_CONTROLS).toList())

    private fun note(title: String, text: String, talk: Boolean = false): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(title).setContentText(text).setContentIntent(stop).setOngoing(true)
            .apply {
                if (talk) addAction(Notification.Action.Builder(
                    Icon.createWithResource(this@DashForeground, R.drawable.notification_cursor),
                    getString(R.string.custom_session_talk), PendingIntent.getService(this@DashForeground, 1,
                        Intent(this@DashForeground, DashForeground::class.java).setAction(TALK), PendingIntent.FLAG_IMMUTABLE)).build())
            }.build()
    }

    /** Payment apps refuse to work while the screen is shared, so the whole session stops. */
    internal fun endForPayment(app: String?): Boolean {
        if (active !== this || app !in SafetyLists.paymentPackages) return false
        // Only a session that was listening comes back, and only soon: see DashWindows.onServiceConnected.
        if (custom?.loop == true) DashWindows.resumeBy = SystemClock.elapsedRealtime() + RESUME_MS
        end(getString(R.string.session_payment))
        return true
    }

    /** Swiping Dash away closes it. A foreground service would otherwise keep sharing the screen. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // The confirmation prompt has its own short-lived task; losing it does not close Dash.
        if (rootIntent?.component?.className != ConfirmActivity::class.java.name) end()
        super.onTaskRemoved(rootIntent)
    }

    private fun pause() {
        if (active !== this || paused) return
        if (custom != null) { end(getString(R.string.custom_task_locked)); return }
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
        MainActivity.update(getString(if (voice) R.string.listening else R.string.working))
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
        if (next != null && endForPayment(next.app)) return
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
        generationAt = SystemClock.elapsedRealtime()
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

    fun dispatch(method: String, p: JSONObject, reply: (Boolean) -> Unit) {
        val acting = taskText.isNotEmpty() && (method in setOf("click", "type_text", "press_key") ||
            (method == "drag" && p.optString("phase").let { it == "up" || it.isEmpty() }))
        val done: (Boolean) -> Unit = if (!acting) reply else { ok ->
            reply(ok)
            if (ok) main.post { runCatching { onTaskAction?.invoke(method) } }
        }
        if (active !== this) return done(false)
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
                "dash_label" -> {
                    lastLabel = p.getString("text")
                    if (taskText.isNotEmpty()) runCatching { onTaskLabel?.invoke(p.getString("text")) }
                    done(controls?.announce(p.getString("text")) == true)
                }
                "dash_ink" -> done(controls?.draw(p, w, h) == true)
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
                // A pointer command names a point on the picture it was sent. A banner or another app's window
                // over that point would take the touch, so it is not made.
                else -> if (method != "dash_cursor" && p.optString("phase").let { it.isEmpty() || it == "down" } &&
                    Panes.covered(ax.panes(listOf(p.optInt("x", p.optInt("from_x", -1)) * screen.width() / w to
                        p.optInt("y", p.optInt("from_y", -1)) * screen.height() / h)))) {
                    Log.i("Dash", "tap held back (covered by another window)")
                    done(false)
                } else gesture!!.apply(method, p, w, h, done)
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
    /** For the step log: where the last act() spent its time. */
    private var actParts = ""
    /** Whether the next custom act() is a later tap of a sequence on one screen. */
    private var fast = false
    /** Counts each time the system's own windows (a banner, the bars) came, went or moved. See [Panes]. */
    private var stirs = 0
    private var systemPanes: Set<List<Int>>? = null
    /** [stirs] when the custom route last read the screen for the model, and just before the first touch since. */
    private var stirsRead = 0
    private var touchedStirs = 0
    /** The app that first touch was made in. Null when nothing was touched since the last reading. */
    private var touchedIn: String? = null
    internal fun windowsMoved() {
        val now = Panes.system(ax.panes(emptyList()))
        if (now != systemPanes) { systemPanes = now; stirs++ }
    }
    /** Whether the running request itself asks for something that deletes, calls or the like. See [CustomTask.unasked]. */
    private var askedRisky = false
    /** The request the owner cut into, until it is known what they said. */
    private var suspended: Orchestrator.Current? = null
    /** [suspended], for the request about to run: that may be a correction of it. */
    private var corrected: Orchestrator.Current? = null
    /** What has been done for the running request, for telling the orchestrator. */
    private val doneSoFar = mutableListOf<String>()
    /** What was judged of an utterance while a request was running, so it is not judged twice. */
    private var judged: Orchestrator.Decision? = null
    /** When the owner and Dash last had to do with each other. For [TALK_MS] after it no wake word is needed. */
    private var talkedAt = 0L
    /** The second recognizer's version of the request about to run. */
    private var alsoHeard: String? = null
    /** Whether music played when the owner began to speak: Dash holds it while listening. */
    private var musicPlayed = false
    /** Whether the last custom action could bring up a keyboard. See [CustomTask.keyboardExpected]. */
    private var keyboardExpected = true
    /** Whether a text may go to the model. The same keys and labels are judged again at every tap, so the answers are kept. */
    private val allowedText = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private fun allowed(text: String): Boolean {
        if (allowedText.size > 2_000) allowedText.clear()
        return allowedText.getOrPut(text) { CustomTask.allowed(text) }
    }

    internal suspend fun act(wanted: Action, note: String, button: String, seen: Picture?,
                             custom: CustomScreen? = null, selected: Element? = null,
                             sequence: Boolean = false): ActResult = withContext(Dispatchers.Main) {
        val began = SystemClock.elapsedRealtime()
        actParts = ""
        fun refuse(why: String, kind: Refusal = when (why) {
            CHANGED -> Refusal.CHANGED
            GONE -> Refusal.GONE
            else -> Refusal.OTHER
        }): ActResult {
            // For the step log: which check failed, never what the screen said. A window that moved on is the usual one.
            if (why == CHANGED && actParts.isEmpty()) actParts = "failed check: window"
            return ActResult(why, kind)
        }
        if (active !== this@DashForeground) return@withContext refuse("The session ended")
        if (paused) return@withContext refuse("The phone is locked. Wait for the owner to unlock it.")
        observe()
        val leaving = wanted == Action.Home || wanted == Action.Back || wanted == Action.Wait
        val window = custom?.window ?: seen?.window
        // Going home only leaves, whatever is on the screen now. Back acts on the window the model saw.
        if ((!leaving || custom != null && wanted == Action.Back) && window != generation) return@withContext refuse(CHANGED)
        if (note.isNotEmpty()) {
            lastLabel = note
            if (taskText.isNotEmpty()) runCatching { onTaskLabel?.invoke(note) }
            controls?.announce(note)
        }
        // Like going home, this only leaves the current screen, so it needs no reading of it first.
        if (wanted is Action.OpenApp) {
            AppLauncher.open(ax, wanted.name)?.let { return@withContext refuse(it, Refusal.NO_APP) }
            if (taskText.isNotEmpty()) runCatching { onTaskAction?.invoke("press_key") }
            return@withContext ActResult(null)
        }
        val now = read()
        val readAt = SystemClock.elapsedRealtime()
        // Reading takes a moment, and the screen may have moved on.
        if (active !== this@DashForeground) return@withContext refuse("The session ended")
        if ((!leaving || custom != null && wanted == Action.Back) && window != generation) return@withContext refuse(CHANGED)
        // Set when only the chosen control was found unchanged while other content had moved on. That is
        // enough for an ordinary tap, never for one that deletes, calls or the like.
        var onlyControl = false
        var approved = false
        // Filtering a screen's text is the slow part of these checks, so this reading is filtered once.
        val shown by lazy { customScreen(custom!!.window, now) }
        fun matchesCustom(reading: ScreenReader.Seen): Boolean {
            if (custom == null) return true
            if (generation < 0 || generation != custom.window ||
                customSensitivity(reading.info) != CloudGate.Sensitivity.NOT_SENSITIVE) return false
            val fresh = if (reading === now) shown else customScreen(custom.window, reading)
            if (custom.matches(fresh)) return true
            onlyControl = selected != null && custom.holds(fresh, selected, sequence)
            return onlyControl
        }
        fun mismatch(reading: ScreenReader.Seen): ActResult {
            val fresh = custom?.let { if (reading === now) shown else customScreen(it.window, reading) }
            actParts = "failed check: " + when {
                custom == null || fresh == null || generation != custom.window -> "window"
                customSensitivity(reading.info) != CloudGate.Sensitivity.NOT_SENSITIVE -> "private"
                // Counts only: how many controls and how many of them text fields, before and now.
                !(selected?.let { custom.still(fresh, it, sequence) } ?: custom.controls(fresh)) -> "controls, " +
                    listOf(custom, fresh).joinToString(" to ") { screen ->
                        "${screen.elements.size} with ${screen.elements.count { it.place == Place.FIELD }} fields"
                    }
                selected != null && fresh.elements.count { it == selected } != 1 -> "target"
                sequence -> "money"
                else -> "text"
            }
            return refuse(CHANGED,
                if (customSensitivity(reading.info) == CloudGate.Sensitivity.SENSITIVE) Refusal.PRIVATE else Refusal.CHANGED)
        }
        // Leaving can only reduce risk, so a clock that ticked or a feed that moved on must not hold it back.
        if (!leaving && !matchesCustom(now)) return@withContext mismatch(now)
        fun resolve(reading: ScreenReader.Seen): Action? {
            if (selected == null) return aim(wanted, button, seen, reading)
            val element = reading.elements.firstOrNull { it == selected } ?: return null
            val (x, y) = Elements.aim(reading.elements, element, element.x, element.y)
            if (reading.elements.any { it !== element && it.area < element.area && it.contains(x, y) }) return null
            return Action.Click(x, y)
        }
        var action = resolve(now) ?: return@withContext refuse(GONE)
        val matchedAt = SystemClock.elapsedRealtime()
        val before = touched(action, custom != null)
        val touchedAt = SystemClock.elapsedRealtime()
        val name = before?.name
        if (selected != null && (name == null || name != selected.label && !Elements.named(listOf(selected), name)))
            return@withContext refuse(GONE)
        if (custom != null && listOfNotNull(before?.label, selected?.label).any(CustomTask::sends))
            return@withContext refuse("Sending is only available to the owner", Refusal.SEND)
        if (custom != null && action == Action.Enter && !customEnterAllowed())
            return@withContext refuse("Enter could send or submit something here", Refusal.SEND)
        if (custom != null && wanted != Action.Home && generation != custom.window) return@withContext refuse(CHANGED)
        // A tap placed on a picture has no control to name it, so what the model calls it is judged like a label.
        val named = note.takeIf { custom != null && it.isNotEmpty() }
        if (named != null && CustomTask.sends(named)) return@withContext refuse("Sending is only available to the owner", Refusal.SEND)
        // Only the model's word says what is under such a tap, so none is made where money is being talked about.
        if (named != null && shown.money()) return@withContext refuse("Dash does not tap a picture where money is mentioned", Refusal.SAFETY)
        // A model on this route gives no reason with its tap, so an "OK" is judged by what the screen says beside it.
        val about = if (custom != null)
            CustomTask.consentContext(before?.label ?: selected?.label, shown) else note
        val verdicts = listOfNotNull(before?.label, named).ifEmpty { listOf(null) }
            .map { SafetyPolicy.check(action, now.info, it, about, before?.place ?: Place.BUTTON) }
        val verdict = verdicts.firstOrNull { it is SafetyPolicy.Verdict.Deny }
            ?: verdicts.firstOrNull { it is SafetyPolicy.Verdict.Confirm } ?: SafetyPolicy.Verdict.Allow
        when (verdict) {
            is SafetyPolicy.Verdict.Deny -> return@withContext refuse(verdict.reason, Refusal.SAFETY)
            is SafetyPolicy.Verdict.Confirm -> if (custom != null) {
                CustomTask.unasked(listOfNotNull(before?.label, named), about, askedRisky)
                    ?.let { return@withContext refuse(it, Refusal.UNASKED) }
                if (onlyControl) return@withContext refuse(CHANGED).also { actParts = "failed check: a changed screen" }
                approved = true
            } else {
                val app = target?.app
                if (!ConfirmActivity.ask(ax, verdict.reason)) return@withContext refuse("The owner said no")
                delay(CONFIRM_SETTLE_MS)
                if (active !== this@DashForeground) return@withContext refuse("The session ended")
                observe()
                // The owner approved this button, so it must still be the one under the tap.
                action = resolve(read()) ?: return@withContext refuse(CHANGED)
                if (target == null || target?.app != app || touched(action, false) != before) return@withContext refuse(CHANGED)
            }
            SafetyPolicy.Verdict.Allow -> Unit
        }
        coroutineContext.ensureActive()
        if (active !== this@DashForeground) return@withContext refuse("The session ended")
        // Focus may have moved while the checks above ran.
        if (custom != null && action == Action.Enter && !customEnterAllowed()) return@withContext refuse(CHANGED)
        val touch = gesture ?: return@withContext refuse("The session ended")
        // Every check so far read the app's own window. A banner or another app's window over the spot is not in
        // it, and would take the touch. Such a touch is held back: it waits a while for the window to go and is
        // then refused as a changed screen, so the caller reads again. The window is never touched or swiped away.
        val spots = spots(action)
        fun covered() = Panes.covered(ax.panes(spots))
        if (spots.isNotEmpty()) {
            windowsMoved()
            if (!Panes.clear(ax.panes(spots), custom != null && stirs != stirsRead)) {
                val until = SystemClock.elapsedRealtime() + COVER_WAIT_MS
                while (active === this@DashForeground && SystemClock.elapsedRealtime() < until && covered()) delay(200)
                actParts = "tap held back (covered by another window)"
                return@withContext refuse(CHANGED)
            }
            // For the reading after this touch: where it was made, and how the system's windows stood. Inside a
            // sequence the first touch since the reading is the one kept.
            if (touchedIn == null) { touchedIn = target?.app; touchedStirs = stirs }
        }
        // A keyboard floating over the spot would take the tap: no reading of the app shows it.
        if (custom != null && ax.panes(spots).any { it.keyboard && it.covers })
            return@withContext refuse(CHANGED).also { actParts = "tap held back (keyboard over that spot)" }
        val checkedAt = SystemClock.elapsedRealtime()
        touch.tapMs = if (sequence) sequenceTapMs else TAP_MS
        val done = ActionExecutor(ax, touch, screen).execute(action)
        // A window can still arrive in the few milliseconds before the touch. If one of the system's is over the
        // spot now, the touch may have landed on it: nothing more is touched for this request.
        if (spots.isNotEmpty() && Panes.taken(ax.panes(spots))) {
            actParts = "stopped (another window over the tap)"
            return@withContext refuse("Another window came over the screen as Dash touched it. Stop and tell the owner to check the phone.", Refusal.TAKEN)
        }
        actParts = "read ${readAt - began}, match ${matchedAt - readAt}, hit test ${touchedAt - matchedAt}, safety ${checkedAt - touchedAt}, gesture ${SystemClock.elapsedRealtime() - checkedAt}"
        if (!done) return@withContext refuse("The phone refused that action here")
        if (taskText.isNotEmpty()) runCatching { onTaskAction?.invoke(when (action) {
            is Action.InputText -> "type_text"
            is Action.Drag, is Action.Scroll -> "drag"
            is Action.Click, is Action.DoubleTap, is Action.LongPress -> "click"
            else -> "press_key"
        }) }
        ActResult(null, approved = approved)
    }

    private suspend fun read() = withContext(Dispatchers.Default) { ScreenReader.look(ax, Rect(screen)) }

    /** Where [action] touches the screen, in pixels. Empty for an action that touches nothing. */
    private fun spots(action: Action): List<Pair<Int, Int>> = when (action) {
        // The two ends of the swipe ActionExecutor makes for a scroll.
        is Action.Scroll -> (400L * screen.width() / screen.height()).toInt().let { dy -> listOf(500 to 500, when (action.direction) {
            Action.Direction.DOWN -> 500 to 500 - dy
            Action.Direction.UP -> 500 to 500 + dy
            Action.Direction.LEFT -> 300 to 500
            Action.Direction.RIGHT -> 700 to 500
        }) }
        is Action.Drag -> listOf(action.x1 to action.y1, action.x2 to action.y2)
        else -> listOfNotNull(point(action))
    }.map { (x, y) -> screen.left + x * screen.width() / 1000 to screen.top + y * screen.height() / 1000 }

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

    /** [exact] finds the control as Android would deliver the tap, for actions that name a listed control. */
    private suspend fun touched(action: Action, exact: Boolean): ScreenReader.Touched? {
        val (x, y) = point(action) ?: return null
        return withContext(Dispatchers.Default) {
            if (exact) ScreenReader.controlAt(ax, Rect(screen), x, y) else ScreenReader.touchedAt(ax, Rect(screen), x, y)
        }
    }

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false,
            serverReason: String? = null, summary: String? = null) {
        if (active !== this) return
        current.value = null
        // Android can drop Dash Controls at any time, and only the user can bring it back.
        val why = reason ?: if (custom != null && summary == null && DashWindows.instance == null)
            getString(R.string.custom_session_no_controls) else null
        if (custom != null) transcript.add("end", "reason" to (why ?: summary))
        ax.clearBinding()
        ax.watchContent(false)
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        unregisterReceiver(locked)
        peer?.close()
        ears?.let { it.close(); hush(false) }
        ears = null
        // Android can reuse this object for the next session.
        custom?.end()
        custom = null
        customShown = null
        talk?.cancel()
        talk = null
        customScope?.cancel()
        customScope = null
        val pillShown = try {
            timedOut && why != null && controls?.showEndPill(why) == true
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
        } else MainActivity.update(why ?: summary.orEmpty())
        if (!pillShown && !accessDenied) (why ?: summary)?.let { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
        // Custom responses and reasons can include content, not just transport status.
        Log.i("Dash", "Session ended · $count usable frames · peak $peak in one second")
        if (taskText.isNotEmpty()) runCatching { onTaskEnded?.invoke(taskText, reason, summary ?: lastLabel) }
            .onFailure { Log.w("Dash", "Task-end listener failed", it) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(); super.onDestroy() }
}
