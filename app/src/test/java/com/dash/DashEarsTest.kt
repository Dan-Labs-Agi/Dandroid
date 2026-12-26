package com.dash

import com.dash.control.Endpoint
import com.dash.control.SarvamStream
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashEarsTest {
    private val room = 50.0
    private val speech = 3000.0

    /** An endpoint that has heard the room, then started an utterance. */
    private fun endpoint(noise: Double = room) = Endpoint().apply {
        repeat(30) { feed(noise) }
        begin()
    }

    /** Chunks fed until the utterance is over. */
    private fun Endpoint.length(level: (Int) -> Double): Int = (1..1000).first { feed(level(it)) }

    @Test fun `ends 900 ms after speech stops`() {
        assertEquals(10 + 9, endpoint().length { if (it <= 10) speech else room })
    }

    @Test fun `a pause within a command does not end it`() {
        assertEquals(20 + 9, endpoint().length { if (it <= 5 || it in 14..20) speech else room })
    }

    @Test fun `the tail of the wake word then a pause waits for the command`() {
        assertEquals(25 + 9, endpoint().length { if (it <= 2 || it in 20..25) speech else room })
    }

    @Test fun `nothing said ends after 4 s, also in steady noise`() {
        for (noise in listOf(room, 800.0)) {
            val endpoint = endpoint(noise)
            assertEquals(40, endpoint.length { noise })
            assertTrue(endpoint.silent)
        }
    }

    @Test fun `speech without the wake word starts after 300 ms of sound, a knock does not`() {
        val endpoint = endpoint()
        endpoint.feed(speech); endpoint.feed(speech)
        assertFalse(endpoint.speaking)
        endpoint.feed(speech)
        assertTrue(endpoint.speaking)
        endpoint.feed(room)
        assertFalse(endpoint.speaking)
    }

    @Test fun `speech that never pauses is cut at 15 s`() {
        assertEquals(150, endpoint().length { speech })
    }

    private class Socket(val listener: WebSocketListener, private val request: Request) : WebSocket {
        val sent = mutableListOf<String>()
        fun receive(message: String) = listener.onMessage(this, message)
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = sent.add(text)
        override fun send(bytes: ByteString) = false
        override fun close(code: Int, reason: String?) = true
        override fun cancel() {}
    }

    private val sockets = mutableListOf<Socket>()
    private val results = mutableListOf<String>()
    private val stream = SarvamStream("key", { emptyList() },
        partial = { results += "partial $it" },
        heard = { text, _ -> results += "heard $text" },
        trouble = { results += "trouble" },
        connector = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                Socket(listener, request).also { sockets += it }
        })

    private fun say() {
        stream.speechStart(listOf(ByteArray(2)))
        stream.speechEnd(silent = false)
    }

    @Test fun `a dead socket gets the whole utterance replayed once, then reports trouble`() {
        say()
        assertTrue(sockets[0].sent.isEmpty())
        sockets[0].receive("""{"event":"session.begin"}""")
        sockets[0].listener.onFailure(sockets[0], RuntimeException(), null)
        sockets[1].receive("""{"event":"session.begin"}""")
        assertEquals(sockets[0].sent, sockets[1].sent)
        assertEquals(3, sockets[1].sent.size)
        sockets[1].listener.onFailure(sockets[1], RuntimeException(), null)
        assertEquals(listOf("trouble"), results)
    }

    @Test fun `an unanswered utterance does not answer the next one`() {
        say()
        say()
        sockets[0].receive("""{"event":"transcript.final","text":"old"}""")
        sockets[1].receive("""{"event":"transcript.final","text":"new"}""")
        assertEquals(listOf("heard new"), results)
    }

    @Test fun `no callback after close`() {
        say()
        stream.close()
        sockets[0].receive("""{"event":"transcript.partial","text":"late"}""")
        sockets[0].receive("""{"event":"transcript.final","text":"late"}""")
        sockets[0].listener.onFailure(sockets[0], RuntimeException(), null)
        stream.tick()
        assertTrue(results.isEmpty())
        assertFalse(sockets.size > 1)
    }
}
