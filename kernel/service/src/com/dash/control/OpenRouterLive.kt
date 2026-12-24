package com.dash.control

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONException
import org.webrtc.DataChannel
import java.util.concurrent.TimeUnit

/**
 * Gemini Live through OpenRouter. Its realtime endpoint is WebSocket only, so this carries the voice
 * itself instead of using [DashPeer]'s WebRTC connection. Screen capture and phone control are shared.
 */
internal class OpenRouterLive(host: LiveHost, private val key: String) : FunctionCallingModel(host, "Gemini") {
    private companion object {
        val API = "https://openrouter.ai/api/alpha/realtime".toHttpUrl()
        const val MAX_MESSAGE = 2_000_000
        /** About five seconds of voice. Past this the link is too slow, and old speech is no use. */
        const val MAX_QUEUE = 320_000L
    }

    override val usesWebRtc = false
    override val channelLabel = ""
    override fun channelInit() = DataChannel.Init()

    private val http = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(host.handshakeMs.toLong(), TimeUnit.MILLISECONDS).pingInterval(10, TimeUnit.SECONDS).build()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var voice: PhoneAudio? = null

    override suspend fun connect(offer: String): String {
        val open = CompletableDeferred<Unit>()
        val request = Request.Builder().url(API.newBuilder().addQueryParameter("model", OpenRouterProtocol.MODEL).build())
            .header("Authorization", "Bearer $key").build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(OpenRouterProtocol.configure(host.task.isEmpty()))
                open.complete(Unit)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > MAX_MESSAGE) host.finish("Invalid message") else receive(text)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                host.finish(OpenRouterProtocol.closeProblem(code, reason))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!open.completeExceptionally(LiveError(OpenRouterProtocol.httpProblem(response?.code))))
                    host.finish("Connection lost")
            }
        })
        open.await()
        host.activate()
        return ""
    }

    override fun started() {
        if (host.task.isEmpty()) voice = PhoneAudio(host.context, OpenRouterProtocol.RATE,
            heard = { pcm, size ->
                val link = socket
                if (link != null && link.queueSize() < MAX_QUEUE) link.send(OpenRouterProtocol.audio(pcm, size))
            },
            failed = { host.finish("Couldn’t use the microphone") }).also { it.start() }
        super.started()
        if (closed) voice?.close()
    }

    private fun send(message: String) {
        if (!closed && socket?.send(message) != true) host.finish("Connection lost")
    }

    override fun sendPicture(jpeg: ByteArray) = send(OpenRouterProtocol.picture(jpeg))
    override fun sendTask(text: String, screen: GeminiProtocol.Shown) {
        send(OpenRouterProtocol.message(GeminiProtocol.withButtons(text, screen), screen.jpeg))
        send(OpenRouterProtocol.respond())
    }
    override fun sendResult(call: GeminiProtocol.Event.Call, problem: String?, screen: GeminiProtocol.Shown) {
        if (screen.jpeg != null) send(OpenRouterProtocol.message(null, screen.jpeg))
        send(OpenRouterProtocol.result(call, problem, screen))
    }

    override fun receive(message: String) {
        val event = try { OpenRouterProtocol.parse(message) } catch (_: JSONException) { return host.finish("Invalid message") }
        when (event) {
            is OpenRouterProtocol.Event.Audio -> voice?.play(event.pcm)
            is OpenRouterProtocol.Event.Call -> called(event.call)
            OpenRouterProtocol.Event.Interrupted -> {
                voice?.hush()
                interrupted()
            }
            // Fatal ones also close the socket.
            is OpenRouterProtocol.Event.Problem -> Log.w("Dash", "OpenRouter error ${event.code}")
            OpenRouterProtocol.Event.Other -> Unit
        }
    }

    override fun close() {
        super.close()
        voice?.close()
        socket?.let { if (!it.close(1000, null)) it.cancel() }
    }
}
