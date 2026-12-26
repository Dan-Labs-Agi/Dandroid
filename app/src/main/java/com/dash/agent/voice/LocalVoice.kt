package com.dash.agent.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import com.dash.agent.safety.SecretPatterns
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** Why nothing was recognized. [message] can be shown to the user. */
internal class SpeechFailure(val message: String, val kind: Kind) {
    enum class Kind { NO_SPEECH, RETRY, /** Trying again cannot help. */ UNUSABLE }
}

/**
 * Speech in and out with Android's built-in services: no API key, no sign-in (plan2 §6).
 *
 * Recognition uses the **on-device** recognizer when the phone has one, so a spoken task never
 * leaves the phone. Only if it is missing does it fall back to the phone's default recognizer,
 * which may send audio to its provider (usually Google); [Listening.onDevice] says which one ran,
 * and the UI tells the user. Replies are spoken with the system TextToSpeech, preferring voices
 * that need no network.
 */
internal object LocalVoice {
    private const val TAG = "DashVoice"
    /** English (India) recognises Hinglish and Indian names best of the built-in options; Hindi voices are used for Devanagari replies. */
    private val listenLocale = Locale.forLanguageTag("en-IN")
    private val hindi = Locale.forLanguageTag("hi-IN")
    private val kannada = Locale.forLanguageTag("kn-IN")
    /** How long a recognizer that was asked to fetch models is kept before it is destroyed. */
    private const val FETCH_MS = 5_000L
    /** The same from Android 14, which says when a download is over: kept until then, but not for ever. */
    private const val DOWNLOAD_MS = 10 * 60_000L
    /** The on-device languages installed, as of this session's start or a download that has finished since. */
    @Volatile private var installed: List<String> = emptyList()
    /** Counts sessions, so a late answer meant for an earlier one is dropped. Main thread only. */
    private var generation = 0

    fun onDeviceAvailable(context: Context) = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    fun available(context: Context) = onDeviceAvailable(context) || SpeechRecognizer.isRecognitionAvailable(context)

    /** A running recognition. Call [stop] to finish early; the final text still arrives. */
    class Listening internal constructor(private val recognizer: SpeechRecognizer, val onDevice: Boolean) {
        internal var closed = false
            private set
        fun stop() { if (!closed) recognizer.stopListening() }
        fun cancel() {
            if (closed) return
            closed = true
            try {
                recognizer.cancel()
            } finally {
                recognizer.destroy()
            }
        }
        internal fun close(): Boolean {
            if (closed) return false
            closed = true
            recognizer.destroy()
            return true
        }
    }

    /**
     * Starts listening (main thread only). [partial] gets live text; [done] gets the final text,
     * or null with an error message. Returns null if no recognizer exists.
     */
    fun listen(context: Context, partial: (String) -> Unit, done: (text: String?, failure: SpeechFailure?) -> Unit): Listening? {
        val onDevice = onDeviceAvailable(context)
        if (!onDevice && !SpeechRecognizer.isRecognitionAvailable(context)) return null
        return startListening(context, onDevice, listenLocale, partial, done)
    }

