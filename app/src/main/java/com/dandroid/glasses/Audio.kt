package com.dandroid.glasses

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal const val FRAME_SAMPLES = 320 // 20 ms, mono 16 kHz
internal const val HEADER_BYTES = 5
internal const val FRAME_BYTES = HEADER_BYTES + FRAME_SAMPLES / 2

/** Dani IMA ADPCM: little-endian state before the packet, first sample in the high nibble. */
internal class Adpcm {
    private var predictor = 0
    private var index = 0

    fun reset() {
        predictor = 0
        index = 0
    }

    private fun applyCode(code: Int): Short {
        val step = STEP[index]
        var delta = step shr 3
        if (code and 4 != 0) delta += step
        if (code and 2 != 0) delta += step shr 1
        if (code and 1 != 0) delta += step shr 2
        predictor = (if (code and 8 != 0) predictor - delta else predictor + delta).coerceIn(-32768, 32767)
        index = (index + INDEX[code and 7]).coerceIn(0, 88)
        return predictor.toShort()
    }

    private fun encodeSample(sample: Int): Int {
        var diff = sample - predictor
        var code = 0
        if (diff < 0) { code = 8; diff = -diff }
        var step = STEP[index]
        if (diff >= step) { code = code or 4; diff -= step }
        step = step shr 1
        if (diff >= step) { code = code or 2; diff -= step }
        if (diff >= (step shr 1)) code = code or 1
        applyCode(code)
        return code
    }

    fun encode(packet: ByteArray, sequence: Int, pcm: ShortArray, offset: Int, count: Int) {
        packet[0] = sequence.toByte()
        packet[1] = (sequence shr 8).toByte()
        packet[2] = predictor.toByte()
        packet[3] = (predictor shr 8).toByte()
        packet[4] = index.toByte()
        // A partial packet delayed by stack backpressure can leave the ring head unaligned.
        var i = offset
        var out = HEADER_BYTES
        for (n in 0 until count step 2) {
            val high = encodeSample(pcm[i++].toInt())
            if (i == pcm.size) i = 0
            val low = encodeSample(if (n + 1 < count) pcm[i++].toInt() else 0)
            if (i == pcm.size) i = 0
            packet[out++] = ((high shl 4) or low).toByte()
        }
    }

    /** Caller has validated the packet length and step index. */
    fun decode(packet: ByteArray, pcm: ShortArray) {
        predictor = (packet[2].toInt() and 255) or (packet[3].toInt() shl 8)
        index = packet[4].toInt()
        var sample = 0
        for (i in HEADER_BYTES until packet.size) {
            val byte = packet[i].toInt() and 255
            pcm[sample++] = applyCode(byte shr 4)
            pcm[sample++] = applyCode(byte and 15)
        }
    }

    private companion object {
        val INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        val STEP = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60,
            66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371,
            408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878,
            2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845,
            8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086,
            29794, 32767
        )
    }
}

/** Streaming 24 kHz to 16 kHz conversion using Dani's 7.2 kHz windowed-sinc filter. */
class Resampler24to16 {
    private val history = FloatArray(32)
    private var cursor = 0
    private var phase = 0

    fun reset() {
        cursor = 0
        phase = 0
        history.fill(0f)
    }

    fun process(input: ShortArray): ShortArray {
        if (input.isEmpty()) return input
        val output = ShortArray((input.size * 2 + 2 - phase) / 3)
        var pos = 0
        for (sample in input) {
            history[cursor] = sample.toFloat()
            // Upsample by two and retain every third sample. Only one parity of taps is nonzero.
            if (phase < 2) {
                var sum = 0f
                var k = phase
                var i = cursor
                while (k < TAPS.size) {
                    sum += TAPS[k] * history[i and 31]
                    i--
                    k += 2
                }
                output[pos++] = sum.toInt().coerceIn(-32768, 32767).toShort()
            }
            cursor = (cursor + 1) and 31
            phase = (phase + 1) % 3
        }
        return output
    }

    private companion object {
        val TAPS = FloatArray(63) { k ->
            val fc = 7200.0 / 48000.0
            val n = k - 31
            val sinc = if (n == 0) 2 * fc else sin(2 * PI * fc * n) / (PI * n)
            val window = 0.54 - 0.46 * cos(2 * PI * k / 62)
            (sinc * window * 2).toFloat()
        }
    }
}
