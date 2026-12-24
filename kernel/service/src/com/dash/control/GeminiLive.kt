package com.dash.control

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import org.webrtc.DataChannel
import java.util.concurrent.TimeUnit

/**
 * Gemini Live straight from Google, over its Live Interactions WebRTC endpoint. Voice runs on audio
 * tracks. Pictures of the screen and function calls share the "events" data channel.
 *
 * Pictures go as JPEG rather than a video track: Gemini samples one frame a second either way, its
 * docs don't promise H.264, and this lets [LiveHost.picture] check every frame before it leaves.
 */
internal class GeminiLive(host: LiveHost, private val key: () -> String) : FunctionCallingModel(host, "Gemini") {
    private companion object {
        val API = "https://generativelanguage.googleapis.com/v1beta/interactions".toHttpUrl()
        val JSON = "application/json".toMediaType()
        const val MAX_ANSWER = 131_072L
    }

    override val channelLabel = "events"
    override val opensChannel = true
    override fun channelInit() = DataChannel.Init()

    private val http = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(host.handshakeMs.toLong(), TimeUnit.MILLISECONDS).build()

    override suspend fun connect(offer: String): String = withContext(Dispatchers.IO) {
        val session = post(null, GeminiProtocol.create(host.task.isEmpty())).optString("id")
        if (session.isBlank()) throw LiveError("Gemini didn’t start a session")
        val answer = post(session, JSONObject().put("offer_sdp", offer)).optString("answer_sdp")
        if (!answer.startsWith("v=0")) throw LiveError("Gemini sent an invalid answer")
        answer
    }

    private fun post(session: String?, body: JSONObject): JSONObject {
        if (closed) throw LiveError("Stopped")
        val url = if (session == null) API else API.newBuilder().addPathSegment("$session:webrtc").build()
        val request = Request.Builder().url(url).header("x-goog-api-key", key())
            .post(body.toString().toByteArray().toRequestBody(JSON)).build()
        return http.newCall(request).execute().use { response ->
            val source = response.body!!.source()
            if (source.request(MAX_ANSWER + 1)) throw LiveError("Gemini’s answer was too large")
            val text = source.buffer.readUtf8()
            if (!response.isSuccessful) throw LiveError(GeminiProtocol.httpProblem(response.code, text))
            JSONObject(text)
        }
    }

    override fun opened() = host.activate()
    override fun sendPicture(jpeg: ByteArray) = host.send(GeminiProtocol.picture(jpeg))
    override fun sendTask(text: String, screen: GeminiProtocol.Shown) =
        host.send(GeminiProtocol.text(GeminiProtocol.withButtons(text, screen)))
    override fun sendResult(call: GeminiProtocol.Event.Call, problem: String?, screen: GeminiProtocol.Shown) =
        host.send(GeminiProtocol.result(call, problem, screen))

    override fun receive(message: String) {
        val events = try { GeminiProtocol.parse(message) } catch (_: JSONException) { return host.finish("Invalid message") }
        for (event in events) when (event) {
            is GeminiProtocol.Event.Call -> called(event)
            GeminiProtocol.Event.Interrupted -> interrupted()
            is GeminiProtocol.Event.Ended -> host.finish(if (event.failed) "Gemini ended the session" else null)
            // Not always fatal. If it is, the channel closes or a status update follows.
            is GeminiProtocol.Event.Problem -> Log.w("Dash", "Gemini error ${event.code}")
            GeminiProtocol.Event.Other -> Unit
        }
    }

    /** Frees the free tier's session slot at once instead of leaving it to time out. */
    override fun goodbye() = GeminiProtocol.complete()

    override fun close() {
        super.close()
        http.dispatcher.cancelAll()
    }
}
