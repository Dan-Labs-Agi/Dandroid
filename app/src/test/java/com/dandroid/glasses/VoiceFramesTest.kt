package com.dandroid.glasses

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VoiceFramesTest {
    private fun ByteArray.shorts(): ShortArray {
        val src = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(src.remaining()).also { src.get(it) }
    }

    @Test fun liveVoiceSurvivesBurstSizesBufferReuseAndWrap() {
        val frames = VoiceFrames()
        frames.ready()
        val source = ShortArray(1_600)
        var sent = 0
        var received = 0
        repeat(400) { i ->
            val size = listOf(1600, 319, 1, 640, 320)[i % 5]
            for (j in 0 until size) source[j] = sent++.toShort()
            assertTrue(frames.append(source, size))
            source.fill(0)
            while (frames.hasFrame) {
                val out = frames.take(16_000).shorts()
                assertArrayEquals(ShortArray(320) { received++.toShort() }, out)
            }
        }
        assertEquals(sent, received)
    }

    @Test fun slowSetupKeepsTheActualOnsetAndDoesNotGateLaterQuietFrames() {
        val frames = VoiceFrames()
        // Only the first 320 samples are valid; the reused tail must not trigger capture.
        val quiet = ShortArray(1600) { if (it < 320) 17 else 1200 }
        repeat(575) { assertTrue(frames.append(quiet, 320)) } // 11.5 seconds
        val retained = frames.size
        assertTrue(retained in 320..3200)
        val burst = ShortArray(1600) { if (it in 511..790) -1500 else 17 }
        assertTrue(frames.append(burst, burst.size))
        repeat(10) { assertTrue(frames.append(quiet, 320)) }
        frames.ready()
        val silence = ShortArray(320) { 17 }
        repeat(retained / 320) { assertArrayEquals(silence, frames.take(16_000).shorts()) }
        for (i in 1..4) {
            assertArrayEquals(burst.copyOfRange(i * 320, (i + 1) * 320), frames.take(16_000).shorts())
        }
        repeat(10) { assertArrayEquals(silence, frames.take(16_000).shorts()) }
        assertEquals(0, frames.size)
    }

    @Test fun coldStartKeepsBothWordsAndTheEdgesOfALongPause() {
        val frames = VoiceFrames()
        val word = ShortArray(320) { -900 }
        repeat(10) { assertTrue(frames.append(word, 320)) }
        val room = ShortArray(320) { if (it % 4 == 0) -240 else 120 }
        val tail = ShortArray(320) { 34 }
        val lead = ShortArray(320) { -48 }
        assertTrue(frames.append(tail, 320))
        repeat(448) { assertTrue(frames.append(room, 320)) }
        assertTrue(frames.append(lead, 320))
        // The second onset straddles ready(), in a partially filled frame.
        val next = ShortArray(320) { 1200 }
        assertTrue(frames.append(next, 127))
        frames.ready()
        assertTrue(frames.append(next, 193))
        repeat(10) { assertArrayEquals(word, frames.take(16_000).shorts()) }
        val pause = frames.size / 320 - 1
        assertTrue(pause in 30..50) // 600–1000 ms, not nine seconds
        assertArrayEquals(tail, frames.take(16_000).shorts())
        repeat(pause - 2) { assertArrayEquals(room, frames.take(16_000).shorts()) }
        assertArrayEquals(lead, frames.take(16_000).shorts())
        assertArrayEquals(next, frames.take(16_000).shorts())
        assertEquals(0, frames.size)
    }

    @Test fun startupRoomNoiseIsShortenedButSoftSpeechAndLiveQuietStayIntact() {
        val frames = VoiceFrames()
        val room = ShortArray(320) { 140 }
        val word = ShortArray(320) { 550 }
        val soft = ShortArray(320) { (it - 160).toShort() }
        repeat(450) { assertTrue(frames.append(room, 320)) }
        assertTrue(frames.append(word, 320))
        repeat(50) { assertTrue(frames.append(soft, 320)) }
        assertTrue(frames.append(word, 320))
        frames.ready()
        val before = frames.size / 320 - 52
        assertTrue(before in 10..50)
        repeat(before) { assertArrayEquals(room, frames.take(16_000).shorts()) }
        assertArrayEquals(word, frames.take(16_000).shorts())
        repeat(50) { assertArrayEquals(soft, frames.take(16_000).shorts()) }
        assertArrayEquals(word, frames.take(16_000).shorts())
        repeat(100) { assertTrue(frames.append(room, 320)) }
        repeat(100) { assertArrayEquals(room, frames.take(16_000).shorts()) }
        assertEquals(0, frames.size)
    }

    @Test fun continuousSpeechFitsTheOpeningDeadlineAndDrainsWithoutOverwriting() {
        val frames = VoiceFrames()
        val input = ShortArray(320)
        repeat(600) {
            input.fill((it + 200).toShort())
            assertTrue(frames.append(input, 320))
        }
        frames.ready()
        assertFalse(frames.append(ShortArray(16_000), 16_000))
        assertTrue(frames.append(ShortArray(320) { -800 }, 320))
        repeat(600) {
            input.fill((it + 200).toShort())
            assertArrayEquals(input, frames.take(16_000).shorts())
        }
        assertArrayEquals(ShortArray(320) { -800 }, frames.take(16_000).shorts())
        frames.clear()
        input.fill(0)
        repeat(300) { assertTrue(frames.append(input, 320)) }
        assertTrue(frames.size <= 3200)
    }

    @Test fun realtimeInterpolationCrossesPacketsButNotSessions() {
        val frames = VoiceFrames()
        assertTrue(frames.append(ShortArray(320) { (it * 3).toShort() }, 320))
        val first = frames.take(24_000).shorts()
        assertEquals(480, first.size)
        assertEquals(956, first.last().toInt())
        assertTrue(frames.append(ShortArray(320) { (960 + 3 * it).toShort() }, 320))
        assertArrayEquals(ShortArray(480) { (958 + 2 * it).toShort() }, frames.take(24_000).shorts())
        frames.clear()
        assertTrue(frames.append(ShortArray(320), 320))
        assertArrayEquals(ShortArray(480), frames.take(24_000).shorts())
    }

    @Test fun slowNetworkCannotOverwriteUnsentAudioOrReplayAcrossWake() {
        val frames = VoiceFrames()
        frames.ready()
        val input = ShortArray(320) { 17 }
        repeat(200) { assertTrue(frames.append(input, input.size)) }
        assertFalse(frames.append(shortArrayOf(18), 1))
        repeat(200) { assertArrayEquals(input, frames.take(16_000).shorts()) }
        assertFalse(frames.hasFrame)
        frames.append(input, 319)
        frames.clear()
        frames.append(input, 1)
        assertFalse(frames.hasFrame)
    }

    @Test fun socketClosingStopsScheduledWritesButDrainsEarlierEventsInOrder() {
        val queue = ArrayDeque<Runnable>()
        val inbox = VoiceInbox { queue.addLast(it) }
        val events = mutableListOf<String>()
        queue.addLast(Runnable { inbox.outgoing { events.add("mic") } })
        inbox.post {
            events.add("ready")
            inbox.outgoing { events.add("mic") }
        }
        inbox.post { events.add("error") }
        inbox.finish { events.add("end"); inbox.close() }
        inbox.post { events.add("late") }
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf("ready", "error", "end"), events)
    }

    @Test fun queuedServerErrorWinsOverTheCloseNotification() {
        val queue = ArrayDeque<Runnable>()
        val inbox = VoiceInbox { queue.addLast(it) }
        val errors = mutableListOf<String>()
        inbox.post { errors.add("transport"); inbox.close() }
        inbox.finish { errors.add("closed") }
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf("transport"), errors)
    }

    @Test fun closeRejectsQueuedAndLateServerFrames() {
        val queue = ArrayDeque<Runnable>()
        val inbox = VoiceInbox { queue.addLast(it) }
        var delivered = 0
        inbox.post { delivered++ }
        queue.removeFirst().run()
        inbox.post { delivered++ }
        inbox.close()
        queue.removeFirst().run()
        inbox.post { delivered++ }
        assertTrue(queue.isEmpty())
        assertEquals(1, delivered)
    }
}
