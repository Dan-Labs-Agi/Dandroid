package com.dandroid.glasses

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val FRAME_SAMPLES = 320
internal const val FRAME_BYTES = 165

/** IMA ADPCM using the Dani wire format: little-endian state, high nibble first. */
internal class GlassesAudio {
    private var sequence = 0
    private var predictor = 0
    private var index = 0

    fun encode(samples: ShortArray): ByteArray {
        require(samples.size == FRAME_SAMPLES)
        val packet = ByteBuffer.allocate(FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        packet.putShort(sequence++.toShort()).putShort(predictor.toShort()).put(index.toByte())
        for (i in samples.indices step 2) {
            val high = encodeSample(samples[i].toInt())
            val low = encodeSample(samples[i + 1].toInt())
            packet.put(((high shl 4) or low).toByte())
        }
        return packet.array()
    }

    private fun encodeSample(sample: Int): Int {
        var difference = kotlin.math.abs(sample - predictor)
        var code = if (sample < predictor) 8 else 0
        var step = STEPS[index]
        for (bit in 2 downTo 0) {
            if (difference >= step) {
                code = code or (1 shl bit)
                difference -= step
            }
            step = step shr 1
        }
        advance(code)
        return code
    }

    private fun advance(code: Int): Short {
        val step = STEPS[index]
        var delta = step shr 3
        if (code and 4 != 0) delta += step
        if (code and 2 != 0) delta += step shr 1
        if (code and 1 != 0) delta += step shr 2
        predictor = (predictor + if (code and 8 == 0) delta else -delta).coerceIn(-32768, 32767)
        index = (index + INDEX[code and 7]).coerceIn(0, STEPS.lastIndex)
        return predictor.toShort()
    }

    companion object {
        private val INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        private val STEPS = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
            50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230,
            253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963,
            1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
            3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493,
            10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086,
            29794, 32767,
        )

        fun decode(packet: ByteArray): Pair<Int, ShortArray>? {
            if (packet.size != FRAME_BYTES) return null
            val buffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
            val seq = buffer.short.toInt() and 0xffff
            val decoder = GlassesAudio().apply {
                predictor = buffer.short.toInt()
                index = buffer.get().toInt() and 0xff
            }
            if (decoder.index > STEPS.lastIndex) return null
            val samples = ShortArray(FRAME_SAMPLES)
            for (i in samples.indices step 2) {
                val packed = buffer.get().toInt() and 0xff
                samples[i] = decoder.advance(packed shr 4)
                samples[i + 1] = decoder.advance(packed and 15)
            }
            return seq to samples
        }
    }
}

/** Keep incomplete sample groups across WebSocket messages. */
internal class GlassesResampler {
    private val group = ShortArray(3)
    private var used = 0

    fun from24k(samples: ShortArray): ShortArray {
        val output = ShortArray((used + samples.size) / 3 * 2)
        var written = 0
        for (sample in samples) {
            group[used++] = sample
            if (used == 3) {
                output[written++] = ((2 * group[0] + group[1]) / 3).toShort()
                output[written++] = ((group[1] + 2 * group[2]) / 3).toShort()
                used = 0
            }
        }
        return output
    }
}
