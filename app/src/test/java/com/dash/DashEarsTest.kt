package com.dash

import com.dash.control.Endpoint
import com.dash.control.Hearing
import com.dash.control.Said
import com.dash.control.Said.Began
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
    private fun open() = SarvamStream("key", { emptyList() },
        partial = { _, text -> results += "partial $text" },
        heard = { said, text, _ -> results += "heard $text"; said.first(text) },
        trouble = { _, _ -> results += "trouble" },
        connector = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                Socket(listener, request).also { sockets += it }
        })
    private val stream = open()

    private fun say() {
        stream.speechStart(Said(Began.NAME).also { it.sound += ByteArray(2) })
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

    private val begun = mutableListOf<Pair<Said, Began>>()
    private val over = mutableListOf<Said>()
    private var name = false
    private val gone = mutableListOf<Said>()
    private val hearing = Hearing({ name.also { name = false } }, {}, ::open, { begun += it to it.began }, { over += it }, { gone += it })

    /** [tenths] of a second of sound, or of an empty room. */
    private fun hear(tenths: Int, loud: Boolean = true) = repeat(tenths) {
        hearing.feed(ByteArray(3200) { at -> if (loud && at % 2 == 1) 12 else if (at % 2 == 0) 50 else 0 })
    }
    private fun callName() { name = true; hear(1) }
    private fun Socket.begin() = receive("""{"event":"session.begin"}""")
    private fun Socket.final(text: String) = receive("""{"event":"transcript.final","text":"$text"}""")

    @Test fun `two utterances keep their own words when the second is written down first`() {
        hear(30, loud = false)
        repeat(2) { callName(); hear(10); hear(9, loud = false) }
        val (one, two) = over
        assertEquals(2, sockets.size)
        sockets.forEach { it.begin() }
        sockets[1].final("two")
        assertEquals(null to "two", one.text to two.text)
        sockets[0].final("one")
        assertEquals("one" to "two", one.text to two.text)
    }

    @Test fun `quiet after the name is not taken for nothing said`() {
        hear(30, loud = false)
        callName(); hear(40, loud = false)
        assertFalse("only the name", over.last().silent)
        hearing.talking = true
        hear(10); callName(); hear(40, loud = false)
        assertEquals(Began.WITHIN, over.last().began)
        assertFalse("go home, hey Dani", over.last().silent)
        hearing.capture(); hear(41, loud = false)
        assertEquals(Began.CALLED, over.last().began)
        assertTrue("nobody answered", over.last().silent)
    }

    @Test fun `the name late in long talk gives the command its full time`() {
        hear(30, loud = false)
        hearing.talking = true
        hear(133) // begins at the third tenth: 13 s of talk
        callName()
        hear(60)
        assertTrue(over.isEmpty())
        hear(9, loud = false)
        assertEquals(1, over.size)
        assertEquals(listOf(Began.OVERHEARD, Began.WITHIN), begun.map { it.second })
    }

    @Test fun `the name in the very tenth in which the talk is cut is still followed`() {
        hear(30, loud = false)
        hearing.talking = true
        hear(3 + 149)
        assertTrue(over.isEmpty())
        callName()
        assertTrue(over.isEmpty())
        hear(5); hear(9, loud = false)
        assertEquals(Began.WITHIN, over.single().began)
    }

    @Test fun `after volume-down only the wake word is heard, and it begins a new utterance`() {
        hear(30, loud = false)
        hearing.talking = true
        hear(20)
        hearing.capture()
        hearing.abandon()
        hear(20)
        assertEquals(1, begun.size)
        assertTrue(over.isEmpty())
        // Whoever waits for its words is told that none will come.
        assertEquals(listOf(begun[0].first), gone)
        callName(); hear(10); hear(9, loud = false)
        assertEquals(Began.NAME, over.single().began)
        assertFalse(over.single() === begun[0].first)
    }

    @Test fun `without the conversation only the wake word begins an utterance`() {
        hear(30, loud = false)
        hear(50)
        assertTrue(begun.isEmpty())
        hearing.talking = true
        hear(1)
        assertEquals(Began.OVERHEARD, begun.single().second)
    }
}
