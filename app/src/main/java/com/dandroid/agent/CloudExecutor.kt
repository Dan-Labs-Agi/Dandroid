package com.dandroid.agent

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * A cloud brain for the same loop [Orchestrator] already runs.
 *
 * The local Sico model takes a screenshot. A free DeepSeek lane is text-only, so this executor
 * sends the accessibility tree instead of pixels: [screenText] supplies it, and whatever builds
 * the executor wires it to the running accessibility service (ScreenReader / SkydiveWindows).
 *
 * Search is not duplicated here. Point [Config.baseUrl] at the free-duckduck router and the router
 * adds web_search itself (see its websearch.mjs); point it straight at a lane and the model simply
 * answers without search. One place owns the tool loop.
 *
 * The output contract is Sico's, unchanged: `<summary>…</summary><tool_call>{json}</tool_call>`,
 * parsed by [ActionParser], so the executor, the safety gate and the action layer stay as they are.
 */
class CloudExecutor(
    private val config: Config,
    private val screenText: suspend () -> String,
    private val transport: suspend (JSONObject) -> String = { postJson(config, it) },
) : Executor {

    /** Token counts the lane reported for the last step. Zero when the lane reported none. */
    @Volatile var lastPromptTokens: Int = 0
        private set
    @Volatile var lastCompletionTokens: Int = 0
        private set

    data class Config(
        val baseUrl: String,
        val model: String = "auto",
        val apiKey: String = "",
        val timeoutMs: Int = 90_000,
        val maxScreenChars: Int = 6_000,
        val historySteps: Int = 6,
    )

    companion object {
        private const val TAG = "DandroidAgent"
        private const val MAX_TOKENS = 400
        private const val PREFS = "cloud_brain"

        /**
         * Said verbatim when no base URL is saved. There is deliberately no default: the router is a
         * loopback endpoint on a computer, so a baked-in 127.0.0.1 would fail silently on the phone
         * and look like a broken app.
         */
        const val NOT_SET = "Cloud brain is not set up. Open More options, then Cloud brain, and enter a base URL. " +
            "Nothing is assumed: a phone cannot reach a router that listens on a computer's loopback."

        /** Reads the base URL, model and key saved in Settings. Returns null when unset. */
        fun fromPrefs(context: Context, screenText: suspend () -> String): CloudExecutor? {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val base = prefs.getString("baseUrl", null)?.trim().orEmpty()
            if (base.isEmpty()) return null
            return CloudExecutor(
                Config(
                    baseUrl = base,
                    model = prefs.getString("model", "auto")?.trim().orEmpty().ifEmpty { "auto" },
                    apiKey = prefs.getString("apiKey", "")?.trim().orEmpty(),
                ),
                screenText,
            )
        }

        /** What Settings shows as the current state, including the unset case. */
        fun describe(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val base = prefs.getString("baseUrl", null)?.trim().orEmpty()
            if (base.isEmpty()) return "Cloud brain: not set"
            val model = prefs.getString("model", "auto")?.trim().orEmpty().ifEmpty { "auto" }
            return "Cloud brain: $base ($model)"
        }

        fun savedBaseUrl(context: Context): String =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("baseUrl", null)?.trim().orEmpty()

        fun savedModel(context: Context): String =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("model", null)?.trim().orEmpty()

        fun savedKey(context: Context): String =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("apiKey", null)?.trim().orEmpty()

        /** Same fields Settings writes. Kept here so the UI cannot drift from what the executor reads. */
        fun save(context: Context, baseUrl: String, model: String, apiKey: String) {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("baseUrl", baseUrl.trim())
                .putString("model", model.trim().ifEmpty { "auto" })
                .putString("apiKey", apiKey.trim())
                .apply()
        }

        private suspend fun postJson(config: Config, body: JSONObject): String = withContext(Dispatchers.IO) {
            val url = URL("${config.baseUrl.trimEnd('/')}/chat/completions")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = config.timeoutMs
                doOutput = true
                setRequestProperty("content-type", "application/json")
                if (config.apiKey.isNotEmpty()) setRequestProperty("authorization", "Bearer ${config.apiKey}")
            }
            try {
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IllegalStateException("cloud brain HTTP $code: ${text.take(300)}")
                text
            } finally {
                conn.disconnect()
            }
        }
    }

    override suspend fun predict(task: String, history: List<String>, screenshot: File): Prediction {
        val started = System.currentTimeMillis()
        val screen = runCatching { screenText() }.getOrElse {
            Log.w(TAG, "screen text unavailable: ${it.message}")
            ""
        }
        val user = buildString {
            append(SicoPrompt.user(task, history.takeLast(config.historySteps)))
            append("\n\nScreen (accessibility tree, text only; no screenshot is available to you):\n")
            append(screen.take(config.maxScreenChars).ifBlank { "(the screen could not be read)" })
            append("\n\nReply with exactly one <summary>…</summary> and one <tool_call>{json}</tool_call>. No other text.")
        }
        val body = JSONObject()
            .put("model", config.model)
            .put("max_tokens", MAX_TOKENS)
            .put("temperature", 0)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", SicoPrompt.SYSTEM))
                    .put(JSONObject().put("role", "user").put("content", user)),
            )
        val raw = transport(body)
        val parsed = JSONObject(raw)
        parsed.optJSONObject("usage")?.let { usage ->
            lastPromptTokens = usage.optInt("prompt_tokens", 0)
            lastCompletionTokens = usage.optInt("completion_tokens", 0)
        }
        val content = parsed
            .optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content").orEmpty()
        if (content.isBlank()) throw IllegalStateException("cloud brain returned no content")
        val ms = System.currentTimeMillis() - started
        // ActionParser throws on anything malformed, which the Orchestrator already handles.
        return Prediction(ActionParser.parse(content), ActionParser.summary(content), content, ms, "cloud")
    }
}
