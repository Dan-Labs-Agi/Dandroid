package com.dandroid.glasses

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import kotlin.concurrent.thread

/** Main-thread API. The worker owns every native handle, including during shutdown. */
class HeyDani(
    context: Context,
    private val onReady: () -> Unit,
    private val onWake: () -> Unit,
    private val onFailure: (String) -> Unit
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val window = WakeWindow()
    private var ready = false

    init {
        val app = context.applicationContext
        thread(name = "Hey Dani") {
            try {
                // Only workers wait here. A reconnect must also wait for native teardown.
                synchronized(Companion) {
                    if (window.closed) return@thread
                    LibVosk.setLogLevel(LogLevel.WARNINGS)
                    val path = StorageService.sync(app, "wake-en-us-0.15", "dani-wake")
                    if (!window.closed) Model(path).use { model -> listen(model) }
                }
            } catch (_: LinkageError) {
                fail()
            } catch (_: Exception) {
                fail()
            }
        }
    }

    fun setListening(enabled: Boolean) = window.reset(enabled)

    fun accept(samples: ShortArray, count: Int) {
        if (ready) window.accept(samples, count, SystemClock.elapsedRealtime())
    }

    private fun listen(model: Model) {
        if (window.closed) return
        fun newDecoder() = Recognizer(model, 16_000f, GRAMMAR)

        var batch = WakeWindow.Batch()
        // Cold inference can outlast the entire pending queue. Prime the model with the
        // unused batch's 500 ms of silence, then discard all decoder state before going live.
        newDecoder().use { it.acceptWaveForm(batch.samples, batch.samples.size) }

        var initializing = true
        while (!window.closed) {
            // Prepare the first decoder before advertising readiness; don't rebuild during a call.
            if (!initializing && window.awaitAudio() == null) return
            // A new recognizer also discards Vosk's buffered features and speaker adaptation.
            newDecoder().use { decoder ->
                decoder.setEndpointerMode(Recognizer.EndpointerMode.SHORT)
                decoder.setWords(true)
                if (initializing) {
                    initializing = false
                    main.post {
                        if (!window.closed) {
                            ready = true
                            onReady()
                        }
                    }
                }
                // A reset during native initialization cannot taint a decoder with no PCM yet.
                val session = window.awaitAudio() ?: return
                while (true) {
                    batch = window.take(session, batch) ?: break
                    val endpoint = try {
                        decoder.acceptWaveForm(batch.samples, batch.count)
                    } finally {
                        batch.clear()
                    }
                    // Partials can be revised to include extra words or [unk].
                    if (!endpoint) continue
                    val result = JSONObject(decoder.result)
                    val words = result.optJSONArray("result") ?: continue
                    if (words.length() != 2) continue
                    val confidence = minOf(
                        words.getJSONObject(0).optDouble("conf"),
                        words.getJSONObject(1).optDouble("conf")
                    )
                    if (window.match(session, result.getString("text"), confidence, SystemClock.elapsedRealtime())) {
                        main.post { if (window.confirm(session, SystemClock.elapsedRealtime())) onWake() }
                        break
                    }
                }
            }
        }
    }

    private fun fail() {
        main.post {
            if (!window.closed) {
                close()
                onFailure("Offline Hey Dani recognition is unavailable.")
            }
        }
    }

    override fun close() {
        ready = false
        window.close()
    }

    private companion object {
        // Give both pronunciations more weight than any single competing phrase.
        // A keyword-only grammar forces unrelated names into the nearest wake phrase.
        val GRAMMAR = org.json.JSONArray(buildList<String> {
            addAll(listOf("hey danny", "hey dani", "[unk]", "hey dan", "hey daniel", "hey denise",
                "hey annie", "hey tony", "hi", "okay", "hey johnny", "hey donald", "hey benny",
                "hey don", "hey dad", "hey penny", "hey donna", "hey day", "hey denny", "hey honey",
                "hey donny", "hey daddy", "hey sally"))
            repeat(3) { add("hey dani"); add("hey danny") }
        }).toString()
    }
}
