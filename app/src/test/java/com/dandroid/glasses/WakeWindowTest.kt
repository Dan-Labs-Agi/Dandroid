package com.dandroid.glasses

import org.junit.Assert.*
import org.junit.Test

class WakeWindowTest {
    private val window = WakeWindow()
    private val frame = ShortArray(320) { (it + 1).toShort() }
    private val room = ShortArray(2_560) { if (it % 2 == 0) 450 else -450 }
    private var batch = WakeWindow.Batch()

    private fun start(now: Long = 1_000, samples: ShortArray = room): Long {
        window.reset(true)
        window.accept(samples, samples.size, now)
        return checkNotNull(window.awaitAudio())
    }

    private fun take(session: Long): WakeWindow.Batch {
        batch = checkNotNull(window.take(session, batch))
        return batch
    }

    @Test(timeout = 2_000) fun onlyAnExactFinalPhraseCanWakeOnce() {
        for (phrase in listOf("hey dani", "hey danny")) {
            val session = start()
            take(session).clear()
            for (miss in listOf("", "hey", "dani", "hey dan", "hi danny", "hey daniel", "hey daddy",
                "hey donny", "hey denny", "hey [unk]", "[unk] hey dani", "hey danny [unk]",
                "they dani", "okay hey dani", "hey dani please", "hey dani hey dani")) {
                assertFalse(miss, window.match(session, miss, 1.0, 1_000))
            }
            assertFalse(window.match(session, phrase, Double.NaN, 1_000))
            assertFalse(window.match(session, phrase, 0.749, 1_000))
            assertTrue(window.match(session, phrase, 0.75, 1_000))
            assertFalse(window.match(session, phrase, 1.0, 1_000))
            window.accept(frame, frame.size, 1_020)
            assertNull(window.take(session, batch))
            assertTrue(window.confirm(session, 1_040))
            assertFalse(window.confirm(session, 1_060))
        }
    }

    @Test(timeout = 2_000) fun continuousSpeechSuppressesAnExactFinalEvenWithQuietAudioQueued() {
        // The whole batch is below 800 RMS, but the last 160 ms are still speech.
        val speech = ShortArray(8_000) {
            if (it < 5_440) 300 else if (it % 2 == 0) 1_100 else -1_100
        }
        val session = start(samples = speech)
        take(session).clear()
        window.accept(room, room.size, 1_160)
        assertFalse(window.match(session, "hey dani", 1.0, 1_160))

        take(session).clear()
        window.accept(speech, speech.size, 1_660)
        assertTrue(window.match(session, "hey dani", 1.0, 1_660))
    }

    @Test(timeout = 2_000) fun quietTailSpansEightReusedBleFramesAndEvictsEarlierSpeech() {
        val session = start(samples = ShortArray(2_560) { Short.MIN_VALUE })
        take(session).clear()
        val reused = ShortArray(640) { Short.MAX_VALUE }
        repeat(8) { index ->
            val now = 1_020L + index * 20
            room.copyInto(reused, endIndex = 320)
            window.accept(reused, 320, now)
            reused.fill(Short.MAX_VALUE)
            take(session).clear()
            assertEquals(index == 7, window.match(session, "hey danny", 1.0, now))
        }
    }

    @Test(timeout = 2_000) fun quietThresholdUsesExactEnergyAndRollsByOneSample() {
        val samples = ShortArray(2_561) { -800 }
        samples[1] = 801
        val session = start(samples = samples)
        take(session).clear()
        assertFalse(window.match(session, "hey dani", 1.0, 1_000))
        window.accept(samples, 1, 1_001)
        take(session).clear()
        assertTrue(window.match(session, "hey dani", 1.0, 1_001))
    }

    @Test(timeout = 2_000) fun aNewDecoderCannotBorrowQuietSamplesFromThePreviousGeneration() {
        take(start()).clear()
        val session = start(1_020, frame)
        take(session).clear()
        assertFalse(window.match(session, "hey dani", 1.0, 1_020))
        window.accept(room, room.size - frame.size, 1_160)
        take(session).clear()
        assertTrue(window.match(session, "hey dani", 1.0, 1_160))
    }

