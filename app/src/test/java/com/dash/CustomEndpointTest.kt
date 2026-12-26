package com.dash

import com.dash.control.CustomApi
import com.dash.control.CustomEndpoint
import com.dash.control.LiveError
import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

class CustomEndpointTest {
    @Test fun openAiAppendsChatCompletionsToAProxyPrefix() {
        Server { Reply(body = CHAT_ANSWER) }.use { server ->
            val endpoint = server.endpoint(CustomApi.OPENAI, "/tenant/openai/v2/", "fake-test-key")
            assertEquals("tap", complete(endpoint))
            val request = server.requests.remove()
            assertEquals("POST", request.method)
            assertEquals("/tenant/openai/v2/chat/completions", request.path)
            assertEquals("Bearer fake-test-key", request.headers.getFirst("Authorization"))
            assertNull(request.headers.getFirst("x-api-key"))
            assertTrue(request.headers.getFirst("Content-Type").startsWith("application/json"))
            assertEquals("test-model", request.body.getString("model"))
            assertFalse(request.body.getBoolean("stream"))
            assertTrue(request.body.getInt("max_tokens") > 0)
            assertFalse(request.body.has("max_completion_tokens"))
            val messages = request.body.getJSONArray("messages")
            assertEquals("system", messages.getJSONObject(0).getString("role"))
            assertEquals("instructions", messages.getJSONObject(0).getString("content"))
            assertEquals("user", messages.getJSONObject(1).getString("role"))
            assertEquals("typed task", messages.getJSONObject(1).getString("content"))
        }
    }

    @Test fun anthropicPreservesAnExplicitMessagesUrlAndJoinsTextBlocks() {
        Server {
            Reply(body = """{"stop_reason":"end_turn","content":[{"type":"thinking","thinking":"not an answer"},{"type":"text","text":"open "},{"type":"text","text":"Maps"}]}""")
        }.use { server ->
            val endpoint = server.endpoint(CustomApi.ANTHROPIC, "/proxy/v3/messages/", "fake-test-key")
            assertEquals("open Maps", complete(endpoint))
            val request = server.requests.remove()
            assertEquals("POST", request.method)
            assertEquals("/proxy/v3/messages", request.path)
            assertEquals("fake-test-key", request.headers.getFirst("x-api-key"))
            assertEquals("2023-06-01", request.headers.getFirst("anthropic-version"))
            assertNull(request.headers.getFirst("Authorization"))
            assertEquals("test-model", request.body.getString("model"))
            assertEquals("instructions", request.body.getString("system"))
            assertFalse(request.body.getBoolean("stream"))
            assertTrue(request.body.getInt("max_tokens") > 0)
            val messages = request.body.getJSONArray("messages")
            assertEquals(1, messages.length())
            assertEquals("user", messages.getJSONObject(0).getString("role"))
            assertEquals("typed task", messages.getJSONObject(0).getString("content"))
        }
    }

    @Test fun unauthenticatedGatewaysDoNotReceiveAnEmptyCredentialOrImpliedVersion() {
        Server { request ->
            if (request.path.endsWith("/messages")) Reply(body = """{"content":[{"type":"text","text":"tap"}]}""")
            else Reply(body = CHAT_ANSWER)
        }.use { server ->
            assertEquals("tap", complete(server.endpoint(CustomApi.OPENAI, "/chat/completions")))
            assertEquals("tap", complete(server.endpoint(CustomApi.ANTHROPIC, "")))
            val chat = server.requests.remove()
            val messages = server.requests.remove()
            assertEquals("/chat/completions", chat.path)
            assertNull(chat.headers.getFirst("Authorization"))
            assertEquals("/messages", messages.path)
            assertNull(messages.headers.getFirst("x-api-key"))
        }
    }

    @Test fun validatesAndCanonicalizesSettingsBeforeMakingCalls() {
        fun endpoint(url: String, api: CustomApi = CustomApi.OPENAI, model: String = "test-model", key: String = "") =
            CustomEndpoint(api, url, model, key)

        assertEquals("https://api.openai.com/v1", endpoint(" HTTPS://API.OPENAI.COM/// ").baseUrl)
        assertEquals("https://api.anthropic.com/v1", endpoint("https://api.anthropic.com", CustomApi.ANTHROPIC).baseUrl)
        assertEquals("https://gateway.example/team/v2", endpoint("https://gateway.example/team/v2/").baseUrl)
        for (invalid in listOf(
            "gateway.example/v1",
            "https://private:do-not-display@gateway.example/v1",
            "https://@gateway.example/v1",
            "http://gateway.example/v1",
            "https://gateway.example/v1?key=do-not-display",
            "https://gateway.example/v1#",
            "https://gateway.example/v1/messages/",
            "https://gateway.example/v1/%6dessages",
            "https://gateway.example/v1/responses",
        )) {
            val failure = assertThrows(IllegalArgumentException::class.java) { endpoint(invalid) }
            assertFalse(failure.message.orEmpty().contains("do-not-display"))
            assertNull(failure.cause)
        }
        assertThrows(IllegalArgumentException::class.java) {
            endpoint("https://gateway.example/v1/chat/completions", CustomApi.ANTHROPIC)
        }
        assertThrows(IllegalArgumentException::class.java) { endpoint("https://gateway.example", model = "   ") }
        val failure = assertThrows(IllegalArgumentException::class.java) {
            endpoint("https://gateway.example", key = "do-not-display\r\ninvalid")
        }
        assertFalse(failure.message.orEmpty().contains("do-not-display"))
        assertThrows(IllegalArgumentException::class.java) {
            CustomEndpoint.forLoopbackTest(CustomApi.OPENAI, "http://localhost.gateway.example", "test-model")
        }
        assertEquals("http://[::1]/v2", CustomEndpoint.forLoopbackTest(CustomApi.OPENAI, "http://[::1]/v2", "test-model").baseUrl)
        if (!BuildConfig.DEBUG) {
            assertThrows(IllegalArgumentException::class.java) { endpoint("http://127.0.0.1/v1") }
        }
    }

