package com.dandroid.glasses

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class AudioTest {
    @Test fun highNibbleFirstAndStatePrecedesEachFrame() {
        val pcm = shortArrayOf(0, 1000, -1000, 30000, -32768, 32767, 50, 0)
        val expected = byteArrayOf(0x91.toByte(), 0xef.toByte(), 0, 0, 0, 0x07, -9, -9, -104)
        val frame = ByteArray(expected.size)
        val encoder = Adpcm()
        encoder.encode(frame, 0xef91, pcm, 0, pcm.size)
        assertArrayEquals(expected, frame)
        val decoded = ShortArray(pcm.size)
        Adpcm().decode(expected, decoded)
        assertArrayEquals(shortArrayOf(0, 11, -19, 44, -92, 201, 75, 37), decoded)
        encoder.encode(frame, 0xef92, pcm, 0, pcm.size)
        assertArrayEquals(byteArrayOf(0x92.toByte(), 0xef.toByte(), 37, 0, 38), frame.copyOf(5))
    }

    @Test fun signedPredictorAndSaturationAreIndependentOfPreviousPackets() {
        val decoder = Adpcm()
        val pcm = ShortArray(2)
        decoder.decode(byteArrayOf(-1, -1, -1, 127, 88, 0x7f), pcm)
        assertArrayEquals(shortArrayOf(32767, -28669), pcm)
        decoder.decode(byteArrayOf(0, 0, 0, -128, 0, 0x7f), pcm)
        assertArrayEquals(shortArrayOf(-32757, -32768), pcm)
    }

    @Test fun streamingResamplerKeepsFilterAndPhaseAcrossSingleSampleChunks() {
        val pcm = ShortArray(480) { (12000 * sin(2 * PI * 1200 * it / 24000)).toInt().toShort() }
        val converter = Resampler24to16()
        val expected = converter.process(pcm)
        assertEquals(320, expected.size)
        converter.reset()
        val actual = ShortArray(expected.size)
        var offset = 0
        for (s in pcm) {
            val result = converter.process(shortArrayOf(s))
            result.copyInto(actual, offset)
            offset += result.size
        }
        assertEquals(expected.size, offset)
        assertArrayEquals(expected, actual)
        converter.reset()
        assertArrayEquals(ShortArray(320), converter.process(ShortArray(480)))
    }

    @Test fun antiAliasFilterRejectsOutOfBandVoiceComponents() {
        fun peak(hz: Int): Int {
            val pcm = ShortArray(600) { (12000 * sin(2 * PI * hz * it / 24000)).toInt().toShort() }
            return Resampler24to16().process(pcm).drop(40).maxOf { kotlin.math.abs(it.toInt()) }
        }
        assertTrue(peak(1200) > 11000)
        assertTrue(peak(10000) < 200)
    }
}
