package com.dandroid.glasses

import com.dandroid.glasses.GlassesOutput.Channel
import com.dandroid.glasses.GlassesSetup.Step
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class GlassesWireTest {
    private companion object {
        const val BUSY = 201
    }

    private class Session(capacity: Int = 4) {
        val path = mutableListOf<Step>()
        val failures = mutableListOf<String>()
        val setup = GlassesSetup({ path.add(it) }, ::drop)
        val output = GlassesOutput(BUSY, capacity, setup::fail)

        private fun drop(reason: String) {
            output.clear(true)
            failures.add(reason)
        }

        fun open() {
            path.clear()
            failures.clear()
            output.reset()
            setup.begin()
            setup.connected(0)
            setup.negotiated(517, 0)
            setup.discovered(0, true, true, true)
            setup.subscribed(Step.CTRL, 0)
            setup.subscribed(Step.MIC, 0)
        }
    }

    @Test fun microphoneWatchdogIgnoresIdleLinksAndDetectsAudioOnlyStalls() {
        val mic = MicWatch()
        assertFalse(mic.stalled(10_000))
        mic.enable(10_000)
        mic.frame(13_999)
        mic.enable(17_000)
        assertFalse(mic.stalled(17_998))
        assertTrue(mic.stalled(17_999))
        mic.disable()
        mic.frame(18_000)
        assertFalse(mic.stalled(90_000))
        mic.enable(90_000)
        assertFalse(mic.stalled(90_000))
        mic.enable(93_999)
        assertTrue(mic.stalled(94_000))
    }

    @Test fun unconfirmedZerosCannotKeepTheMicrophoneAlive() {
        var now = 0L
        var samples = 0
        val watch = MicWatch()
        val mic = GlassesMic(onDecodedFrame = { watch.frame(now) }) { _, count -> samples += count }
        watch.enable(now)
        mic.receive(packet(3))
        for (second in 1..4) {
            now = second * 1_000L
            assertTrue(mic.receive(packet(0)))
            now += 40
            mic.releasePending()
        }
        assertEquals(FRAME_SAMPLES, samples)
        assertTrue(watch.stalled(now))
    }

    @Test fun heldSuccessorRefreshesWatchdogAtDeliveryNotArrival() {
        var now = 0L
        val audio = mutableListOf<Int>()
        val watch = MicWatch()
        val mic = GlassesMic(onDecodedFrame = { watch.frame(now) }) { pcm, _ -> audio.add(pcm[0].toInt()) }
        watch.enable(now)
        mic.receive(packet(100, 1))
        now = 3_980
        mic.receive(packet(102, 3))
        assertTrue(watch.stalled(4_000))
        now = 4_020
        mic.releasePending()
        assertEquals(listOf(1, 0, 3), audio)
        assertFalse(watch.stalled(8_019))
        assertTrue(watch.stalled(8_020))
    }

    @Test fun readyRequiresTwoMatchingNotificationsInOrder() {
        val session = Session()
        val link = session.setup
        link.begin()
        link.connected(0)
        link.negotiated(168, 0)
        link.discovered(0, true, true, true)
        link.subscribed(Step.MIC, 0)
        assertEquals(Step.CTRL, link.step)
        link.subscribed(Step.CTRL, 0)
        link.subscribed(Step.CTRL, 0)
        assertEquals(Step.MIC, link.step)
        link.subscribed(Step.MIC, 0)
        assertEquals(listOf(Step.MTU, Step.DISCOVER, Step.CTRL, Step.MIC, Step.READY), session.path)
        assertEquals(168, link.mtu)
        link.fail("unexpected disconnect")
        link.fail("late timeout")
        assertEquals(listOf("unexpected disconnect"), session.failures)
        session.open()
        link.cancel()
        link.fail("manual disconnect")
        link.subscribed(Step.MIC, 0)
        assertEquals(Step.CLOSED, link.step)
        assertTrue(session.failures.isEmpty())
    }

    @Test fun setupRejectionsNeverReportReadyOrFailTwice() {
        fun reject(reason: String, attempt: GlassesSetup.() -> Unit) {
            val session = Session()
            session.setup.begin()
            session.setup.attempt()
            assertEquals(Step.CLOSED, session.setup.step)
            session.setup.fail("late callback")
            assertTrue(session.failures.single().contains(reason))
            assertEquals(reason in listOf("167", "SPK", "CTRL, MIC"), session.setup.incompatible)
            assertFalse(Step.READY in session.path)
        }
        reject("133") { connected(133) }
        reject("MTU") { connected(0); negotiated(517, 5) }
        reject("167") { connected(0); negotiated(167, 0) }
        reject("discovery") { connected(0); negotiated(517, 0); discovered(8, true, true, true) }
        reject("SPK") { connected(0); negotiated(517, 0); discovered(0, true, true, false) }
        reject("CTRL, MIC") { connected(0); negotiated(517, 0); discovered(0, false, false, true) }
        for (channel in listOf(Step.CTRL, Step.MIC)) {
            reject(channel.name) {
                connected(0)
                negotiated(517, 0)
                discovered(0, true, true, true)
                if (channel == Step.MIC) subscribed(Step.CTRL, 0)
                subscribed(channel, 3)
            }
        }
        reject("timeout") { connected(0); fail("MTU timeout"); negotiated(517, 0) }
    }

    private fun packet(seq: Int, marker: Int = 1) = ByteArray(FRAME_BYTES).apply {
        this[0] = seq.toByte()
        this[1] = (seq shr 8).toByte()
        this[2] = marker.toByte() // index zero and all-zero nibbles preserve the predictor
    }

    @Test fun malformedFramesCannotChangeCodecStateOrHideARealGap() {
        val audio = mutableListOf<Int>()
        val mic = GlassesMic { samples, _ -> audio.add(samples[0].toInt()) }
        mic.receive(packet(50, 1))
        val bad = packet(51, 2)
        for (n in listOf(0, 4, 5, 6, 164, 166, 512)) assertFalse(mic.receive(bad.copyOf(n)))
        for (index in listOf(89, 255)) {
            bad[4] = index.toByte()
            assertFalse(mic.receive(bad))
        }
        assertEquals(9, mic.malformed)
        mic.receive(packet(52, 3))
        assertTrue(mic.waiting)
        mic.releasePending()
        assertFalse(mic.receive(packet(51, 2)))
        assertEquals(listOf(1, 0, 3), audio)
        assertEquals(2, mic.packets)
        assertEquals(1, mic.lost)
    }

    @Test fun adjacentReorderingAfterARealLossDoesNotCountAsAnotherLoss() {
        val audio = mutableListOf<Int>()
        val mic = GlassesMic { samples, _ -> audio.add(samples[0].toInt()) }
        for (seq in listOf(10, 12, 14, 13)) mic.receive(packet(seq, seq))
        assertEquals(listOf(10, 0, 12, 13, 14), audio)
        assertEquals(1, mic.lost)
        assertFalse(mic.waiting)
    }

    @Test fun discontinuityThresholdIsRelativeToTheHeldSuccessor() {
        for (gap in 249..251) {
            val audio = mutableListOf<Int>()
            val mic = GlassesMic { pcm, _ -> audio.add(pcm[0].toInt()) }
            mic.receive(packet(1000, 1))
            mic.receive(packet(1002, 2))
            mic.receive(packet(1003 + gap, 3))
            if (gap <= 250) {
                assertEquals(listOf(1, 0, 2, 3), audio)
                assertEquals(1 + gap, mic.lost)
            } else {
                assertEquals(listOf(1, 3), audio)
                assertEquals(0, mic.lost)
            }
            assertFalse(mic.waiting)
        }
    }

    @Test fun reorderedRebootStartsWithZeroEvenWhenOneArrivesFirst() {
        val audio = mutableListOf<Int>()
        val mic = GlassesMic { pcm, _ -> audio.add(pcm[0].toInt()) }
        for (seq in listOf(100, 1, 0, 2, 3)) mic.receive(packet(seq, seq + 1))
        assertEquals(listOf(101, 1, 2, 3, 4), audio)
        assertEquals(0, mic.lost)
        assertFalse(mic.waiting)
    }

    @Test fun continuationAfterWrapRejectsLateOpeningPairsIncludingReorderedTwo() {
        for (pair in listOf(listOf(0, 1), listOf(1, 0), listOf(0, 2))) {
            val audio = mutableListOf<Int>()
            val mic = GlassesMic { pcm, _ -> audio.add(pcm[0].toInt()) }
            for (seq in listOf(65535, 0, 1, 2, 3) + pair) mic.receive(packet(seq, seq + 2))
            assertEquals(listOf(1, 2, 3, 4, 5), audio)
            mic.receive(packet(4, 6))
            mic.releasePending()
            assertEquals((1..6).toList(), audio)
            assertEquals(6, mic.packets)
            assertEquals(0, mic.lost)
            assertFalse(mic.waiting)
        }
    }

    @Test fun lateZeroDoesNotReplayAudioOrDisturbAdjacentReordering() {
        val audio = mutableListOf<Int>()
        val mic = GlassesMic { samples, _ -> audio.add(samples[0].toInt()) }
        for (seq in listOf(0, 1, 2, 3, 0, 4, 6, 0, 5, 0, 8, 7)) mic.receive(packet(seq, seq + 1))
        assertEquals((1..9).toList(), audio)
        assertEquals(9, mic.packets)
        assertEquals(0, mic.lost)
        assertFalse(mic.waiting)
    }

    @Test fun unconfirmedZeroExpiresWithoutHidingARealGap() {
        val audio = mutableListOf<Int>()
        val mic = GlassesMic { samples, _ -> audio.add(samples[0].toInt()) }
        mic.receive(packet(3, 3))
        mic.receive(packet(5, 5))
        mic.receive(packet(0, 9))
        assertFalse(mic.receive(packet(0, 9)))
        mic.releasePending()
        mic.receive(packet(1, 10))
        mic.releasePending() // The expired zero cannot combine with a later one.
        assertEquals(listOf(3, 0, 5), audio)
        assertEquals(1, mic.lost)
        assertFalse(mic.waiting)
    }

    @Test fun reorderedFirstPairConfirmsEarlyRebootAndDiscardsOldSuccessor() {
        val audio = mutableListOf<Int>()
        val mic = GlassesMic { samples, _ -> audio.add(samples[0].toInt()) }
        mic.receive(packet(3, 3))
        mic.receive(packet(5, 5))
        mic.receive(packet(0, 10))
        mic.receive(packet(2, 12))
        assertEquals(listOf(3), audio)
        assertFalse(mic.receive(packet(2, 12)))
        mic.receive(packet(1, 11))
        assertEquals(listOf(3, 10, 11, 12), audio)
        assertEquals(0, mic.lost)
        assertFalse(mic.waiting)
    }

    @Test fun discontinuitiesDoNotFabricateMinutesOfLossOrSilence() {
        var samples = 0
        val mic = GlassesMic { _, count -> samples += count }
        mic.receive(packet(29200))
        mic.receive(packet(0))
        mic.receive(packet(25000))
        mic.receive(packet(25021))
        assertEquals(20, mic.lost)
        assertEquals(4 * FRAME_SAMPLES, samples)
        mic.receive(packet(25023))
        mic.restart()
        mic.releasePending()
        mic.receive(packet(60000))
        assertEquals(5, mic.packets)
        assertEquals(20, mic.lost)
    }

    @Test fun burstsArePacedAndFlushPreemptsQueuedFramesWithoutReorderingControl() {
        val session = Session(30)
        session.open()
        val output = session.output
        output.enqueue(ShortArray(30 * FRAME_SAMPLES) { 1500 }, 30 * FRAME_SAMPLES, 1000)
        repeat(20) { seq ->
            output.pump(1000) { channel, packet ->
                assertEquals(Channel.SPK, channel)
                assertEquals(seq, packet[0].toInt())
                0
            }
            assertEquals(Channel.SPK, output.inFlight)
            output.written(Channel.SPK, 0)
        }
        assertEquals(20L, output.pump(1000) { _, _ -> error("exceeded 400 ms lead") } ?: -1L)
        assertEquals(200, output.queuedMs)
        output.pump(1020) { _, _ -> 0 }
        val commands = listOf("gate off", "mic on", "volume 65", "tone", "flush", "mic off", "gate on")
        commands.forEach(output::command)
        assertEquals(0, output.queuedMs)
        output.pump(1020) { _, _ -> error("overlapped an in-flight write") }
        output.written(Channel.CTRL, 0)
        assertEquals(Channel.SPK, output.inFlight)
        output.written(Channel.SPK, 0)
        output.enqueue(ShortArray(320), 320, 1020)
        for (text in commands) {
            output.pump(1020) { channel, bytes ->
                assertEquals(Channel.CTRL, channel)
                assertEquals(text, bytes.toString(Charsets.UTF_8))
                0
            }
            assertEquals(Channel.CTRL, output.inFlight)
            output.written(Channel.CTRL, 0)
        }
        output.pump(1020) { _, frame ->
            assertArrayEquals(byteArrayOf(21, 0, 0, 0, 0), frame.copyOf(5))
            0
        }
        assertEquals(Channel.SPK, output.inFlight)
        assertEquals(0, output.dropped)
    }

    @Test fun busyPartialTailRemainsStableAsThePcmRingWraps() {
        val session = Session(2)
        session.open()
        val output = session.output
        val tail = shortArrayOf(100, 200, 300)
        val next = ShortArray(640) { (it * 33).toShort() }
        output.enqueue(tail, 3, 0)
        assertEquals(80L, output.pump(0) { _, _ -> error("premature tail") } ?: -1L)
        var held = byteArrayOf()
        output.pump(80) { _, bytes -> held = bytes.copyOf(); BUSY }
        assertEquals(7, held.size)
        output.enqueue(next, 637, 81)
        output.pump(90) { _, bytes -> assertArrayEquals(held, bytes); 0 }
        output.written(Channel.SPK, 0)
        output.enqueue(next.copyOfRange(637, 640), 3, 91)
        val encoder = Adpcm()
        encoder.encode(ByteArray(7), 0, tail, 0, 3)
        repeat(2) { n ->
            val expected = ByteArray(FRAME_BYTES)
            encoder.encode(expected, n + 1, next, n * 320, 320)
            output.pump(91) { _, frame -> assertArrayEquals(expected, frame); 0 }
            assertEquals(Channel.SPK, output.inFlight)
            output.written(Channel.SPK, 0)
        }
        assertEquals(0, output.queuedMs)
        assertEquals(0, output.dropped)
    }

    @Test fun controlPreemptsBusySpeakerWithItsOwnRetryWindow() {
        val session = Session()
        session.open()
        val output = session.output
        output.enqueue(ShortArray(FRAME_SAMPLES) { (it * 17).toShort() }, FRAME_SAMPLES, 0)
        lateinit var held: ByteArray
        output.pump(0) { channel, bytes ->
            assertEquals(Channel.SPK, channel)
            held = bytes.copyOf()
            BUSY
        }
        assertEquals(10L, output.pump(190) { _, bytes -> assertArrayEquals(held, bytes); BUSY } ?: -1L)

        output.command("mic on")
        fun control(now: Long, result: Int) = output.pump(now) { channel, bytes ->
            assertEquals(Channel.CTRL, channel)
            assertEquals("mic on", bytes.toString(Charsets.UTF_8))
            result
        }
        assertEquals(10L, control(191, BUSY) ?: -1L)
        assertEquals(10L, control(381, BUSY) ?: -1L)
        assertNull(control(391, 0))
        assertEquals(Channel.CTRL, output.inFlight)
        output.written(Channel.SPK, 0)
        output.pump(392) { _, _ -> error("overlapped an in-flight control") }
        output.written(Channel.CTRL, 0)
        output.pump(393) { channel, bytes ->
            assertEquals(Channel.SPK, channel)
            assertArrayEquals(held, bytes)
            0
        }
        assertEquals(Channel.SPK, output.inFlight)
        assertEquals(0, output.queuedMs)
        assertEquals(0, output.dropped)
    }

    @Test fun wedgedWritesAndControlFloodsAreBounded() {
        val session = Session()
        session.open()
        val output = session.output
        output.enqueue(ShortArray(640), 640, 0)
        repeat(20) { n -> assertEquals(10L, output.pump(n * 10L) { _, _ -> BUSY } ?: -1L) }
        output.pump(200) { _, _ -> BUSY }
        assertEquals(2, output.dropped)
        assertEquals(0, output.queuedMs)
        assertEquals(Step.CLOSED, session.setup.step)
        session.open()
        output.command("mic on")
        output.pump(0) { _, _ -> BUSY }
        output.command("flush") // queued behind the same busy CTRL, not a new retry window
        output.pump(200) { _, _ -> BUSY }
        assertEquals(Step.CLOSED, session.setup.step)
        session.open()
        output.command("mic on")
        output.pump(0) { _, _ -> 0 }
        output.written(Channel.CTRL, 13)
        assertTrue(session.failures.single().contains("13"))
        session.open()
        repeat(33) { output.command("volume 60") }
        assertEquals(Step.CLOSED, session.setup.step)
        assertTrue(session.failures.single().contains("queue full"))
    }

    @Test fun tenThousandReconnectsWithSequenceFaultsAndBackpressure() {
        val rng = Random(0xDAD1)
        val expected = intArrayOf(1, 2, 3, 0, 4, 5, 6, 8)
        val markers = IntArray(expected.size)
        var position = 0
        var samples = 0
        val mic = GlassesMic { pcm, count ->
            markers[position++] = pcm[0].toInt()
            samples += count
        }
        val session = Session(3)
        val output = session.output
        val burst = ShortArray(4 * FRAME_SAMPLES) { (it * 7).toShort() }
        repeat(10_000) { trial ->
            session.open()
            assertEquals(Step.READY, session.setup.step)
            mic.reset()
            position = 0
            samples = 0
            val start = if (trial % 2 == 0) 65534 else rng.nextInt(1000, 60000)
            val gap = rng.nextInt(1, 6)
            mic.receive(packet(start, 1))
            mic.receive(packet(start + 2, 3))
            assertFalse(mic.receive(packet(start + 2, 3)))
            mic.receive(packet(start + 1, 2))
            assertFalse(mic.receive(packet(start + 1, 2)))
            mic.receive(packet(start + 3 + gap, 4))
            mic.releasePending()
            mic.receive(packet(start + 4 + gap, 5))
            mic.receive(packet(start + 6 + gap, 7)) // held successor must not survive a reboot
            mic.receive(packet(0, 6))
            mic.receive(packet(1, 8))
            mic.releasePending() // No old-timeline continuation before the reorder deadline.
            assertArrayEquals(expected, markers)
            assertEquals(expected.size, position)
            assertEquals(7, mic.packets)
            assertEquals(gap, mic.lost)
            assertEquals((7 + gap) * FRAME_SAMPLES, samples)
            assertFalse(mic.waiting)

            output.enqueue(burst, burst.size, 0)
            assertEquals(1, output.dropped)
            assertEquals(60, output.queuedMs)
            output.pump(0) { _, _ -> BUSY }
            assertEquals(60, output.queuedMs)
            val fault = trial % 4
            if (fault == 3) output.command("flush")
            output.pump(10) { channel, bytes ->
                if (fault == 3) {
                    assertEquals(Channel.CTRL, channel)
                    assertEquals("flush", bytes.toString(Charsets.UTF_8))
                } else {
                    assertEquals(Channel.SPK, channel)
                    assertArrayEquals(ByteArray(5), bytes.copyOf(5))
                }
                if (fault == 2) 17 else 0
            }
            if (fault != 2) output.written(if (fault == 3) Channel.CTRL else Channel.SPK, if (fault == 1) 8 else 0)
            if (fault == 1 || fault == 2) {
                assertEquals(4, output.dropped)
                assertEquals(Step.CLOSED, session.setup.step)
                session.setup.fail("duplicate disconnect")
                assertEquals(1, session.failures.size)
            } else {
                assertEquals(if (fault == 3) 0 else 40, output.queuedMs)
                assertEquals(1, output.dropped)
                session.setup.cancel()
                output.clear(false)
                assertTrue(session.failures.isEmpty())
            }
            assertNull(output.inFlight)
            assertEquals(0, output.queuedMs)
        }
    }
}
