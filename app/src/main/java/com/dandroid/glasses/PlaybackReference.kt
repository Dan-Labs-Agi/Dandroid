package com.dandroid.glasses

import kotlin.math.abs

/** The glasses' hardware gate silences the entire mic. In duplex mode instead remove
 * only a strongly correlated, delayed copy of audio actually submitted to SPK. */
internal class PlaybackReference {
    private val history = ShortArray(16_384)
    private val mask = history.size - 1
    private val decoder = Adpcm()
    private val frame = ShortArray(FRAME_SAMPLES)
    // Visit every phase of an eight-sample cycle without increasing the search budget.
    private val probes = IntArray(FRAME_SAMPLES / 8) { it * 8 + (it * 3 and 7) }
    private var samples = 0L
    private val end get() = samples.toInt() and mask
    private var length = 0
    private var lastSent = 0L
    private var establishedGain = 0.0
    private var gainStart = -1L

    // CTRL notifications are ordered but may trail several successful GATT writes.
    private data class Flush(val number: Long, val position: Long)
    private val flushes = ArrayDeque<Flush>()
    private var submitted = 0L
    private var confirmed = 0L

    fun clear() {
        length = 0
        samples = 0L
        gainStart = -1L
        flushes.clear()
        submitted = 0L
        confirmed = 0L
        history.fill(0)
        frame.fill(0)
    }

    fun flushSent() {
        submitted++
        // Only distinct boundaries still in the ring need storage, even if ACKs are lost.
        while (flushes.isNotEmpty() && flushes.first().position <= samples - length) flushes.removeFirst()
        if (length > 0 && flushes.lastOrNull()?.position != samples) {
            flushes.addLast(Flush(submitted, samples))
        }
    }

    fun flushConfirmed() {
        if (confirmed == submitted) return
        confirmed++
        if (flushes.firstOrNull()?.number != confirmed) return
        val newer = samples - flushes.removeFirst().position
        if (newer < length) length = newer.toInt()
    }

    fun remember(packet: ByteArray, now: Long) {
        if (now - lastSent > 800) length = 0
        lastSent = now
        decoder.decode(packet, frame)
        val count = (packet.size - HEADER_BYTES) * 2
        for (i in 0 until count) {
            history[end] = frame[i]
            samples++
        }
        length = minOf(length + count, history.size)
    }

    /** A sparse correlation search estimates the delay. Confirm on the entire frame
     * before subtracting: a loud but unrelated near-end voice must pass through. */
    fun clean(input: ShortArray, count: Int, now: Long): ShortArray {
        if (count != FRAME_SAMPLES || length < count || now - lastSent > 800) return input
        var energy = 0.0
        for (i in probes) energy += input[i].toDouble() * input[i]
        val minimumEnergy = probes.size * 100 * 100
        if (energy < minimumEnergy) return input
        var candidate = end - count
        var best = 0.0
        for (delay in count..length step 2) {
            val offset = end - delay
            var corr = 0.0
            var power = 0.0
            for (i in probes) {
                val s = history[(offset + i) and mask].toDouble()
                corr += input[i] * s
                power += s * s
            }
            if (power > minimumEnergy && corr * corr > best * power) {
                best = corr * corr / power
                candidate = offset
            }
        }
        if (best < energy * 0.28) return input
        energy = 0.0
        for (i in 0 until count) energy += input[i].toDouble() * input[i]
        best = energy * 0.32
        var gain = 0.0
        var match = 0
        for (offset in maxOf(end - length, candidate - 1)..minOf(end - count, candidate + 1)) {
            var power = 0.0
            var corr = 0.0
            for (i in 0 until count) {
                val s = history[(offset + i) and mask].toDouble()
                corr += input[i] * s
                power += s * s
            }
            if (power > 0 && corr * corr > best * power) {
                best = corr * corr / power
                match = offset
                gain = (corr / power).coerceIn(-1.5, 1.5)
            }
        }
        if (gain == 0.0) return input
        val matchStart = samples - (end - match)
        // A short, correlated voice can bias the whole-frame fit. Keep the measured
        // path only if an audible half still matches it; a uniform gain step must pass.
        if (gainStart >= samples - length && abs(gain - establishedGain) > abs(establishedGain) * .1 &&
            supportsGain(input, match, establishedGain)) {
            gain = establishedGain
            // The matching half is fresh evidence even when the original frame rolls out.
            gainStart = maxOf(gainStart, matchStart)
        } else if (best >= energy * .9) {
            establishedGain = gain
            gainStart = matchStart
        }
        for (i in 0 until count) {
            val echo = gain * history[(match + i) and mask]
            frame[i] = (input[i] - echo).toInt().coerceIn(-32768, 32767).toShort()
        }
        return frame
    }

    private fun supportsGain(input: ShortArray, match: Int, gain: Double): Boolean {
        val half = FRAME_SAMPLES / 2
        for (start in 0 until FRAME_SAMPLES step half) {
            var power = 0.0
            var error = 0.0
            for (i in start until start + half) {
                val echo = gain * history[(match + i) and mask]
                val residual = input[i] - echo
                power += echo * echo
                error += residual * residual
            }
            if (power > half * 100 * 100 && error <= power * .01) return true
        }
        return false
    }
}
