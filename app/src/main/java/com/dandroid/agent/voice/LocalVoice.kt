package com.dandroid.agent.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import com.dandroid.agent.safety.SecretPatterns
import java.util.Locale

/**
 * Speech in and out with Android's built-in services: no API key, no sign-in (plan2 §6).
 *
 * Recognition uses the **on-device** recognizer when the phone has one, so a spoken task never
 * leaves the phone. Only if it is missing does it fall back to the phone's default recognizer,
 * which may send audio to its provider (usually Google); [Listening.onDevice] says which one ran,
 * and the UI tells the user. Replies are spoken with the system TextToSpeech, preferring voices
 * that need no network.
 */
object LocalVoice {
    private const val TAG = "DandroidVoice"
    /** English (India) recognises Hinglish best of the built-in options; Hindi voices are used for Devanagari replies. */
    private val listenLocale = Locale.forLanguageTag("en-IN")
    private val hindi = Locale.forLanguageTag("hi-IN")

    fun onDeviceAvailable(context: Context) = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    fun available(context: Context) = onDeviceAvailable(context) || SpeechRecognizer.isRecognitionAvailable(context)

    /** A running recognition. Call [stop] to finish early; the final text still arrives. */
    class Listening internal constructor(private val recognizer: SpeechRecognizer, val onDevice: Boolean) {
        private var closed = false
        fun stop() { if (!closed) recognizer.stopListening() }
        fun cancel() { if (!closed) { closed = true; recognizer.destroy() } }
        internal fun close() { if (!closed) { closed = true; recognizer.destroy() } }
    }

    /**
     * Starts listening (main thread only). [partial] gets live text; [done] gets the final text,
     * or null with an error message. Returns null if no recognizer exists.
     */
    fun listen(context: Context, partial: (String) -> Unit, done: (text: String?, error: String?) -> Unit): Listening? {
        val onDevice = onDeviceAvailable(context)
        if (!onDevice && !SpeechRecognizer.isRecognitionAvailable(context)) return null
        val recognizer = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            else SpeechRecognizer.createSpeechRecognizer(context)
        val listening = Listening(recognizer, onDevice)
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onPartialResults(results: Bundle) { best(results)?.let(partial) }
            override fun onResults(results: Bundle) {
                listening.close()
                val text = best(results)
                if (text.isNullOrBlank()) done(null, "I didn't catch that") else done(text, null)
            }
            override fun onError(error: Int) {
                listening.close()
                done(null, describe(error))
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
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, listenLocale.toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1))
        return listening
    }

    private fun best(results: Bundle) =
        results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private fun describe(error: Int) = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn't catch that"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is needed"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
            "Speech recognition needs a network on this phone"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "English (India) speech isn't installed on this phone"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The recognizer is busy; try again"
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
        engine.speak(text.take(TextToSpeech.getMaxSpeechInputLength()), TextToSpeech.QUEUE_FLUSH, null, "dandroid")
    }
}
