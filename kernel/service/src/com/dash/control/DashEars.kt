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
 * stream feeds both, so a command said in the same breath as the wake word is heard whole.
 */
internal class DashEars(context: Context, sarvamKey: String, keyterms: () -> List<String>,
    private val listener: Listener) : AutoCloseable {
    /** All on the main thread. */
    interface Listener {
        fun onWake()
        fun onPartial(text: String)
        /** The whole utterance, wake words included; "" when nothing was heard. */
        fun onHeard(text: String, language: String?)
        /** The microphone or the wake word is gone for good. */
        fun onBroken(message: String)
        fun onTrouble(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val spotter = WakeSpotter(context.applicationContext)
    private val cloud = SarvamStream(sarvamKey, keyterms,
        partial = { text -> tell { onPartial(text) } },
        heard = { text, language -> tell { onHeard(text, language) } },
        trouble = { message -> tell { onTrouble(message) } })
    private var mic: AudioRecord? = null
    @Volatile private var captureAsked = false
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
        var streaming = false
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
                        cloud.speechStart(emptyList())
                    }
                }
                val over = endpoint.feed(loudness(chunk))
                if (streaming) {
                    cloud.audio(chunk)
                    if (over) {
                        streaming = false
                        cloud.speechEnd(endpoint.silent)
                        spotter.reset()
                    }
                } else if (spotter.heard(chunk)) {
                    streaming = true
                    endpoint.begin()
                    // One lock for both: no transcript of an earlier utterance can slip in between them.
                    synchronized(cloud) {
                        tell { onWake() }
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
            quiet = 0
        } else quiet++
        // Under 300 ms of sound may be the tail of "Dani", not the command: wait up to 4 s for one.
        return chunks >= 150 || if (voiced >= 3) quiet >= 9 else chunks >= 40 && quiet >= 3
    }
}
