package com.dandroid.glasses

/** One writer (BLE) and one decoder. Neither holds the lock during native work. */
internal class WakeWindow {
    class Batch {
        val samples = ShortArray(8_000) // At most half a second of pending 16 kHz PCM.
        var count = 0

        fun clear() {
            samples.fill(0, 0, count)
            count = 0
        }
    }

    /** Decoder-only: keep 160 ms of squared amplitudes, not the original microphone samples. */
    private class QuietTail {
        private val squares = IntArray(16_000 * 160 / 1_000)
        private var session = -1L
        private var next = 0
        private var full = false
        private var energy = 0L
        val quiet get() = full && energy <= 800L * 800 * squares.size

        fun append(generation: Long, batch: Batch) {
            if (session != generation) {
                session = generation
                next = 0
                full = false
                energy = 0L
            }
            for (i in maxOf(0, batch.count - squares.size) until batch.count) {
                val sample = batch.samples[i].toInt()
                val square = sample * sample
                if (full) energy -= squares[next]
                energy += square
                squares[next++] = square
                if (next == squares.size) {
                    next = 0
                    full = true
                }
            }
        }
    }

    private val tail = QuietTail()
    private enum class State { STOPPED, LISTENING, WAKING, CLOSED }
    private val lock = Object()
    private var pending = Batch()
    @Volatile private var state = State.STOPPED
    private var lastAudio = -1L
    private var batchAudio = -1L
    private var generation = 0L
    val closed get() = state == State.CLOSED

    fun reset(enabled: Boolean) = synchronized(lock) {
        resetLocked(if (enabled) State.LISTENING else State.STOPPED)
    }

    fun close() = synchronized(lock) { resetLocked(State.CLOSED) }

    private fun resetLocked(next: State, keepPending: Boolean = false) {
        // Even a same-mode reset must fence any queued or in-flight audio.
        if (closed || (state == next && lastAudio < 0L)) return
        generation++
        state = next
        if (!keepPending) pending.clear()
        if (pending.count == 0) lastAudio = -1L
        batchAudio = -1L
        lock.notify()
    }

    fun accept(samples: ShortArray, count: Int, now: Long) = synchronized(lock) {
        if ((state != State.LISTENING && state != State.WAKING) || count == 0) return@synchronized
        if (count !in 1..minOf(samples.size, pending.samples.size)) {
            resetLocked(State.LISTENING)
            return@synchronized
        }
        // Never splice a stalled or overrun stream into a half-decoded phrase.
        if ((lastAudio >= 0L && now - lastAudio > 500) || count > pending.samples.size - pending.count) {
            // A posted wake belongs to the completed batch, not the queue behind it.
            if (state == State.WAKING) pending.clear() else resetLocked(State.LISTENING)
        }
        samples.copyInto(pending.samples, pending.count, 0, count)
        pending.count += count
        lastAudio = now
        if (state == State.WAKING) return@synchronized
        lock.notify()
    }

    fun awaitAudio(): Long? = synchronized(lock) {
        while (!closed && (state != State.LISTENING || pending.count == 0)) lock.wait()
        if (closed) null else generation
    }

    /** Swap buffers to give the decoder exclusive use of the valid prefix. */
    fun take(session: Long, spare: Batch): Batch? {
        val batch = synchronized(lock) {
            while (session == generation && state == State.LISTENING && pending.count == 0) lock.wait()
            if (session != generation || state != State.LISTENING) return null
            // The single decoder owns this timestamp until it takes another batch.
            batchAudio = lastAudio
            pending.also { pending = spare }
        }
        // Don't include newer PCM queued while Vosk is decoding this batch.
        tail.append(session, batch)
        return batch
    }

    private fun fresh(now: Long) = batchAudio >= 0L && now - batchAudio in 0L..500L

    fun match(session: Long, finalText: String, confidence: Double, now: Long): Boolean = synchronized(lock) {
        if (session != generation || state != State.LISTENING || !fresh(now)) return@synchronized false
        if (!tail.quiet || confidence !in 0.75..1.0) return@synchronized false
        if (finalText != "hey dani" && finalText != "hey danny") return@synchronized false
        // Hold newer PCM for a fresh decoder if the main-thread callback expires.
        state = State.WAKING
        true
    }

    /** Recheck after dispatch to main. A delayed callback must not open a cloud session. */
    fun confirm(session: Long, now: Long): Boolean = synchronized(lock) {
        if (session != generation || state != State.WAKING) return@synchronized false
        val fresh = fresh(now)
        resetLocked(if (fresh) State.STOPPED else State.LISTENING, keepPending = !fresh)
        fresh
    }
}
