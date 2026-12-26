package com.dash.agent.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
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
        val installed = if (!onDeviceAvailable(context)) null else {
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            try {
                val wanted = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, listenLocale.toLanguageTag())
                withTimeoutOrNull(1_000) {
                    suspendCancellableCoroutine<List<String>> { answer ->
                        recognizer.checkRecognitionSupport(wanted, context.mainExecutor,
                            object : RecognitionSupportCallback {
                                override fun onSupportResult(support: RecognitionSupport) {
                                    if (answer.isActive) answer.resume(support.installedOnDeviceLanguages)
                                }
                                override fun onError(error: Int) { if (answer.isActive) answer.resume(emptyList()) }
                            })
                    }
                }.also { found ->
                    // An English phone without the Indian model hears Indian names badly: ask Android to fetch it.
                    // It is Android's own download and nothing said is sent anywhere.
                    if (found != null && Locale.getDefault().language == "en" && found.none { Locale.forLanguageTag(it) == listenLocale })
                        recognizer.triggerModelDownload(wanted)
                }
            } finally {
                recognizer.destroy()
            }
        }
        sessionLocale(installed.orEmpty())
    } catch (e: RuntimeException) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        // A recogniser that will not answer must never end the session: listen as the phone is set.
        Locale.getDefault()
    }

    /** A phone set to another language, such as Hindi, keeps it. */
    internal fun sessionLocale(installed: List<String>, phone: Locale = Locale.getDefault()): Locale =
        if (phone.language == "en" && installed.any { Locale.forLanguageTag(it) == listenLocale }) listenLocale else phone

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
    ): Listening? = try {
        if (onDeviceAvailable(context)) startListening(context, true, locale, partial, done) else null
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
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale.toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, partial != null)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1))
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

    private fun say(engine: TextToSpeech, text: String) {
        val locale = if (text.any { it in '\u0900'..'\u097F' }) hindi else listenLocale
        // Prefer an installed voice so replies work offline and the text stays on the phone.
        val voice = engine.voices?.filter { it.locale.language == locale.language && !it.isNetworkConnectionRequired }
            ?.minByOrNull { if (it.locale.country == locale.country) 0 else 1 }
        if (voice != null) engine.voice = voice else engine.language = locale
        engine.speak(text.take(TextToSpeech.getMaxSpeechInputLength()), TextToSpeech.QUEUE_FLUSH, null, "dash")
    }
}