    @Test fun httpErrorsAreActionableWithoutEchoingTheResponseOrKey() {
        val statuses = mapOf(401 to "authentication", 402 to "out of credits", 403 to "denied access", 404 to "wasn’t found",
            429 to "rate-limited", 408 to "timed out", 504 to "timed out", 503 to "unavailable")
        Server { request ->
            Reply(status = request.path.substringAfter('/').substringBefore('/').toInt(), body = "provider detail fake-test-key",
                headers = mapOf("Retry-After" to "0"))
        }.use { server ->
            for ((code, expected) in statuses) {
                val error = assertThrows(LiveError::class.java) {
                    complete(server.endpoint(CustomApi.OPENAI, "/$code", "fake-test-key"))
                }
                assertTrue(error.message.orEmpty().contains(expected))
                assertFalse(error.message.orEmpty().contains("provider detail"))
                assertFalse(error.message.orEmpty().contains("fake-test-key"))
                assertNull(error.cause)
                assertEquals("/$code/chat/completions", server.requests.remove().path)
                assertTrue("HTTP $code must not be retried", server.requests.isEmpty())
            }
        }
    }

    @Test fun refusesRedirectsEvenToAnotherLoopbackOrigin() {
        Server { Reply(body = CHAT_ANSWER) }.use { destination ->
            Server { Reply(302, headers = mapOf("Location" to "${destination.url}/redirect-target")) }.use { server ->
                val error = assertThrows(LiveError::class.java) {
                    complete(server.endpoint(CustomApi.OPENAI, "", "fake-test-key"))
                }
                assertTrue(error.message.orEmpty().contains("redirect"))
                assertEquals("/chat/completions", server.requests.remove().path)
                assertTrue(destination.requests.isEmpty())
            }
        }
    }

    @Test fun neverReturnsBlockedTruncatedMalformedOrOversizedOutput() {
        val responses = mapOf(
            "filtered" to """{"choices":[{"finish_reason":"content_filter","message":{"content":"should not run"}}]}""",
            "refused" to """{"choices":[{"message":{"refusal":"provider detail","content":"should not run"}}]}""",
            "anthropic" to """{"stop_reason":"refusal","content":[{"type":"text","text":"should not run"}]}""",
            "truncated" to """{"choices":[{"finish_reason":"length","message":{"content":"should not run"}}]}""",
            "wrong-type" to """{"choices":[{"message":{"content":{"text":"should not run"}}}]}""",
            "missing" to """{"choices":[]}""",
            "malformed" to "provider detail: this is not JSON",
            "trailing" to "$CHAT_ANSWER provider detail",
            "oversized" to CHAT_ANSWER.replace("tap", "a".repeat(128 * 1024)),
        )
        Server { request -> Reply(body = responses.getValue(request.path.substringAfter('/').substringBefore('/'))) }
            .use { server ->
                for (name in responses.keys) {
                    val api = if (name == "anthropic") CustomApi.ANTHROPIC else CustomApi.OPENAI
                    val error = assertThrows(LiveError::class.java) { complete(server.endpoint(api, "/$name")) }
                    val expected = when (name) {
                        "filtered", "refused", "anthropic" -> "blocked"
                        "truncated" -> "cut short"
                        else -> "invalid or empty"
                    }
                    assertTrue(error.message.orEmpty().contains(expected))
                    assertFalse(error.message.orEmpty().contains("provider detail"))
                    assertNull(error.cause)
                }
            }
    }

