package com.dash.control

import android.os.SystemClock
import com.dash.ChatLogin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.webrtc.DataChannel

/** OpenAI's Skydive: it watches the video track and sends its own computer-use commands. */
internal class SkydiveModel(private val host: LiveHost) : LiveModel {
    override val streamsScreen = true
    override val speaks = false
    override val textOnly = true
    override val channelLabel = ""
    override fun channelInit() = DataChannel.Init().apply { negotiated = true; id = 0 }

    private val login = ChatLogin(host.context)
    @Volatile private var exchange: DashSignaling? = null
    @Volatile private var closed = false
    private val calls: DashCalls = DashCalls(host.context, host::send, host::activate, { outcome ->
        when (outcome) {
            DashCalls.Outcome.FINISHED -> host.finish(null)
            DashCalls.Outcome.FAILED -> host.finish("Session declined or interrupted")
            DashCalls.Outcome.ACCESS_DENIED -> host.finish("Skydive access denied", denied = true, server = calls.reason)
        }
    }, host::dispatch)

    override suspend fun connect(offer: String): String {
        val answer = try {
            withContext(Dispatchers.IO) {
                var refresh = false
                val signal = DashSignaling({ login.access(refresh) }, SystemClock::elapsedRealtime,
                    host.handshakeMs, Dispatchers.IO.asExecutor()).also { exchange = it }
                if (closed) error("Stopped")
                try { signal.answer(offer, true) }
                catch (e: DashSignaling.Status) {
                    if (e.code != 401 || closed) throw e
                    refresh = true
                    signal.answer(offer, true)
                }
            }
        } catch (e: DashSignaling.Status) {
            throw LiveError("Skydive HTTP ${e.code} ${e.category}", e.accessDenied())
        }
        calls.post("start", JSONObject().put("id", answer.id()).put("task", host.task).put("ink", true))
        return answer.sdp()
    }

    override fun receive(message: String) = calls.post("event", message)
    override fun frame(info: JSONObject) = calls.post("frame", info)
    override fun interrupt() = calls.post("interrupt")

    override fun close() {
        closed = true
        exchange?.close()
        calls.close()
    }
}
