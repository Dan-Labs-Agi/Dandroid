package com.dash.control

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * OpenRouter's realtime messages: the OpenAI Realtime schema plus its video frame extension. Of the
 * models it serves this way, only Gemini Live takes screen frames and calls functions.
 */
internal object OpenRouterProtocol {
    const val MODEL = "google/gemini-live-1"
    const val RATE = 24_000

    sealed interface Event {
        class Audio(val pcm: ByteArray) : Event
        data class Call(val call: GeminiProtocol.Event.Call) : Event
        data object Interrupted : Event
        data class Problem(val code: String) : Event
        data object Other : Event
    }

    /** Must be the first message: anything sent earlier locks in the defaults. */
    fun configure(voice: Boolean): String {
        val format = { JSONObject().put("type", "audio/pcm").put("rate", RATE) }
        return JSONObject().put("type", "session.update").put("session", JSONObject()
            .put("type", "realtime")
            .put("instructions", GeminiProtocol.instructions(voice))
            .put("output_modalities", JSONArray().put("audio"))
            .put("audio", JSONObject()
                .put("input", JSONObject().put("format", format()).put("turn_detection", JSONObject().put("type", "server_vad")))
                .put("output", JSONObject().put("format", format())))
            .put("tools", GeminiProtocol.tools(voice)).put("tool_choice", "auto")).toString()
    }

    fun audio(pcm: ByteArray, size: Int): String = JSONObject().put("type", "input_audio_buffer.append")
        .put("audio", Base64.getEncoder().encodeToString(if (size == pcm.size) pcm else pcm.copyOf(size))).toString()

    fun picture(jpeg: ByteArray): String = JSONObject().put("type", "input_video_buffer.append")
        .put("video", Base64.getEncoder().encodeToString(jpeg)).toString()

    /** Carries the screen too: video frames alone aren't always seen before the next action. */
    fun message(text: String?, jpeg: ByteArray?): String {
        val content = JSONArray()
        if (jpeg != null) content.put(JSONObject().put("type", "input_image")
            .put("image_url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg)))
        if (text != null) content.put(JSONObject().put("type", "input_text").put("text", text))
        return item(JSONObject().put("type", "message").put("role", "user").put("content", content))
    }

    fun respond(): String = JSONObject().put("type", "response.create").toString()

    /** Gemini continues by itself after a result, so no response.create follows. */
    fun result(call: GeminiProtocol.Event.Call, problem: String?, screen: GeminiProtocol.Shown = GeminiProtocol.Shown()): String = item(JSONObject()
        .put("type", "function_call_output").put("call_id", call.id)
        .put("output", GeminiProtocol.outcome(problem, screen).toString()))

    private fun item(body: JSONObject) = JSONObject().put("type", "conversation.item.create").put("item", body).toString()

    /** Throws [org.json.JSONException] for anything that isn't an event. */
    fun parse(message: String): Event {
        val body = JSONObject(message)
        return when (body.getString("type")) {
            "response.output_audio.delta" -> try { Event.Audio(Base64.getDecoder().decode(body.getString("delta"))) }
                catch (_: IllegalArgumentException) { Event.Problem("invalid_audio") }
            "response.function_call_arguments.done" -> Event.Call(GeminiProtocol.Event.Call(
                body.getString("call_id"), body.getString("name"), JSONObject(body.optString("arguments").ifBlank { "{}" })))
            "input_audio_buffer.speech_started" -> Event.Interrupted
            "error" -> Event.Problem(identifier(body.optJSONObject("error")?.opt("code")?.toString()) ?: "unknown")
            else -> Event.Other
        }
    }

    /** Server text can echo the request, so only a bare identifier is ever kept. */
    fun identifier(value: String?) = value?.takeIf { Regex("[A-Za-z0-9_.-]{1,64}").matches(it) }

    fun httpProblem(status: Int?): String = when (status) {
        null -> "Couldn’t reach OpenRouter. Check your connection"
        401 -> "OpenRouter rejected the API key"
        402 -> "Your OpenRouter account needs credit"
        403 -> "This OpenRouter key doesn’t have realtime access"
        429 -> "OpenRouter’s limit is reached. Try again later"
        503 -> "Gemini Live is busy on OpenRouter. Try again later"
        else -> "OpenRouter couldn’t start a session (HTTP $status)"
    }

    fun closeProblem(code: Int, reason: String): String? = when {
        reason == "idle_timeout" || reason == "max_session_duration" -> "The session reached OpenRouter’s time limit"
        reason == "budget_exhausted" -> "Your OpenRouter credit ran out"
        code == 1000 -> null
        else -> "OpenRouter ended the session" + (identifier(reason)?.let { " ($it)" } ?: "")
    }
}
