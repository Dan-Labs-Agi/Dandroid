package com.dandroid.glasses

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import kotlin.math.sqrt

private const val TAG = "DandroidGlasses"

/**
 * Speaks short feedback lines in the glasses with Fish Audio, one at a time and in order.
 * Repeats are dropped and a backlog keeps only the newest lines. Main thread only.
 */
internal class FishAnnouncer(private val play: (ShortArray) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Fish-tts").apply { isDaemon = true } }
    private val queue = ArrayDeque<String>()
    private var busy = false
    private var lastLine: String? = null
    private var generation = 0
    private var speakingUntil = 0L
    /** True while a line plays (plus a short tail), so the mic can ignore the glasses' own voice. */
    val speaking get() = busy || SystemClock.elapsedRealtime() < speakingUntil

    fun say(line: String) {
        val text = shorten(line)
        if (text.isEmpty() || text == lastLine || text == queue.lastOrNull()) return
        lastLine = text
        while (queue.size >= 3) queue.removeFirst()
        queue.addLast(text)
        pump()
    }

    fun close() {
        generation++
        queue.clear()
        lastLine = null
        busy = false
        main.removeCallbacksAndMessages(null)
    }

    private fun pump() {
        if (busy) return
        val line = queue.removeFirstOrNull() ?: return
        busy = true
        val run = generation
        worker.execute {
            val pcm = runCatching { FishAudio.speak(line) }.onFailure { Log.w(TAG, "Fish TTS failed: ${it.message}") }.getOrNull()
            main.post {
                if (run != generation) return@post
                if (pcm == null || pcm.isEmpty()) { busy = false; return@post pump() }
                Log.i(TAG, "Speaking: \"$line\" (${pcm.size / 16} ms)")
                play(pcm)
                val ms = pcm.size / 16L
                speakingUntil = SystemClock.elapsedRealtime() + ms + 700
                // Let this line finish before the next, so feedback stays in step with the screen.
                main.postDelayed({ if (run == generation) { busy = false; pump() } }, ms + 150)
            }
        }
    }

    private companion object {
        /** Short spoken feedback: the first sentence, at most a dozen words. */
        fun shorten(line: String): String {
            val clean = line.replace(Regex("\\s+"), " ").trim()
            val first = Regex("^(.+?[.!?])(\\s|$)").find(clean)?.groupValues?.get(1) ?: clean
            val words = first.split(' ')
            return if (words.size <= 12) first else words.take(12).joinToString(" ").trimEnd(',', ';', ':') + "."
        }
    }
}

/**
 * Always-on listening on the glasses microphone: a simple energy detector cuts each spoken
 * request out of the 16 kHz stream, and Fish Audio transcribes it. Main thread only.
 */
internal class FishListener(private val onText: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Fish-asr").apply { isDaemon = true } }
    private val frame = ShortArray(FRAME)
    private var filled = 0
    private val preroll = ArrayDeque<ShortArray>()
    private var speech: ArrayList<ShortArray>? = null
    private var run = 0
    private var silent = 0
    private var voiced = 0
    private var noise = 300.0
    // Diagnostics: loudest 20 ms frame and frame count since the last level log.
    private var peak = 0.0
    private var frames = 0
    @Volatile private var transcribing = false
    private var generation = 0

    fun accept(pcm: ShortArray, count: Int) {
        if (transcribing) return
        var i = 0
        while (i < count) {
            val take = minOf(FRAME - filled, count - i)
            pcm.copyInto(frame, filled, i, i + take)
            filled += take
            i += take
            if (filled == FRAME) {
                filled = 0
                onFrame(frame.copyOf())
            }
        }
    }

    /** Drops any partial utterance, e.g. while the phone is busy or the glasses speak. */
    fun reset() {
        speech = null
        preroll.clear()
        filled = 0
        run = 0
    }

    fun close() {
        generation++
        reset()
    }

    private fun onFrame(samples: ShortArray) {
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s
        val rms = sqrt(sum / samples.size)
        peak = maxOf(peak, rms)
        if (++frames >= 150) { // every 3 s
            Log.i(TAG, "Mic level: peak ${peak.toInt()} noise ${noise.toInt()} threshold ${maxOf(MIN_LEVEL, noise * 4).toInt()}")
            peak = 0.0
            frames = 0
        }
        val loud = rms > maxOf(MIN_LEVEL, noise * 4)
        val current = speech
        if (current == null) {
            if (!loud) noise = noise * 0.97 + rms * 0.03
            preroll.addLast(samples)
            while (preroll.size > PREROLL_FRAMES) preroll.removeFirst()
            run = if (loud) run + 1 else 0
            if (run >= START_FRAMES) {
                Log.i(TAG, "Speech started (level ${rms.toInt()}, noise ${noise.toInt()})")
                speech = ArrayList(preroll)
                preroll.clear()
                silent = 0
                voiced = run
            }
            return
        }
        current += samples
        if (loud) { silent = 0; voiced++ } else silent++
        if (silent >= END_FRAMES || current.size >= MAX_FRAMES) finish(current)
    }

    private fun finish(frames: ArrayList<ShortArray>) {
        val enough = voiced >= MIN_VOICED
        Log.i(TAG, "Speech ended: ${frames.size * 20} ms, voiced ${voiced * 20} ms, ${if (enough) "sending to Fish" else "too short, ignored"}")
        reset()
        if (!enough) return
        val audio = ShortArray(frames.size * FRAME)
        frames.forEachIndexed { n, f -> f.copyInto(audio, n * FRAME) }
        transcribing = true
        val run = generation
        worker.execute {
            val text = runCatching { FishAudio.transcribe(audio) }.onFailure { Log.w(TAG, "Fish ASR failed: ${it.message}") }.getOrNull()
            transcribing = false
            Log.i(TAG, "Fish heard: ${text?.let { "\"$it\"" } ?: "(failed)"}")
            main.post { if (run == generation && !text.isNullOrBlank()) onText(text) }
        }
    }

    private companion object {
        const val FRAME = 320 // 20 ms at 16 kHz
        // Measured on Dan glasses: room noise ~250-400, the wearer's speech peaks ~6,000-22,000.
        const val MIN_LEVEL = 1_500.0
        const val START_FRAMES = 3 // 60 ms of speech starts an utterance
        const val PREROLL_FRAMES = 15 // keep 300 ms before it
        const val END_FRAMES = 40 // 800 ms of quiet ends it
        const val MIN_VOICED = 12 // ignore clicks and coughs shorter than ~240 ms
        const val MAX_FRAMES = 600 // 12 s cap
    }
}
