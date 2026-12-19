package com.dandroid.glasses

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONException
import org.json.JSONObject
import java.net.Proxy
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** A single, non-resumable voice session. All callbacks and microphone writes run on main. */
internal class VoiceSocket(private val listener: Listener) : WebSocketListener(), AutoCloseable {
    interface Listener {
        fun onReady(model: String)
        fun onSpeech(active: Boolean)
        fun onPlayback(samples: ShortArray): Int
        fun onInterrupt()
        fun onTask(text: String)
        fun onVoiceError(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val inbox = VoiceInbox { main.post(it) }
    private val mic = VoiceFrames()
    private var socket: WebSocket? = null
    private var playback: VoicePlayback? = null
    private val rate get() = playback?.rate ?: 0
    private var nextFrame = 0L
    private var sending = false
    private var lastReport = 0L
    private val closed get() = inbox.closed

    fun open(pairing: VoicePairing) {
        if (closed) return
        val request = Request.Builder().url(pairing.url)
            .header("Authorization", "Bearer ${pairing.token}").build()
        val client = if (request.url.isHttps) remote else usb
        socket = client.newWebSocket(request, this)
    }

    fun input(samples: ShortArray, count: Int) {
        if (!inbox.accepting) return
        if (!mic.append(samples, count)) return fail("Voice connection fell behind. Try Talk again.")
        pump()
    }

    /** The service flushes the glasses immediately; mute in-flight audio until the gateway catches up. */
    fun interrupt() = inbox.outgoing {
        val ws = socket ?: return@outgoing
        val output = playback ?: return@outgoing
        output.interrupt()
        if (!ws.send("{\"type\":\"interrupt\"}")) fail("Voice connection closed.")
    }

    // Pace the post-wake audio held during setup instead of sending a burst. A bounded
    // catch-up rate brings the two clocks back together without replaying any audio.
    private fun pump(): Unit = inbox.outgoing {
        if (sending || rate == 0 || !mic.hasFrame) return@outgoing
        val ws = socket ?: return@outgoing
        val now = SystemClock.uptimeMillis()
        val congested = ws.queueSize() > rate / 2
        if (congested || now < nextFrame) {
            sending = true
            main.postAtTime({ sending = false; pump() }, if (congested) now + 20 else nextFrame)
            return@outgoing
        }
        if (!ws.send(mic.take(rate).toByteString())) return@outgoing fail("Voice connection closed.")
        nextFrame = maxOf(now + 5, maxOf(nextFrame, now - 10) + if (mic.size >= 960) 17 else 20)
        if (mic.hasFrame) {
            sending = true
            main.postAtTime({ sending = false; pump() }, nextFrame)
        }
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (text.length > 8192) return inbox.post { fail(INVALID) }
        inbox.post {
            try {
                val event = JSONObject(text)
                when (event.getString("type")) {
                    "ready" -> {
                        val model = event.getString("model")
                        val sampleRate = event.getInt("rate")
                        if (rate != 0 || !validVoiceFormat(model, sampleRate)) return@post fail(INVALID)
                        playback = VoicePlayback(sampleRate)
                        mic.ready()
                        listener.onReady(model)
                        pump()
                    }
                    "error" -> fail(voiceGatewayError(event.optString("code")))
                    "speech" -> if (rate > 0) listener.onSpeech(event.getBoolean("active"))
                    "interrupt" -> playback?.let {
                        val ack = event.optBoolean("ack")
                        it.onInterrupt(ack)
                        if (!ack) listener.onInterrupt()
                    }
                    "task" -> if (rate > 0) {
                        val task = event.getString("text").trim()
                        if (task.length !in 1..2048) return@post fail(INVALID)
                        listener.onTask(task)
                    }
                    else -> fail(INVALID)
                }
            } catch (_: JSONException) { fail(INVALID) }
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (bytes.size !in 2..65536 || bytes.size % 2 != 0) return inbox.post { fail(INVALID) }
        inbox.post {
            val output = playback ?: return@post fail(INVALID)
            val pcm = output.decode(bytes) ?: return@post
            val backlog = listener.onPlayback(pcm)
            val now = SystemClock.uptimeMillis()
            if (rate == 24_000 && now - lastReport >= 100) inbox.outgoing {
                lastReport = now
                webSocket.send("{\"type\":\"backlog\",\"ms\":${backlog.coerceIn(0, 30000)}}")
            }
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        inbox.finish { fail("Voice session ended.") }
        webSocket.close(1000, null)
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        val message = when (response?.code) {
            401, 403 -> "Voice pairing was rejected. Pair again."
            404 -> "Voice gateway not found. Check the pairing address."
            409 -> "Another voice session is active. Wait and try again."
            else -> "Voice gateway unavailable. Check the network or USB reverse connection."
        }
        inbox.finish { fail(message) }
    }

    private fun fail(message: String) {
        if (closed) return
        close()
        listener.onVoiceError(message)
    }

    override fun close() {
        if (closed) return
        inbox.close()
        main.removeCallbacksAndMessages(null)
        playback = null
        mic.clear()
        // Do not deliver queued microphone frames after the user cancels or loses Bluetooth.
        socket?.let { if (it.queueSize() != 0L) it.cancel() else it.close(1000, null) }
        socket = null
    }

    companion object {
        private const val INVALID = "Invalid response from voice gateway."
        private val remote = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(8, TimeUnit.SECONDS)
            .pingInterval(10, TimeUnit.SECONDS).build()
        private val usb by lazy { remote.newBuilder().proxy(Proxy.NO_PROXY).build() }
    }
}

internal fun voiceGatewayError(code: String) = when (code) {
    "overloaded" -> "Voice network is congested. Try again."
    "session_limit" -> "Voice session limit reached."
    "timeout" -> "Voice gateway timed out."
    "chatgpt_login" -> "In the gateway computer’s dandroid/voice folder, run ./node_modules/.bin/codex login and sign in with ChatGPT."
    "chatgpt_unavailable" -> "ChatGPT voice is unavailable. Check your account’s voice access and the gateway’s network connection."
    "chatgpt_version" -> "Update the Dandroid voice gateway, then run npm ci --ignore-scripts in dandroid/voice and restart the gateway."
    "upstream_transport" -> "Voice gateway lost its connection to OpenAI. Check the gateway’s network connection and try again."
    "upstream_error" -> "OpenAI refused voice. Check the gateway’s account access and usage limits."
    else -> "Voice connection ended. Check the gateway."
}

internal fun validVoiceFormat(model: String, rate: Int) = when (model) {
    "gpt-live-1.2" -> rate == 16_000
    "gpt-realtime", "gpt-realtime-2.1", "chatgpt-realtime" -> rate == 24_000
    else -> false
}

internal class VoicePlayback(val rate: Int) {
    private val resampler = if (rate == 24_000) Resampler24to16() else null
    private var pending = 0

    fun interrupt() {
        pending++
        resampler?.reset()
    }

    // A spontaneous server interruption is not an acknowledgement of a local button press.
    fun onInterrupt(ack: Boolean) {
        if (!ack) resampler?.reset()
        else if (pending > 0) pending--
    }

    fun decode(bytes: ByteString): ShortArray? {
        if (pending != 0) return null
        val data = bytes.asByteBuffer().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val pcm = ShortArray(data.remaining()).also { data.get(it) }
        return resampler?.process(pcm) ?: pcm
    }
}

/** Backpressure OkHttp's single reader rather than filling the main queue with audio. */
internal class VoiceInbox(private val dispatch: (Runnable) -> Unit) {
    private val room = Semaphore(4) // At most four pending messages, each capped at 64 KiB.
    private enum class State { OPEN, CLOSING, CLOSED }
    @Volatile private var state = State.OPEN
    val accepting get() = state == State.OPEN
    val closed get() = state == State.CLOSED

    inline fun outgoing(send: () -> Unit) {
        synchronized(this) { if (accepting) send() }
    }

    fun post(deliver: () -> Unit) {
        if (!accepting) return
        room.acquireUninterruptibly()
        if (!accepting) return
        dispatch(Runnable {
            room.release()
            if (!closed) deliver()
        })
    }

    // Stop writes before acknowledging a peer close, but let earlier events
    // (especially a specific gateway error) run ahead of the terminal callback.
    @Synchronized fun finish(deliver: () -> Unit) {
        if (!accepting) return
        state = State.CLOSING
        dispatch(Runnable { if (!closed) deliver() })
    }

    @Synchronized fun close() {
        state = State.CLOSED
        room.release() // Unblock the reader even if main removes all pending callbacks.
    }
}
