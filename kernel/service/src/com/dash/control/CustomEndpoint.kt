package com.dash.control

import com.dash.BuildConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit.SECONDS

internal enum class CustomApi(val label: String) {
    OPENAI("OpenAI-compatible"),
    ANTHROPIC("Anthropic-compatible"),
}

/** One non-streaming text completion. Only the caller decides what task or screen text to send. */
internal class CustomEndpoint private constructor(
    val api: CustomApi,
    baseUrl: String,
    model: String,
    apiKey: String,
    allowLoopback: Boolean,
) {
    constructor(api: CustomApi, baseUrl: String, model: String, apiKey: String) :
        this(api, baseUrl, model, apiKey, BuildConfig.DEBUG)

    val model = model.trim().also { require(it.isNotEmpty()) { "Enter a model name." } }
    private val key = apiKey.also {
        require(it.all { ch -> ch in ' '..'~' }) { "The API key contains invalid characters." }
    }.trim(' ')
    val baseUrl: String
    private val url: HttpUrl

    init {
        val base = parseBaseUrl(baseUrl, api, allowLoopback)
        this.baseUrl = base.toString()
        val segments = base.pathSegments
        val last = segments.last()
        val chat = last == "completions" && segments.getOrNull(segments.size - 2) == "chat"
        val messages = last == "messages"
        val full = if (api == CustomApi.OPENAI) chat else messages
        require(full || last !in TERMINAL_OPERATIONS) {
            "Enter a base URL or the full API URL for the selected protocol."
        }
        url = if (full) base else base.newBuilder().addPathSegments(
            if (api == CustomApi.OPENAI) "chat/completions" else "messages",
        ).build()
    }

    /** Whether this endpoint can be held to a reply shape and told not to reason. */
    internal val strict get() = baseUrl.toHttpUrlOrNull()?.let(::takesEffort) == true
    internal fun containsCredential(text: String): Boolean = key.isNotEmpty() && text.contains(key)

    private val client get() = if (url.isHttps) HTTP else LOOPBACK_HTTP

    /** Where the last [complete] spent its time, for the step log: "reused" or "new connection", then the provider's own time if it reports one. */
    @Volatile var lastCall = ""
        private set

    private class Opened : EventListener() {
        @Volatile var yes = false
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) { yes = true }
    }

    /**
     * Opens the pooled connection that [complete] reuses. Sends no key, model or text, and ignores the
     * answer: a failure here shows up in the real request. Blocking; call it off the main thread.
     */
    fun warm() {
        val origin = url.newBuilder().encodedPath("/").build()
        try {
            client.newCall(Request.Builder().url(origin).head().build()).execute().close()
        } catch (_: IOException) {
        }
    }

    /** [jpeg]: a picture of the screen to send beside [input], for a screen that has no readable controls. */
    suspend fun complete(system: String, input: String, jpeg: ByteArray? = null, effort: String? = null, schema: String? = null,
                         room: Int = 4_096): String {
        if (containsCredential(input)) throw LiveError("Remove the endpoint key from the message before sending it.")
        val content: Any = if (jpeg == null) input else {
            val data = java.util.Base64.getEncoder().encodeToString(jpeg)
            JSONArray().put(JSONObject().put("type", "text").put("text", input)).put(when (api) {
                CustomApi.OPENAI -> JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$data"))
                CustomApi.ANTHROPIC -> JSONObject().put("type", "image")
                    .put("source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", data))
            })
        }
        val user = JSONObject().put("role", "user").put("content", content)
        val body = JSONObject().put("model", model).put("stream", false)
        val request = Request.Builder().url(url).header("Accept", "application/json")
        when (api) {
            CustomApi.OPENAI -> {
                val instructions = JSONObject().put("role", "system").put("content", system)
                body.put("messages", JSONArray().put(instructions).put(user))
                // OpenAI's current field also budgets reasoning; compatible proxies often only accept max_tokens.
                if (url.isOfficial("api.openai.com")) body.put("max_completion_tokens", room)
                else body.put("max_tokens", room)
                if (url.isOfficial("api.deepseek.com")) body.put("thinking", JSONObject().put("type", "disabled"))
                // How long the model may reason. Left to the model unless asked, and only sent where it is known to be taken.
                if (effort != null && takesEffort(url)) body.put("reasoning_effort", effort)
                // The reply is then generated inside this shape, so it cannot be malformed. Same hosts only.
                if (schema != null && takesEffort(url)) body.put("response_format", JSONObject().put("type", "json_schema")
                    .put("json_schema", JSONObject().put("name", "action").put("schema", JSONObject(schema))))
                if (key.isNotEmpty()) request.header("Authorization", "Bearer $key")
            }
            CustomApi.ANTHROPIC -> {
                body.put("system", system).put("messages", JSONArray().put(user)).put("max_tokens", 512)
                request.header("anthropic-version", "2023-06-01")
                if (key.isNotEmpty()) request.header("x-api-key", key)
            }
        }
        val payload = body.toString().toRequestBody(JSON)
        // In addition to disabled retries and redirects, prevent HTTP follow-ups (e.g. Retry-After: 0).
        val oneShot = object : RequestBody() {
            override fun contentType() = payload.contentType()
            override fun contentLength() = payload.contentLength()
            override fun writeTo(sink: BufferedSink) = payload.writeTo(sink)
            override fun isOneShot() = true
        }
        val opened = Opened()
        val call = client.newCall(request.tag(Opened::class.java, opened).post(oneShot).build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(networkError(e)))
                }

                override fun onResponse(call: Call, response: Response) {
                    val server = response.header("fireworks-server-processing-time")?.toDoubleOrNull()
                    val tokensIn = response.header("fireworks-prompt-tokens")?.toIntOrNull()
                    fun describe(tokensOut: Int?) {
                        lastCall = (if (opened.yes) "new connection" else "reused") +
                            (tokensIn?.let { ", $it tokens in" } ?: "") + (tokensOut?.let { ", $it tokens out" } ?: "") +
                            (server?.let { ", server ${(it * 1000).toInt()} ms" } ?: "")
                    }
                    describe(null)
                    val result = try {
                        Result.success(response.use { readAnswer(it, ::describe) })
                    } catch (e: LiveError) {
                        Result.failure(e)
                    } catch (_: JSONException) {
                        Result.failure(invalidResponse())
                    } catch (e: IOException) {
                        Result.failure(networkError(e))
                    }
                    continuation.resumeWith(result)
                }
            })
        }
    }

    /** [measured] gets the provider's count of the tokens it wrote, when it reports one. */
    private fun readAnswer(response: Response, measured: (Int?) -> Unit = {}): String {
        if (!response.isSuccessful) throw httpError(response.code)
        val body = response.body ?: throw invalidResponse()
        if (body.contentLength() > MAX_RESPONSE_BYTES) throw invalidResponse()
        val source = body.source()
        if (source.request(MAX_RESPONSE_BYTES + 1)) throw invalidResponse()
        val json = JSONTokener(source.readUtf8())
        val data = json.nextValue() as? JSONObject ?: throw invalidResponse()
        if (json.nextClean() != '\u0000' || !data.isNull("error")) throw invalidResponse()
        data.optJSONObject("usage")?.let { usage ->
            measured(usage.optInt(if (api == CustomApi.OPENAI) "completion_tokens" else "output_tokens", -1).takeIf { it >= 0 })
        }
        val text = when (api) {
            CustomApi.OPENAI -> {
                val choice = data.getJSONArray("choices").getJSONObject(0)
                checkStop(choice, "finish_reason", "stop")
                val message = choice.getJSONObject("message")
                if (!message.isNull("refusal") && (message.opt("refusal") as? String)?.isNotBlank() != false) {
                    throw blocked()
                }
                message.opt("content") as? String ?: throw invalidResponse()
            }
            CustomApi.ANTHROPIC -> {
                checkStop(data, "stop_reason", "end_turn", "stop_sequence")
                val blocks = data.getJSONArray("content")
                buildString {
                    for (i in 0 until blocks.length()) {
                        val block = blocks.getJSONObject(i)
                        when (block.opt("type") as? String) {
                            "text" -> append(block.opt("text") as? String ?: throw invalidResponse())
                            "thinking", "redacted_thinking" -> Unit
                            "refusal" -> throw blocked()
                            else -> throw invalidResponse()
                        }
                    }
                }
            }
        }
        if (containsCredential(text)) throw LiveError("The custom endpoint returned a credential instead of a usable response.")
        return text.trim().ifEmpty { throw invalidResponse() }
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private const val MAX_RESPONSE_BYTES = 128 * 1024L
        private const val TIMEOUT = "The custom endpoint timed out."
        private val LOOPBACK = setOf("localhost", "127.0.0.1", "::1")
        private val TERMINAL_OPERATIONS = setOf("messages", "completions", "responses", "embeddings", "models", "count_tokens")
        private val HTTP = OkHttpClient.Builder()
            .eventListenerFactory { it.request().tag(Opened::class.java) ?: EventListener.NONE }
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(10, SECONDS).readTimeout(45, SECONDS).callTimeout(45, SECONDS).build()
        private val LOOPBACK_HTTP by lazy { HTTP.newBuilder().proxy(Proxy.NO_PROXY).build() }

        // JVM tests can exercise real HTTP on loopback even when run against a release variant.
        internal fun forLoopbackTest(api: CustomApi, baseUrl: String, model: String, apiKey: String = "") =
            CustomEndpoint(api, baseUrl, model, apiKey, allowLoopback = true)

        fun takesEffort(url: HttpUrl) = url.isOfficial("api.fireworks.ai")
        private fun HttpUrl.isOfficial(hostname: String) = isHttps && host == hostname && port == 443

        private fun parseBaseUrl(value: String, api: CustomApi, allowLoopback: Boolean): HttpUrl {
            val text = value.trim()
            val uri = try { URI(text) } catch (_: URISyntaxException) { null }
            val authority = uri?.rawAuthority ?: throw IllegalArgumentException("Enter a valid endpoint URL.")
            require('@' !in authority) { "The endpoint URL must not include credentials." }
            require(uri.rawQuery == null && uri.rawFragment == null) {
                "The endpoint URL must not include a query or fragment."
            }
            val parsed = text.toHttpUrlOrNull() ?: throw IllegalArgumentException("Enter a valid HTTP or HTTPS endpoint URL.")
            require(parsed.isHttps || allowLoopback && parsed.host in LOOPBACK) {
                "Use HTTPS for the custom endpoint."
            }
            val path = parsed.encodedPath.trimEnd('/')
            // Only the official bare origins imply /v1; custom gateways keep whatever prefix was entered.
            val officialHost = if (api == CustomApi.OPENAI) "api.openai.com" else "api.anthropic.com"
            val canonicalPath = path.ifEmpty { if (parsed.isOfficial(officialHost)) "/v1" else "/" }
            return if (canonicalPath == parsed.encodedPath) parsed else parsed.newBuilder().encodedPath(canonicalPath).build()
        }

        private fun checkStop(json: JSONObject, field: String, normal: String, other: String? = null) {
            if (json.isNull(field)) return // Some compatible gateways omit it.
            when (json.opt(field)) {
                normal, other -> Unit
                "content_filter", "refusal" -> throw blocked()
                "length", "max_tokens" -> throw LiveError("The custom endpoint response was cut short.", reason = CustomDecision.CUT_SHORT)
                else -> throw invalidResponse()
            }
        }

        private fun blocked() = LiveError("The custom endpoint blocked this request.")
        private fun invalidResponse() = LiveError("The custom endpoint returned an invalid or empty response.")

        private fun networkError(e: IOException): LiveError = LiveError(
            if (e is InterruptedIOException) TIMEOUT else "Couldn’t connect to the custom endpoint. Check its URL and your connection.",
        )

        private fun httpError(code: Int) = LiveError(when (code) {
            in 300..399 -> "The custom endpoint tried to redirect. Enter its final API URL."
            400, 422 -> "The custom endpoint rejected the request. Check the protocol and model name."
            401 -> "The custom endpoint rejected authentication. Check the API key."
            402 -> "The custom endpoint is out of credits or requires billing. Check its usage limits."
            403 -> "The custom endpoint denied access. Check the API key and model permissions."
            404 -> "The custom endpoint or model wasn’t found. Check the URL and model name."
            408, 504 -> TIMEOUT
            429 -> "The custom endpoint is rate-limited. Try again later."
            in 500..599 -> "The custom endpoint is unavailable. Try again later."
            else -> "The custom endpoint returned HTTP $code."
        }, denied = code in 401..403)
    }
}
