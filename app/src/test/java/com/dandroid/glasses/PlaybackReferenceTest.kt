package com.dandroid.glasses

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class PlaybackReferenceTest {
    private fun playback(reference: PlaybackReference, seed: Int, now: Long): ShortArray {
        val random = Random(seed)
        val pcm = ShortArray(FRAME_SAMPLES) { random.nextInt(-6000, 6000).toShort() }
        val packet = ByteArray(FRAME_BYTES)
        Adpcm().encode(packet, seed, pcm, 0, pcm.size)
        reference.remember(packet, now)
        Adpcm().decode(packet, pcm)
        return pcm
    }

    @Test fun blockedFlushKeepsCancellingAndLateAcknowledgementsOnlyRetireOlderPlayback() {
        val reference = PlaybackReference()
        val silence = ShortArray(FRAME_SAMPLES)
        val old = playback(reference, 1, 0)
        // The CTRL write waits behind an outstanding SPK, then waits for firmware confirmation.
        assertArrayEquals(silence, reference.clean(old, old.size, 100))
        reference.flushSent()
        assertArrayEquals(silence, reference.clean(old, old.size, 120))

        val next = playback(reference, 2, 140)
        reference.flushSent()
        val newest = playback(reference, 3, 160)
        reference.flushConfirmed()
        assertArrayEquals(old, reference.clean(old, old.size, 180))
        assertArrayEquals(silence, reference.clean(next, next.size, 180))
        reference.flushConfirmed()
        assertArrayEquals(next, reference.clean(next, next.size, 200))
        assertArrayEquals(silence, reference.clean(newest, newest.size, 200))
    }

    @Test fun establishedEchoGainPreservesMatchingSpeechOnEitherHalfButTracksRealGainChanges() {
        val reference = PlaybackReference()
        val echo = playback(reference, 4, 0)
        val silence = ShortArray(FRAME_SAMPLES)
        assertArrayEquals(silence, reference.clean(echo, echo.size, 20))
        for (half in 0..1) {
            val nearby = ShortArray(echo.size) { if (it / (echo.size / 2) == half) echo[it] else 0 }
            val mic = ShortArray(echo.size) { (echo[it] + nearby[it]).toShort() }
            assertArrayEquals(nearby, reference.clean(mic, mic.size, 40L + half * 20))
        }
        val inverted = ShortArray(echo.size) { (-echo[it]).toShort() }
        assertArrayEquals(silence, reference.clean(inverted, inverted.size, 80))
    }

    @Test fun matchingHalfRenewsEchoGainAcrossPlaybackHistoryWrapAfterMicStall() {
        val reference = PlaybackReference()
        val pending = ArrayDeque<ShortArray>()
        // SPK stays 320 ms ahead. MIC stalls for 680 ms, then speech overlaps the
        // last frame before the original gain reference rolls out and the next one.
        for (seq in 0..51) {
            val now = seq * 20L
            pending.addLast(playback(reference, seq, now))
            if (now < 320L) continue
            val echo = pending.removeFirst()
            when (now) {
                320L -> assertArrayEquals(ShortArray(echo.size), reference.clean(echo, echo.size, now))
                1000L, 1020L -> {
                    val nearby = ShortArray(echo.size) { if (it < echo.size / 2) echo[it] else 0 }
                    val mic = ShortArray(echo.size) { (echo[it] + nearby[it]).toShort() }
                    assertArrayEquals(nearby, reference.clean(mic, mic.size, now))
                }
            }
        }
    }

    @Test fun phaseLockedEchoIsReducedWithoutRemovingConcurrentVoice() {
        val reference = PlaybackReference()
        val tone = ShortArray(FRAME_SAMPLES) { (10000 * sin(PI * it / 4)).toInt().toShort() }
        val packet = ByteArray(FRAME_BYTES)
        Adpcm().encode(packet, 0, tone, 0, tone.size)
        reference.remember(packet, 0)
        val playback = ShortArray(FRAME_SAMPLES)
        Adpcm().decode(packet, playback)

        // Preserve the 2 kHz zero crossings despite ADPCM quantization noise.
        val nearby = ShortArray(FRAME_SAMPLES) { (2500 * sin(PI * it / 8)).toInt().toShort() }
        val mic = ShortArray(FRAME_SAMPLES) {
            val echo = if (it % 4 == 0) 0 else playback[it] / 2
            (nearby[it] + echo).toShort()
        }
        val result = reference.clean(mic, mic.size, 20)
        fun error(pcm: ShortArray) = pcm.indices.sumOf { i -> (pcm[i] - nearby[i]).toDouble().let { it * it } }
        assertTrue(error(result) < error(mic) * .05)
        assertArrayEquals(nearby, reference.clean(nearby, nearby.size, 20))
    }

    @Test fun delayedEchoIsReducedWhileConcurrentSpeechSurvives() {
        val reference = PlaybackReference()
        val random = Random(73)
        val encoder = Adpcm()
        val decoder = Adpcm()
        val recorded = ShortArray(FRAME_SAMPLES)
        repeat(70) { seq ->
            val packet = ByteArray(FRAME_BYTES)
            val source = ShortArray(FRAME_SAMPLES) { random.nextInt(-10000, 10000).toShort() }
            encoder.encode(packet, seq, source, 0, source.size)
            reference.remember(packet, seq * 20L)
            if (seq == 58) decoder.decode(packet, recorded)
        }
        val nearby = ShortArray(320) { random.nextInt(-1800, 1800).toShort() }
        val both = ShortArray(320) { (nearby[it] + recorded[it] / 2).toShort() }
        val result = reference.clean(both, both.size, 1400)
        fun error(pcm: ShortArray) = pcm.indices.sumOf { i -> (pcm[i] - nearby[i]).toDouble().let { it * it } }
        assertTrue(error(result) < error(both) * .02)
        assertArrayEquals(nearby, reference.clean(nearby, 320, 1400))
        assertArrayEquals(both, reference.clean(both, 320, 3000))
        reference.clear()
        assertArrayEquals(both, reference.clean(both, 320, 1410))
    }
}