    /**
     * The language a voice session listens in: English (India) if the on-device recognizer says it is
     * installed, else the phone's own language, also when it does not answer. Call on the main thread.
     */
    suspend fun sessionLocale(context: Context): Locale = try {
        // Models come and go, so nothing found for an earlier session is taken on trust.
        installed = emptyList()
        val session = ++generation
        if (onDeviceAvailable(context)) {
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            var fetching = false
            try {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, listenLocale.toLanguageTag())
                val support = withTimeoutOrNull(1_000) {
                    suspendCancellableCoroutine<RecognitionSupport?> { answer ->
                        checkSupport(context, recognizer, intent) { if (answer.isActive) answer.resume(it) }
                    }
                }
                if (support != null && session == generation) {
                    installed = support.installedOnDeviceLanguages
                    // Without its model a language is heard badly or not at all: ask Android to fetch it.
                    // It is Android's own download and nothing said is sent anywhere.
                    val wanted = toFetch(installed, support.supportedOnDeviceLanguages)
                    if (wanted.isNotEmpty()) {
                        fetch(context, recognizer, intent, wanted, session)
                        fetching = true
                    }
                }
            } finally {
                if (!fetching) recognizer.destroy()
            }
        }
        sessionLocale(installed)
    } catch (e: RuntimeException) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        // A recogniser that will not answer must never end the session: listen as the phone is set.
        Locale.getDefault()
    }

    private fun checkSupport(context: Context, recognizer: SpeechRecognizer, intent: Intent, answer: (RecognitionSupport?) -> Unit) =
        recognizer.checkRecognitionSupport(intent, context.mainExecutor, object : RecognitionSupportCallback {
            override fun onSupportResult(support: RecognitionSupport) = answer(support)
            override fun onError(error: Int) = answer(null)
        })

    /** Asks for the models of [tags], reads what is installed again as each arrives, and destroys [recognizer]. */
    private fun fetch(context: Context, recognizer: SpeechRecognizer, intent: Intent, tags: List<String>, session: Int) {
        val main = Handler(Looper.getMainLooper())
        var pending = tags.size
        var destroyed = false
        val destroy = Runnable {
            if (!destroyed) recognizer.destroy()
            destroyed = true
        }
        fun over() { if (--pending == 0) main.post(destroy) }
        for (tag in tags) {
            val wanted = Intent(intent).putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
            if (Build.VERSION.SDK_INT < 34) recognizer.triggerModelDownload(wanted)
            else recognizer.triggerModelDownload(wanted, context.mainExecutor, object : ModelDownloadListener {
                override fun onSuccess() {
                    if (!destroyed) checkSupport(context, recognizer, intent) { support ->
                        if (support != null && session == generation) installed = support.installedOnDeviceLanguages
                        over()
                    }
                }
                override fun onScheduled() = over()
                override fun onError(error: Int) = over()
                override fun onProgress(completedPercent: Int) = Unit
            })
        }
        // The request is only posted to the main thread, so destroying at once would drop it.
        main.postDelayed(destroy, if (Build.VERSION.SDK_INT >= 34) DOWNLOAD_MS else FETCH_MS)
    }

    /** A phone set to another language, such as Hindi, keeps it. */
    internal fun sessionLocale(installed: List<String>, phone: Locale = Locale.getDefault()): Locale =
        if (phone.language == "en" && installed.any { Locale.forLanguageTag(it) == listenLocale }) listenLocale else phone

    /** The languages voice input is offered in that the phone can hear on its own but has not installed yet. */
    internal fun toFetch(installed: List<String>, supported: List<String>): List<String> =
        listOf(listenLocale, hindi, kannada).filter { wanted ->
            installed.none { Locale.forLanguageTag(it) == wanted } && supported.any { Locale.forLanguageTag(it) == wanted }
        }.map { it.toLanguageTag() }

    /**
     * Starts on-device recognition only, never the phone's default recognizer. [partial] gets live
     * text if given; [done] is called at most once. Returns null if it could not start. Call on the
     * main thread.
     */
    fun listenOnDevice(
        context: Context,
        partial: ((String) -> Unit)? = null,
        locale: Locale = Locale.getDefault(),
        done: (text: String?, failure: SpeechFailure?) -> Unit,
    ): Listening? = listenOnDevice(context, partial, locale, done, emptyList(), null)

    /**
     * The same, favouring the words in [bias] (app and contact names). [language] gets the tag of the
     * language heard, where Android can tell (API 34 with more than one installed language).
     * A separate overload so that [done] can still be passed as a trailing lambda above.
     */
    fun listenOnDevice(
        context: Context,
        partial: ((String) -> Unit)?,
        locale: Locale,
        done: (text: String?, failure: SpeechFailure?) -> Unit,
        bias: List<String> = emptyList(),
        language: ((String) -> Unit)? = null,
    ): Listening? = try {
        if (onDeviceAvailable(context)) startListening(context, true, locale, partial, done, bias, language) else null
    } catch (_: UnsupportedOperationException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun startListening(
        context: Context,
        onDevice: Boolean,
        locale: Locale,
        partial: ((String) -> Unit)?,
        done: (text: String?, failure: SpeechFailure?) -> Unit,
        bias: List<String> = emptyList(),
        language: ((String) -> Unit)? = null,
    ): Listening {
        val recognizer = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            else SpeechRecognizer.createSpeechRecognizer(context)
        val listening = Listening(recognizer, onDevice)
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onPartialResults(results: Bundle) {
                if (partial != null && !listening.closed) best(results)?.let(partial)
            }
            override fun onResults(results: Bundle) {
                if (!listening.close()) return
                val text = best(results)
                if (text.isNullOrBlank()) done(null, SpeechFailure("I didn't catch that", SpeechFailure.Kind.NO_SPEECH)) else done(text, null)
            }
            override fun onError(error: Int) {
                if (listening.close()) done(null, SpeechFailure(describe(error, locale), kind(error)))
            }
            override fun onLanguageDetection(results: Bundle) {
                if (language != null && !listening.closed) results.getString(SpeechRecognizer.DETECTED_LANGUAGE)?.let(language)
            }
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale.toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, partial != null)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        if (bias.isNotEmpty()) intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(bias))
        // Lets one session follow the speaker between the languages this phone can hear on its own.
        if (Build.VERSION.SDK_INT >= 34 && onDevice && installed.size > 1) {
            val languages = ArrayList(installed)
            intent.putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                .putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES, languages)
                .putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_HIGH_PRECISION)
                .putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, languages)
        }
        recognizer.startListening(intent)
        return listening
    }

    private fun best(results: Bundle) =
        results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private fun kind(error: Int) = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> SpeechFailure.Kind.NO_SPEECH
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> SpeechFailure.Kind.UNUSABLE
        else -> SpeechFailure.Kind.RETRY
    }

    private fun describe(error: Int, locale: Locale) = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn't catch that"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is needed"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
            "Speech recognition needs a network on this phone"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "${locale.displayName} speech isn't installed on this phone"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The recognizer is busy"
        else -> "Speech recognition failed ($error)"
    }

    // --- speaking ---

    private var tts: TextToSpeech? = null
    private var ready = false
    private var queued: String? = null

    /**
     * Speaks [text] aloud on the phone. Skips anything that looks like a secret: a reply read out
     * loud can be overheard, so OTPs, PINs and card numbers stay on screen only.
     */
    fun speakIfSafe(context: Context, text: String) {
        if (text.isBlank() || SecretPatterns.containsSecret(text)) return
        val engine = tts
        if (engine != null && ready) return say(engine, text)
        queued = text
        if (engine != null) return // still starting
        tts = TextToSpeech(context.applicationContext) { status ->
            val started = tts ?: return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) { Log.w(TAG, "TextToSpeech failed to start"); tts = null; return@TextToSpeech }
            ready = true
            queued?.let { say(started, it) }
            queued = null
        }
    }

    /** The script of a reply picks its voice. Kannada first: its text may still carry a Devanagari danda. */
    internal fun replyLocale(text: String): Locale = when {
        text.any { it in '\u0C80'..'\u0CFF' } -> kannada
        text.any { it in '\u0900'..'\u097F' } -> hindi
        else -> listenLocale
    }

    private fun say(engine: TextToSpeech, text: String) {
        val locale = replyLocale(text)
        // Prefer an installed voice so replies work offline and the text stays on the phone.
        val voice = engine.voices?.filter { it.locale.language == locale.language && !it.isNetworkConnectionRequired }
            ?.minByOrNull { if (it.locale.country == locale.country) 0 else 1 }
        if (voice != null) engine.voice = voice else engine.language = locale
        engine.speak(text.take(TextToSpeech.getMaxSpeechInputLength()), TextToSpeech.QUEUE_FLUSH, null, "dash")
    }
}
