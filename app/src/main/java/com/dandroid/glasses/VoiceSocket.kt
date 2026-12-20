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
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** One direct Realtime session. Only decoded glasses audio enters this socket. */
internal class VoiceSocket(private val listener: Listener, val provider: VoiceProvider) : WebSocketListener(), AutoCloseable {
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
    private val session: VoiceProtocol = when (provider) {
        VoiceProvider.OPENAI -> RealtimeSession(listener, ::send, SystemClock::elapsedRealtime)
        VoiceProvider.GEMINI -> GeminiLiveSession(listener, ::send)
    }
    private var nextFrame = 0L
    private var sending = false
    private val tick = Runnable { sending = false; pump() }

    fun open(request: Request) {
        if (inbox.accepting) socket = client.newWebSocket(request, this)
    }

    fun input(samples: ShortArray, count: Int) {
        if (!inbox.accepting) return
        if (!mic.append(samples, count)) return fail("Voice connection fell behind. Try Talk again.")
        pump()
    }

    fun interrupt() = inbox.outgoing { session.interrupt() }
    fun backlog(ms: Int) = session.backlog(ms)

    private fun send(text: String) = inbox.outgoing {
        if (socket?.send(text) != true) fail("Voice connection closed.")
    }

    // Feed 20 ms chunks, catching up gently after the handshake instead of bursting at the server.
    private fun pump() {
        if (sending || !inbox.accepting || !session.ready || !mic.hasFrame) return
        val ws = socket ?: return
        val now = SystemClock.uptimeMillis()
        if (ws.queueSize() > 16_384L) {
            nextFrame = now + 20
        } else if (now >= nextFrame) {
            session.append(mic.take(session.inputRate))
            nextFrame = maxOf(now + 5, maxOf(nextFrame, now - 10) + if (mic.size >= 960) 17 else 20)
        }
        if (inbox.accepting && mic.hasFrame) {
            sending = true
            main.postAtTime(tick, nextFrame)
        }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        inbox.post { session.start() }
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (text.length > 300_000) return inbox.post { fail("${provider.label} voice message too large.") }
        inbox.post {
            val wasReady = session.ready
            session.receive(text)
            if (!wasReady && session.ready && inbox.accepting) {
                mic.ready()
                pump()
            }
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        // Gemini Live sends its JSON events as binary frames.
        if (provider == VoiceProvider.GEMINI && bytes.size <= 300_000) return onMessage(webSocket, bytes.utf8())
        inbox.post { fail("Unexpected binary response from ${provider.label}.") }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        val message = session.closeMessage(code, reason) ?: "Voice session ended."
        inbox.finish { fail(message) }
        webSocket.close(1000, null)
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        val name = provider.label
        val message = when (response?.code) {
            400, 401 -> "$name rejected the API key. Check it in More options."
            403, 404 -> "Check your $name project’s voice (Live/Realtime) access."
            429 -> "$name API limit reached. Check API billing and limits."
            else -> "Couldn’t reach $name voice. Check your connection and try again."
        }
        inbox.finish { fail(message) }
    }

    private fun fail(message: String) {
        if (inbox.closed) return
        close()
        listener.onVoiceError(message)
    }

    override fun close() {
        if (inbox.closed) return
        inbox.close()
        main.removeCallbacksAndMessages(null)
        mic.clear()
        // Never drain unsent microphone frames after the user ends a call or loses the link.
        socket?.let { if (!session.ready || it.queueSize() != 0L) it.cancel() else it.close(1000, null) }
        socket = null
    }

    private companion object {
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(8, TimeUnit.SECONDS)
            .pingInterval(10, TimeUnit.SECONDS).build()
    }
}

/** Backpressure OkHttp's single reader rather than filling the main queue with audio. */
internal class VoiceInbox(private val dispatch: (Runnable) -> Unit) {
    private val room = Semaphore(4)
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

    // A specific server error queued before a remote close must still reach the wearer.
    @Synchronized fun finish(deliver: () -> Unit) {
        if (!accepting) return
        state = State.CLOSING
        dispatch(Runnable { if (!closed) deliver() })
    }

    @Synchronized fun close() {
        state = State.CLOSED
        room.release()
    }
}
