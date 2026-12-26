package com.dash.control

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Base64

/**
 * Sarvam's realtime speech-to-text over one warm socket, with the client deciding where an utterance
 * ends. An utterance is kept until its transcript arrives and replayed once on a new socket if the
 * old one dies, and every callback names it. One at a time: only a stream that is not [busy] takes another. [tick] connects, keeps the socket alive and gives up on a missing transcript.
 * Callbacks come on the caller's or the socket's thread, and never after [close].
 */
internal class SarvamStream(
    private val key: String,
    private val keyterms: () -> List<String>,
    private val partial: (Said, String) -> Unit,
    private val heard: (Said, String, String?) -> Unit,
    private val trouble: (Said, String) -> Unit,
    private val connector: WebSocket.Factory = OkHttpClient(),
) : AutoCloseable {
    private var socket: WebSocket? = null
    private var begun = false
    private var said: Said? = null
    /** What was sent of [said]. */
    private val utterance = mutableListOf<String>()
    val busy: Boolean @Synchronized get() = said != null
    private var ended = false
    private var silent = false
    private var retried = false
    private var closed = false
    private var connectedAt = System.nanoTime() - IDLE
    private var sentAt = 0L
    private var endedAt = 0L

    @Synchronized
    fun speechStart(of: Said) {
        if (closed) return
        said = of
        utterance.clear()
        ended = false
        retried = false
        send("""{"event":"speech_start"}""")
        of.sound.forEach(::audio)
        if (socket == null) connect()
    }

    @Synchronized
    fun audio(pcm: ByteArray) {
        if (said == null || ended) return
        send("""{"event":"audio_input","audio":"${Base64.getEncoder().encodeToString(pcm)}"}""")
    }

    /** [silent]: nothing was said, so a missing transcript is no failure. */
    @Synchronized
    fun speechEnd(silent: Boolean) {
        if (said == null || ended) return
        send("""{"event":"speech_end"}""")
        ended = true
        this.silent = silent
        endedAt = System.nanoTime()
    }

    @Synchronized
    fun tick() {
        if (closed) return
        val now = System.nanoTime()
        val late = said
        if (late != null && ended && now - endedAt >= ANSWER) {
            drop()
            if (silent) heard(late, "", null) else trouble(late, LOST)
        }
        val open = socket
        if (open == null) {
            if (now - connectedAt >= IDLE) connect()
        } else if (begun && said == null && now - sentAt >= IDLE) {
            // Sarvam closes a socket that hears nothing for 60 s.
            open.send("""{"event":"ping"}""")
            sentAt = now
        }
    }

    private fun send(message: String) {
        if (said != null) utterance += message
        if (begun) socket?.send(message)
        sentAt = System.nanoTime()
    }

    private fun connect() {
        connectedAt = System.nanoTime()
        begun = false
        // Sarvam takes at most 50 terms of 64 characters.
        val terms = (listOf("Dani") + keyterms()).filter { it.isNotBlank() && it.length <= 64 }.distinct().take(50)
        val url = "https://api.sarvam.ai/speech-to-text-realtime/ws".toHttpUrl().newBuilder()
            .addQueryParameter("model", "saaras:v4")
            .addQueryParameter("language_code", "auto")
            .addQueryParameter("stream_type", "fast")
            .addQueryParameter("endpointing", "manual")
            .addQueryParameter("mode", "codemix")
            .addQueryParameter("keyterms", JSONArray(terms).toString())
            .build()
        socket = connector.newWebSocket(Request.Builder().url(url).header("api-subscription-key", key).build(), events)
    }

    private fun drop() {
        said = null
        socket?.cancel()
        socket = null
        begun = false
    }

    /** The socket died. Idle, [tick] replaces it; mid-utterance it is replaced at once, one time. */
    private fun lost(dead: WebSocket) {
        if (dead !== socket) return
        dead.cancel()
        socket = null
        begun = false
        val of = said ?: return
        if (!retried) {
            retried = true
            connect()
        } else {
            said = null
            trouble(of, LOST)
        }
    }

    private fun receive(from: WebSocket, message: String) {
        if (from !== socket) return
        val event = try { JSONObject(message) } catch (_: JSONException) { return }
        when (event.optString("event")) {
            "session.begin" -> {
                begun = true
                if (said != null) utterance.forEach { from.send(it) }
                sentAt = System.nanoTime()
            }
            "transcript.partial" -> said?.let { partial(it, event.optString("text")) }
            "transcript.final" -> said?.let {
                said = null
                heard(it, event.optString("text"), event.opt("language") as? String)
            }
            "error" -> if (event.optBoolean("is_fatal", true)) lost(from)
        }
    }

    private val events = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) =
            synchronized(this@SarvamStream) { receive(webSocket, text) }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) =
            synchronized(this@SarvamStream) { lost(webSocket) }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            synchronized(this@SarvamStream) { lost(webSocket) }
    }

    @Synchronized
    override fun close() {
        closed = true
        drop()
    }

    private companion object {
        const val LOST = "Couldn't reach transcription. Check the connection and try again."
        /** Between pings, and between reconnection attempts while nothing is being said. */
        const val IDLE = 20_000_000_000L
        /** For the transcript, after the utterance ends. */
        const val ANSWER = 8_000_000_000L
    }
}
