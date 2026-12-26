package com.dash.control

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Listens for "Hey Dani" on the phone, then has Sarvam transcribe what follows. One microphone
 * stream feeds both, so a command said in the same breath as the wake word is heard whole. With a Fish
 * Audio key a second recognizer writes the same sound down, since each mishears what the other gets right.
 */
internal class DashEars(context: Context, sarvamKey: String, fishKey: String, keyterms: () -> List<String>,
    private val listener: Listener) : AutoCloseable {
    /** All on the main thread. */
    interface Listener {
        /** [within]: the wake word came in the middle of an utterance already being taken. */
        fun onWake(within: Boolean)
        /** Someone began to speak without the wake word, while [talking] is on. */
        fun onSpeech()
        fun onPartial(text: String)
        /** The whole utterance, wake words included; "" when nothing was heard. [other]: the second recognizer's version. */
        fun onHeard(text: String, language: String?, other: String?)
        /** The microphone or the wake word is gone for good. */
        fun onBroken(message: String)
        fun onTrouble(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val spotter = WakeSpotter(context.applicationContext)
    private val cloud = SarvamStream(sarvamKey, keyterms,
        partial = { text -> tell { onPartial(text) } },
        heard = { text, language -> tell { utterance?.let { it.text = text; it.language = language; settle(it) } } },
        trouble = { message -> tell { utterance?.let { it.text = ""; it.trouble = message; settle(it) } } })
    private val second = fishKey.takeIf { it.isNotBlank() }?.let { FishFile(it, keyterms) }
    /** Debug builds keep what was said, to measure recognizers on a real voice. It stays in the app's private storage. */
    private val kept = if (com.dash.BuildConfig.DEBUG) java.io.File(context.noBackupFilesDir, "voice") else null

    /** One utterance and what is known of it so far. Main thread only. */
    private class Utterance(var other: String?) {
        var text: String? = null
        var language: String? = null
        var trouble: String? = null
    }
    private var utterance: Utterance? = null

    private fun begin() { utterance = Utterance(if (second == null) "" else null) }

    /** The utterance before this one is not dropped only because its second version is still on its way. */
    private fun hurry() { utterance?.takeIf { it.text != null }?.let { it.other = it.other ?: ""; settle(it) } }

    /** Reports [of] once both recognizers have answered, or the second has had its time. */
    private fun settle(of: Utterance) {
        if (closed || of !== utterance) return
        val text = of.text ?: return
        val other = of.other ?: return
        utterance = null
        val trouble = of.trouble
        if (trouble != null && other.isEmpty()) listener.onTrouble(trouble)
        else if (trouble != null) listener.onHeard(other, null, null)
        else listener.onHeard(text, of.language, other.ifEmpty { null })
    }

    private fun askSecond(said: List<ByteArray>, meant: Boolean) {
        val wav = FishFile.wav(said)
        // What was overheard is not kept.
        kept?.takeIf { meant }?.let { dir -> runCatching {
            dir.mkdirs()
            dir.listFiles()?.sortedBy { it.name }?.dropLast(KEPT - 1)?.forEach { it.delete() }
            java.io.File(dir, "${System.currentTimeMillis()}.wav").writeBytes(wav)
        } }
        val fish = second ?: return
        tell {
            val asked = utterance ?: return@tell
            fun answer(words: String) { if (asked.other == null) { asked.other = words; settle(asked) } }
            fish.transcribe(wav) { words -> main.post { answer(words) } }
            main.postDelayed({ answer("") }, SECOND_MS)
        }
    }
    private var mic: AudioRecord? = null
    @Volatile private var captureAsked = false
    /** While on, whatever is said is taken, with or without the wake word. Whether it was meant for Dash is judged later. */
    @Volatile var talking = false
    @Volatile private var closed = false

    private fun tell(event: Listener.() -> Unit) {
        main.post { if (!closed) listener.event() }
    }

    /** False when the microphone is unavailable. */
    // MainActivity asks for the microphone before a voice session starts.
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (closed) return false
        if (mic != null) return true
        val record = runCatching {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, RATE * 4) // two seconds, so a slow decode drops nothing
        }.getOrNull() ?: return false
        val recording = runCatching {
            record.startRecording()
            record.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)
        if (!recording) {
            record.release()
            return false
        }
        mic = record
        thread(name = "Dash-ears") { listen(record) }
        thread(name = "Dash-wake-model") {
            if (!spotter.load()) tell { onBroken("Hey Dani wake word is unavailable.") }
        }
        return true
    }

    /** Takes the next utterance without a wake word. */
    fun capture() {
        captureAsked = true
    }

    private fun listen(record: AudioRecord) {
        val recent = ArrayDeque<ByteArray>(PREROLL + 1)
        val endpoint = Endpoint()
        val said = mutableListOf<ByteArray>()
        var streaming = false
        // Whether the utterance being taken was opened by Start or the wake word.
        var meant = false
        try {
            while (!closed) {
                val chunk = ByteArray(RATE / 10 * 2) // 100 ms
                val count = record.read(chunk, 0, chunk.size)
                if (closed) break
                check(count == chunk.size) { "read $count" }
                recent.addLast(chunk)
                if (recent.size > PREROLL) recent.removeFirst()
                if (captureAsked) {
                    captureAsked = false
                    if (!streaming) {
                        streaming = true
                        endpoint.begin()
                        meant = true
                        said.clear()
                        tell { begin() }
                        cloud.speechStart(emptyList())
                    }
                }
                val over = endpoint.feed(loudness(chunk))
                if (streaming) {
                    cloud.audio(chunk)
                    said += chunk
                    if (!meant && spotter.heard(chunk)) {
                        meant = true
                        tell { onWake(within = true) }
                    }
                    if (over) {
                        streaming = false
                        askSecond(said, meant)
                        cloud.speechEnd(endpoint.silent)
                        spotter.reset()
                    }
                } else if (spotter.heard(chunk)) {
                    streaming = true
                    meant = true
                    endpoint.begin()
                    // One lock for both: no transcript of an earlier utterance can slip in between them.
                    said.clear()
                    said += recent
                    synchronized(cloud) {
                        tell { begin(); onWake(within = false) }
                        cloud.speechStart(recent)
                    }
                } else if (talking && endpoint.speaking) {
                    streaming = true
                    meant = false
                    endpoint.begin()
                    said.clear()
                    said += recent
                    synchronized(cloud) {
                        tell { hurry(); begin(); onSpeech() }
                        cloud.speechStart(recent)
                    }
                }
                cloud.tick()
            }
        } catch (e: Exception) {
            Log.w("Dash", "Ears failed: ${e.javaClass.simpleName}")
            tell { onBroken("The microphone stopped.") }
        } finally {
            record.release()
            spotter.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        cloud.close()
        // Ends a read in progress; the audio thread then releases the microphone and the detector.
        runCatching { mic?.stop() }
    }

    private companion object {
        const val RATE = 16_000
        /** 100 ms chunks sent up to the wake word's recognition: 1.5 s, so "hey" is never cut. */
        const val PREROLL = 15
        /** How long the second recognizer may take after the utterance ends. */
        const val SECOND_MS = 1_800L
        const val KEPT = 100
    }
}

/** RMS of 16-bit little-endian PCM. */
private fun loudness(pcm: ByteArray): Double {
    var sum = 0.0
    for (at in 0 until pcm.size - 1 step 2) {
        val sample = (pcm[at].toInt() and 0xff) or (pcm[at + 1].toInt() shl 8)
        sum += sample.toDouble() * sample
    }
    return sqrt(sum / (pcm.size / 2))
}

/** When an utterance is over, from the loudness of 100 ms chunks. Feed every chunk, so the noise is known. */
internal class Endpoint {
    private var floor = Double.MAX_VALUE
    private var chunks = 0
    private var voiced = 0
    private var quiet = 0
    private var loud = 0

    /** Sound above the noise for 300 ms: longer than a knock. */
    val speaking get() = loud >= 3

    /** Nothing above the noise since [begin]. */
    val silent get() = voiced == 0

    fun begin() {
        chunks = 0
        voiced = 0
        quiet = 0
    }

    fun feed(level: Double): Boolean {
        // Falls at once and rises slowly, so speech does not become the noise floor.
        floor = minOf(level, floor * 1.01 + 1)
        chunks++
        if (level > maxOf(floor * 2.5, 150.0)) {
            voiced++
            loud++
            quiet = 0
        } else {
            quiet++
            loud = 0
        }
        // Under 300 ms of sound may be the tail of "Dani", not the command: wait up to 4 s for one.
        return chunks >= 150 || if (voiced >= 3) quiet >= 9 else chunks >= 40 && quiet >= 3
    }
}
