package com.dash.control

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Listens for "Hey Dani" on the phone, then has Sarvam transcribe what follows. One microphone
 * stream feeds both, so a command said in the same breath as the wake word is heard whole. With a Fish
 * Audio key a second recognizer writes the same sound down, since each mishears what the other gets right.
 */
internal class DashEars(context: Context, private val sarvamKey: String, fishKey: String, private val keyterms: () -> List<String>,
    private val listener: Listener) : AutoCloseable {
    /** All on the main thread. */
    interface Listener {
        /** [said] began, or somebody called Dash by name in the middle of it. */
        fun onBegin(said: Said)
        fun onPartial(said: Said, text: String)
        /** Both recognizers have answered, or had their time. The words are "" when nothing was heard. */
        fun onHeard(said: Said)
        /** The microphone or the wake word is gone for good. */
        fun onBroken(message: String)
        fun onTrouble(said: Said, message: String)
        /** [said] was given up by [abandon] and will get no words. */
        fun onDropped(said: Said)
    }

    private val main = Handler(Looper.getMainLooper())
    private val spotter = WakeSpotter(context.applicationContext)
    private val second = fishKey.takeIf { it.isNotBlank() }?.let { FishFile(it, keyterms) }
    /** Debug builds keep what was said, to measure recognizers on a real voice. It stays in the app's private storage. */
    private val kept = if (com.dash.BuildConfig.DEBUG) java.io.File(context.noBackupFilesDir, "voice") else null

    private val hearing = Hearing(spotter::heard, spotter::reset, {
        SarvamStream(sarvamKey, keyterms,
            partial = { of, text -> tell { onPartial(of, text) } },
            heard = { of, text, language -> tell { if (of.first(text, language)) settle(of) } },
            trouble = { of, message -> tell { if (of.first("", trouble = message)) settle(of) } })
    }, began = { of -> tell { onBegin(of) } }, over = ::askSecond, gone = { of -> tell { onDropped(of) } })

    /** All that will be known of [of] is known. */
    private fun settle(of: Said) {
        val trouble = of.trouble
        if (trouble != null && of.other!!.isEmpty()) listener.onTrouble(of, trouble) else listener.onHeard(of)
    }

    private fun askSecond(of: Said) {
        of.endedAt = SystemClock.elapsedRealtime()
        // Nothing was said, so there is nothing to wait for: what is running goes on at once.
        if (of.silent) return tell { of.second(""); if (of.first("")) settle(of) }
        val wav = FishFile.wav(of.sound)
        // What was overheard is not kept.
        kept?.takeIf { of.called }?.let { dir -> runCatching {
            dir.mkdirs()
            dir.listFiles()?.sortedBy { it.name }?.dropLast(KEPT - 1)?.forEach { it.delete() }
            java.io.File(dir, "${System.currentTimeMillis()}.wav").writeBytes(wav)
        } }
        of.sound.clear()
        fun answer(words: String) = tell { if (of.second(words)) settle(of) }
        val fish = second ?: return answer("")
        fish.transcribe(wav, ::answer)
        main.postDelayed({ if (!closed && of.late()) settle(of) }, SECOND_MS)
    }
    private var mic: AudioRecord? = null
    /** While on, whatever is said is taken, with or without the wake word. Whether it was meant for Dash is judged later. */
    var talking by hearing::talking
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

    /** Takes what is being said, or is said next, as meant for Dash. */
    fun capture() = hearing.capture()

    /** Drops what is being said, and hears nothing more until the wake word. */
    fun abandon() = hearing.abandon()

    private fun listen(record: AudioRecord) {
        try {
            while (!closed) {
                val chunk = ByteArray(RATE / 10 * 2) // 100 ms
                val count = record.read(chunk, 0, chunk.size)
                if (closed) break
                check(count == chunk.size) { "read $count" }
                hearing.feed(chunk)
            }
        } catch (e: Exception) {
            Log.w("Dash", "Ears failed: ${e.javaClass.simpleName}")
            tell { onBroken("The microphone stopped.") }
        } finally {
            record.release()
            spotter.close()
            hearing.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        hearing.close()
        // Ends a read in progress; the audio thread then releases the microphone and the detector.
        runCatching { mic?.stop() }
    }

    private companion object {
        const val RATE = 16_000
        /** How long the recognizers may take after the utterance ends. */
        const val SECOND_MS = 1_800L
        const val KEPT = 100
    }
}

/**
 * Cuts the sound of the room into utterances, 100 ms at a time, and sends each to a stream of its own.
 * [wake]: whether the wake word has just been said. Fed by the audio thread only.
 */
internal class Hearing(private val wake: (ByteArray) -> Boolean, private val forget: () -> Unit, private val open: () -> SarvamStream,
                       private val began: (Said) -> Unit, private val over: (Said) -> Unit,
                       private val gone: (Said) -> Unit = {}) : AutoCloseable {
    @Volatile var talking = false
    @Volatile private var captureAsked = false
    @Volatile private var abandoned = false
    private val recent = ArrayDeque<ByteArray>(PREROLL + 1)
    private val endpoint = Endpoint()
    private var said: Said? = null
    /** Dash began to listen by itself, so there may be nothing in it at all. */
    private var asked = false
    private lateinit var line: SarvamStream
    /** More than one only while an utterance begins before the last one's words have come. */
    private val lines = java.util.concurrent.CopyOnWriteArrayList<SarvamStream>()

    fun capture() { captureAsked = true }

    fun abandon() {
        talking = false
        captureAsked = false
        abandoned = true
    }

    private fun begin(how: Said.Began) {
        endpoint.begin()
        asked = how == Said.Began.CALLED
        val of = Said(how).also { said = it }
        of.sound += recent
        line = lines.firstOrNull { !it.busy } ?: open().also { lines += it }
        began(of)
        line.speechStart(of)
    }

    /** What follows gets the full time of an utterance, however long the talk before it was. */
    private fun call(of: Said, how: Said.Began) {
        endpoint.begin()
        of.began = how
        began(of)
    }

    fun feed(chunk: ByteArray) {
        if (lines.isEmpty()) lines += open()
        if (abandoned) {
            abandoned = false
            said?.let {
                line.speechEnd(silent = true)
                if (it.called) forget()
                gone(it)
            }
            said = null
        }
        recent.addLast(chunk)
        if (recent.size > PREROLL) recent.removeFirst()
        val ended = endpoint.feed(loudness(chunk))
        val of = said
        if (of != null) {
            line.audio(chunk)
            of.sound += chunk
            val before = of.called
            if (!before && wake(chunk)) call(of, Said.Began.WITHIN)
            if (captureAsked) { captureAsked = false; if (!of.called) call(of, Said.Began.CALLED) }
            if (ended && of.called == before) {
                said = null
                // The quiet after the name says nothing about what came before it, or about the name itself.
                of.silent = asked && endpoint.silent
                line.speechEnd(endpoint.silent)
                over(of)
                forget()
            }
        } else if (captureAsked) {
            captureAsked = false
            begin(Said.Began.CALLED)
        } else if (wake(chunk)) begin(Said.Began.NAME)
        else if (talking && endpoint.speaking) begin(Said.Began.OVERHEARD)
        lines.forEach { it.tick() }
        if (lines.size > 1) lines.firstOrNull { !it.busy }?.let { lines -= it; it.close() }
    }

    override fun close() = lines.forEach { it.close() }

    private companion object {
        /** Chunks sent up to the wake word's recognition: 1.5 s, so "hey" is never cut. */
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
