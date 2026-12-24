package com.dash.agent

import org.json.JSONObject

/**
 * Parses Sico-GUI output: `<think>…</think><summary>…</summary><tool_call>{json}</tool_call>`.
 * Anything malformed is rejected, never guessed at.
 */
object ActionParser {
    class Invalid(message: String) : Exception(message)

    private val summaryTag = Regex("<summary>(.*?)</summary>", RegexOption.DOT_MATCHES_ALL)
    private val callTag = Regex("<tool_call>(.*?)</tool_call>", RegexOption.DOT_MATCHES_ALL)
    private const val MAX_TEXT = 2000

    fun summary(raw: String): String =
        summaryTag.find(raw.substringAfterLast("</think>"))?.groupValues?.get(1)?.trim().orEmpty()

    fun parse(raw: String): Action {
        val text = raw.substringAfterLast("</think>")
        val calls = callTag.findAll(text).toList()
        if (calls.size != 1) throw Invalid("Expected one <tool_call>, found ${calls.size}")
        val json = try { JSONObject(calls[0].groupValues[1].trim()) }
            catch (e: Exception) { throw Invalid("Tool call is not JSON") }
        return action(json)
    }

    /** One action object, already separated from the model's other output. */
    fun action(json: JSONObject): Action {
        return when (val type = json.optString("action_type")) {
            "click" -> point(json, "coordinate").let { Action.Click(it.first, it.second) }
            "double_tap" -> point(json, "coordinate").let { Action.DoubleTap(it.first, it.second) }
            "long_press" -> point(json, "coordinate").let { Action.LongPress(it.first, it.second) }
            "drag" -> {
                val a = point(json, "start_coordinate")
                val b = point(json, "end_coordinate")
                Action.Drag(a.first, a.second, b.first, b.second)
            }
            "input_text" -> Action.InputText(text(json))
            "answer" -> Action.Answer(text(json))
            "scroll" -> Action.Scroll(when (json.optString("direction", "down").lowercase()) {
                "up" -> Action.Direction.UP
                "down" -> Action.Direction.DOWN
                "left" -> Action.Direction.LEFT
                "right" -> Action.Direction.RIGHT
                else -> throw Invalid("Unknown scroll direction")
            })
            "navigate_back" -> Action.Back
            "navigate_home" -> Action.Home
            "keyboard_enter" -> Action.Enter
            "wait" -> Action.Wait
            "status" -> when (json.optString("goal_status")) {
                "complete" -> Action.Status(true)
                "infeasible" -> Action.Status(false)
                else -> throw Invalid("Unknown goal_status")
            }
            else -> throw Invalid("Unknown action_type '$type'")
        }
    }

    private fun point(json: JSONObject, key: String): Pair<Int, Int> {
        val array = json.optJSONArray(key) ?: throw Invalid("Missing $key")
        if (array.length() != 2) throw Invalid("$key needs two numbers")
        val x = array.optDouble(0, Double.NaN)
        val y = array.optDouble(1, Double.NaN)
        if (x.isNaN() || y.isNaN() || x !in 0.0..1000.0 || y !in 0.0..1000.0) throw Invalid("$key is outside 0..1000")
        return x.toInt() to y.toInt()
    }

    private fun text(json: JSONObject): String {
        val value = json.optString("text")
        if (value.isEmpty() || value.length > MAX_TEXT) throw Invalid("Text must be 1..$MAX_TEXT characters")
        return value
    }
}