    @Test(timeout = 2_000) fun resetsFenceLateResultsAndPostedCallbacks() {
        assertFalse(window.match(0, "hey dani", 1.0, 40))
        assertFalse(window.confirm(0, 40))
        val first = start()
        take(first).clear()
        window.reset(false)
        window.reset(false)
        window.accept(frame, frame.size, 1_020)
        assertNull(window.take(first, batch))
        val second = start(1_040)
        assertEquals(room.size, take(second).count)
        batch.clear()
        assertFalse(window.match(first, "hey dani", 1.0, 1_040))
        assertTrue(window.match(second, "hey dani", 1.0, 1_040))
        val third = start(1_060)
        take(third).clear()
        assertTrue(window.match(third, "hey dani", 1.0, 1_060))
        assertFalse(window.confirm(second, 1_080))
        window.close()
        window.reset(true)
        window.accept(frame, frame.size, 1_100)
        assertFalse(window.match(third, "hey dani", 1.0, 1_120))
        assertFalse(window.confirm(third, 1_120))
        assertNull(window.awaitAudio())
    }

    @Test(timeout = 2_000) fun staleDecodeNeitherBorrowsFreshnessNorDropsNewerQueuedAudio() {
        val session = start()
        val decoding = take(session)
        window.accept(frame, frame.size, 1_400)
        decoding.clear()
        assertFalse(window.match(session, "hey dani", 1.0, 1_510))
        assertFalse(window.confirm(session, 1_510))

        assertEquals(frame.size, take(session).count)
        assertArrayEquals(frame, batch.samples.copyOf(batch.count))
        batch.clear()
        assertTrue(window.match(session, "hey dani", 1.0, 1_520))
        assertTrue(window.confirm(session, 1_540))
    }

    @Test(timeout = 2_000) fun expiredDispatchKeepsTheNextUtteranceAcrossMatchAndConfirmation() {
        val old = start()
        take(old).clear()
        val onset = ShortArray(320) { 2_000 }
        window.accept(onset, onset.size, 1_480)
        assertTrue(window.match(old, "hey dani", 1.0, 1_490))
        window.accept(frame, frame.size, 1_500)
        assertNull(window.take(old, batch))
        assertFalse(window.confirm(old, 1_501))

        window.accept(frame, frame.size, 1_520)
        val next = checkNotNull(window.awaitAudio())
        assertNotEquals(old, next)
        take(next)
        assertArrayEquals(onset + frame + frame, batch.samples.copyOf(batch.count))
        batch.clear()
        assertFalse(window.match(next, "hey dani", 1.0, 1_520))
        repeat(6) { window.accept(frame, frame.size, 1_540L + it * 20) }
        take(next).clear()
        assertTrue(window.match(next, "hey dani", 1.0, 1_640))
        assertTrue(window.confirm(next, 1_640))
    }

    @Test(timeout = 2_000) fun dispatchAgeUsesTheLastAudioInTheDecodedBatch() {
        val session = start()
        window.accept(frame, frame.size, 1_200)
        take(session).clear()
        assertTrue(window.match(session, "hey danny", 1.0, 1_700))
        assertTrue(window.confirm(session, 1_700))

        val delayed = start(1_720)
        take(delayed).clear()
        window.accept(frame, frame.size, 2_000)
        assertTrue(window.match(delayed, "hey danny", 1.0, 2_220))
        assertFalse(window.confirm(delayed, 2_221))

        window.accept(room, room.size, 2_240)
        val fresh = checkNotNull(window.awaitAudio())
        assertNotEquals(delayed, fresh)
        take(fresh).clear()
        assertTrue(window.match(fresh, "hey dani", 1.0, 2_240))
        assertFalse(window.confirm(delayed, 2_240))
        assertTrue(window.confirm(fresh, 2_240))
    }

    @Test(timeout = 2_000) fun consumesOnlyValidSamplesBeforeBleReusesItsBuffer() {
        val session = start(samples = frame)
        val burst = ShortArray(960) { 77 }
        window.accept(burst, 640, 1_040)
        burst.fill(-1)
        take(session)
        assertEquals(960, batch.count)
        assertArrayEquals(frame + ShortArray(640) { 77 }, batch.samples.copyOf(batch.count))
        batch.clear()
        assertTrue(batch.samples.all { it == 0.toShort() })
    }

    @Test(timeout = 2_000) fun gapsAndBackpressureCannotJoinDifferentUtterances() {
        val beforeGap = start()
        take(beforeGap).clear()
        window.accept(frame, frame.size, 1_600)
        assertFalse(window.match(beforeGap, "hey danny", 1.0, 1_600))
        val beforeOverrun = checkNotNull(window.awaitAudio())
        take(beforeOverrun).clear()
        repeat(26) { window.accept(frame, frame.size, 1_620L + it * 20) }
        assertFalse(window.match(beforeOverrun, "hey danny", 1.0, 2_120))
        val current = checkNotNull(window.awaitAudio())
        take(current)
        assertEquals(frame.size, batch.count)
        assertArrayEquals(frame, batch.samples.copyOf(batch.count))
    }
}
