package com.dash.control

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService

/**
 * Spots "Hey Dani" in 100 ms chunks of 16 kHz PCM on the phone. Fires on the first partial result that
 * holds it, without waiting for the speaker to pause. [load] may run on any thread; the rest
 * belongs to the audio thread.
 */
internal class WakeSpotter(private val context: Context) : AutoCloseable {
    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var closed = false

    /** Blocks while the bundled model is unpacked and read. False when it cannot be. */
    fun load(): Boolean = try {
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        val loaded = Model(StorageService.sync(context, "wake-en-us-0.15", "dani-wake"))
        synchronized(this) { if (closed) loaded.close() else model = loaded }
        true
    } catch (_: LinkageError) {
        false
    } catch (_: Exception) {
        false
    }

    /** True once per wake word. False while the model is still loading. */
    @Synchronized
    fun heard(pcm: ByteArray): Boolean {
        // Measured with these settings; setPartialWords(true) breaks partial detection.
        val decoder = recognizer ?: Recognizer(model ?: return false, 16_000f, GRAMMAR).also {
            it.setEndpointerMode(Recognizer.EndpointerMode.SHORT)
            recognizer = it
        }
        // When an utterance ends on this very chunk its words are in the result, no longer in the partial.
        val ended = decoder.acceptWaveForm(pcm, pcm.size)
        // Whole words: "hey daniel" is someone else.
        val words = JSONObject(if (ended) decoder.result else decoder.partialResult)
            .optString(if (ended) "text" else "partial").split(' ')
        // Anywhere in what was heard so far: someone may have been talking just before.
        val woke = words.zipWithNext().any { (first, second) -> first == "hey" && (second == "dani" || second == "danny") }
        if (woke) decoder.reset()
        return woke
    }

    /** Forgets audio heard before a gap. */
    @Synchronized
    fun reset() {
        recognizer?.reset()
    }

    @Synchronized
    override fun close() {
        closed = true
        recognizer?.close()
        recognizer = null
        model?.close()
        model = null
    }

    private companion object {
        // The grammar of glasses/HeyDani: near misses keep other names from becoming the wake phrase.
        val GRAMMAR = JSONArray(buildList {
            addAll(listOf("hey danny", "hey dani", "[unk]", "hey dan", "hey daniel", "hey denise",
                "hey annie", "hey tony", "hi", "okay", "hey johnny", "hey donald", "hey benny",
                "hey don", "hey dad", "hey penny", "hey donna", "hey day", "hey denny", "hey honey",
                "hey donny", "hey daddy", "hey sally"))
            repeat(3) { add("hey dani"); add("hey danny") }
        }).toString()
    }
}