    @Test fun warmingSendsNothingPrivateAndTheRequestReusesItsConnection() {
        // One accepted connection has to serve both requests; a second one would never be answered.
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val heads = LinkedBlockingQueue<String>()
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        val input = socket.getInputStream()
                        while (true) {
                            val head = StringBuilder()
                            while (!head.endsWith("\r\n\r\n")) {
                                val next = input.read()
                                if (next < 0) return@runCatching
                                head.append(next.toChar())
                            }
                            val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                            input.readNBytes(length)
                            heads.add(head.toString())
                            val body = if (head.startsWith("HEAD")) "" else CHAT_ANSWER
                            socket.getOutputStream().write(
                                "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                        }
                    }
                }
            }
            val endpoint = CustomEndpoint.forLoopbackTest(
                CustomApi.OPENAI, "http://127.0.0.1:${server.localPort}/private/v1", "test-model", "fake-test-key")
            endpoint.warm()
            assertEquals("tap", complete(endpoint))
            val warm = heads.remove()
            assertTrue(warm.startsWith("HEAD / HTTP/1.1"))
            for (secret in listOf("fake-test-key", "test-model", "private", "Authorization")) assertFalse(warm.contains(secret))
            assertTrue(heads.remove().startsWith("POST /private/v1/chat/completions"))
        }
    }

    @Test fun aPictureTravelsBesideTheTextOnlyWhenOneIsGiven() {
        Server { Reply(body = CHAT_ANSWER) }.use { server ->
            val endpoint = server.endpoint(CustomApi.OPENAI, "/v1", "fake-test-key")
            runBlocking { endpoint.complete("instructions", "typed task", byteArrayOf(1, 2, 3)) }
            val parts = server.requests.remove().body.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
            assertEquals("typed task", parts.getJSONObject(0).getString("text"))
            assertEquals("data:image/jpeg;base64,AQID", parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
            complete(endpoint)
            assertEquals("typed task", server.requests.remove().body.getJSONArray("messages").getJSONObject(1).getString("content"))
        }
    }

    @Test fun aReasoningEffortOnlyGoesToAHostKnownToTakeIt() {
        fun takes(url: String) = CustomEndpoint.takesEffort(with(okhttp3.HttpUrl.Companion) { url.toHttpUrl() })
        assertTrue(takes("https://api.fireworks.ai/inference/v1/chat/completions"))
        assertFalse(takes("http://api.fireworks.ai/inference/v1/chat/completions"))
        assertFalse(takes("https://api.deepseek.com/chat/completions"))
        Server { Reply(body = CHAT_ANSWER) }.use { server ->
            val endpoint = server.endpoint(CustomApi.OPENAI, "/v1", "fake-test-key")
            runBlocking { endpoint.complete("instructions", "typed task", effort = "none", schema = """{"anyOf":[]}""") }
            val body = server.requests.remove().body
            assertFalse(body.has("reasoning_effort"))
            // Nor a reply shape: an endpoint that does not know the field could refuse the whole request.
            assertFalse(body.has("response_format"))
            assertFalse(endpoint.strict)
            assertTrue(CustomEndpoint(CustomApi.OPENAI, "https://api.fireworks.ai/inference/v1", "m", "k").strict)
        }
    }

    @Test fun reportsConnectionReuseAndTheProvidersOwnTime() {
        Server { Reply(body = CHAT_ANSWER, headers = mapOf("fireworks-server-processing-time" to "0.127")) }.use { server ->
            val endpoint = server.endpoint(CustomApi.OPENAI, "/v1", "fake-test-key")
            complete(endpoint)
            assertEquals("new connection, server 127 ms", endpoint.lastCall)
            complete(endpoint)
            assertEquals("reused, server 127 ms", endpoint.lastCall)
        }
    }

    @Test fun warmingAnUnreachableEndpointIsSilent() {
        val port = ServerSocket(0).use { it.localPort }
        CustomEndpoint.forLoopbackTest(CustomApi.OPENAI, "http://127.0.0.1:$port/v1", "test-model").warm()
    }

    private fun complete(endpoint: CustomEndpoint): String = runBlocking {
        withTimeout(3_000) { endpoint.complete("instructions", "typed task") }
    }

    private data class Seen(val method: String, val path: String, val headers: Headers, val body: JSONObject)
    private data class Reply(val status: Int = 200, val body: String = "", val headers: Map<String, String> = emptyMap())

    private class Server(reply: (Seen) -> Reply) : AutoCloseable {
        val requests = LinkedBlockingQueue<Seen>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url = "http://127.0.0.1:${server.address.port}"

        init {
            server.createContext("/") { exchange ->
                try {
                    val input = exchange.requestBody.bufferedReader().use { it.readText() }
                    val request = Seen(exchange.requestMethod, exchange.requestURI.rawPath, exchange.requestHeaders,
                        if (input.isEmpty()) JSONObject() else JSONObject(input))
                    requests.add(request)
                    val answer = reply(request)
                    answer.headers.forEach { (name, value) -> exchange.responseHeaders.set(name, value) }
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    val bytes = answer.body.toByteArray()
                    exchange.sendResponseHeaders(answer.status, if (bytes.isEmpty()) -1L else bytes.size.toLong())
                    if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
                } finally {
                    exchange.close()
                }
            }
            server.start()
        }

        fun endpoint(api: CustomApi, path: String, key: String = "") =
            CustomEndpoint.forLoopbackTest(api, url + path, "test-model", key)

        override fun close() = server.stop(0)
    }

    private companion object {
        const val CHAT_ANSWER = """{"choices":[{"finish_reason":"stop","message":{"content":" tap "}}]}"""
    }
}
