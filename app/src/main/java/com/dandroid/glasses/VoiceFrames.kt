package com.dandroid.glasses

/** Frames originate at 16 kHz. Buffer only after wake, while the authenticated socket opens. */
internal class VoiceFrames {
    // Cover the 12 s opening deadline plus half a second of BLE delivery jitter.
    private val ring = ShortArray(16_000 * 12 + JITTER)
    private var limit = ring.size
    private var leading = true
    private var head = 0
    var size = 0; private set
    private var previous: Int? = null
    val hasFrame get() = size >= FRAME

    fun append(input: ShortArray, count: Int): Boolean {
        require(count in 0..input.size)
        if (count > limit - size) return false
        val tail = (head + size) % ring.size
        val first = minOf(count, ring.size - tail)
        input.copyInto(ring, tail, 0, first)
        if (first < count) input.copyInto(ring, 0, first, count)
        if (leading) {
            // Keep 200 ms before the first sample above the glasses' quiet floor.
            // Only trim whole frames here; assess longer pauses once at ready().
            var quiet = 0
            while (quiet < count && input[quiet].toInt() in -100..100) quiet++
            if (quiet < count) leading = false
            val trim = (size + quiet - PRE_ROLL).coerceAtLeast(0) / FRAME * FRAME
            head = (head + trim) % ring.size
            size -= trim
        }
        size += count
        return true
    }

    fun ready() {
        leading = false
        if (size >= LONG_PAUSE) compactStartup()
        tightenLimit()
    }

    // Keep the first 600 ms for end-of-turn detection and the last 200 ms for
    // soft onsets. Never scan live packets or shorten ordinary pauses between words.
    private fun compactStartup() {
        var quiet = 0
        var start = 0
        var kept = 0
        // Include the end boundary so trailing silence is trimmed even without a next word.
        for (pos in 0..size step FRAME) {
            if (pos + FRAME <= size && quietFrame((head + pos) % ring.size)) {
                quiet += FRAME
                continue
            }
            if (quiet >= LONG_PAUSE) {
                kept = keep(start, pos - quiet + 30 * FRAME, kept)
                start = pos - PRE_ROLL
            }
            quiet = 0
        }
        size = keep(start, size, kept)
    }

    // A single sample above 100 is common in room noise. Require low frame
    // power as well as low peaks before treating a sustained run as quiet.
    private fun quietFrame(start: Int): Boolean {
        var power = 0
        for (i in start until start + FRAME) {
            val sample = ring[i].toInt()
            if (sample !in -800..800) return false
            power += sample * sample
            if (power > 180 * 180 * FRAME) return false
        }
        return true
    }

    // Move retained spans forward in logical ring order, including a partial last frame.
    private fun keep(start: Int, end: Int, dest: Int): Int {
        if (start == dest) return end
        var out = dest
        for (pos in start until end step FRAME) {
            val src = (head + pos) % ring.size
            val count = minOf(FRAME, end - pos)
            ring.copyInto(ring, (head + out) % ring.size, src, src + count)
            out += count
        }
        return out
    }

    // Return to the four-second live bound as startup speech drains, without
    // rejecting the next mic burst just because setup itself took longer.
    private fun tightenLimit() {
        limit = minOf(limit, maxOf(16_000 * 4, size + JITTER))
    }

    /** One 20 ms frame as PCM16LE. Interpolate continuously across the 3:2 rate boundary. */
    fun take(rate: Int): ByteArray {
        require(hasFrame && (rate == 16_000 || rate == 24_000))
        val bytes = ByteArray(rate / 50 * 2)
        var pos = 0
        fun emit(value: Int) {
            bytes[pos++] = value.toByte()
            bytes[pos++] = (value shr 8).toByte()
        }
        // Both the ring and the read index stay frame-aligned, including across wrap.
        if (rate == 16_000) {
            for (i in head until head + FRAME) emit(ring[i].toInt())
        } else {
            var last = previous ?: ring[head].toInt()
            for (i in head until head + FRAME step 2) {
                val a = ring[i].toInt()
                val b = ring[i + 1].toInt()
                emit((2 * last + a) / 3)
                emit(a)
                emit((a + 2 * b) / 3)
                last = b
            }
            previous = last
        }
        head = (head + FRAME) % ring.size
        size -= FRAME
        tightenLimit()
        return bytes
    }

    fun clear() {
        ring.fill(0)
        leading = true
        limit = ring.size
        size = 0
        head = 0
        previous = null
    }

    companion object {
        const val FRAME = 320
        private const val PRE_ROLL = 10 * FRAME
        private const val LONG_PAUSE = 75 * FRAME
        private const val JITTER = 8_000
    }
}
