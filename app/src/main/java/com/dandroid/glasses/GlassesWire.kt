package com.dandroid.glasses

/** A setup step advances only on its own successful GATT completion, not when queued. */
internal class GlassesSetup(
    private val advance: (Step) -> Unit,
    private val dropped: (String) -> Unit
) {
    enum class Step { CLOSED, CONNECT, MTU, DISCOVER, CTRL, MIC, READY }

    var step = Step.CLOSED
        private set
    var mtu = 23
        private set
    var incompatible = false
        private set

    fun begin() {
        mtu = 23
        incompatible = false
        step = Step.CONNECT
    }

    fun cancel() {
        step = Step.CLOSED
    }

    fun fail(reason: String) {
        if (step == Step.CLOSED) return
        cancel()
        dropped(reason)
    }

    private fun next(target: Step) {
        step = target
        advance(target)
    }

    fun connected(status: Int) {
        if (step != Step.CONNECT) return
        if (status != 0) return fail("Glasses connection failed (GATT $status)")
        next(Step.MTU)
    }

    fun negotiated(value: Int, status: Int) {
        if (step == Step.CLOSED || step == Step.CONNECT) return
        if (status != 0) return fail("MTU negotiation failed (GATT $status)")
        if (value < FRAME_BYTES + 3) {
            incompatible = true
            return fail("MTU $value too small for glasses audio (need ${FRAME_BYTES + 3})")
        }
        mtu = value
        if (step == Step.MTU) next(Step.DISCOVER)
    }

    fun discovered(status: Int, ctrl: Boolean, mic: Boolean, speaker: Boolean) {
        if (step != Step.DISCOVER) return
        if (status != 0) return fail("Glasses service discovery failed (GATT $status)")
        if (!ctrl || !mic || !speaker) {
            incompatible = true
            val missing = buildList {
                if (!ctrl) add("CTRL")
                if (!mic) add("MIC")
                if (!speaker) add("SPK")
            }
            return fail("Incompatible glasses firmware: missing Dani audio channels or properties: ${missing.joinToString()}")
        }
        next(Step.CTRL)
    }

    fun subscribed(channel: Step, status: Int) {
        if (step != channel || (channel != Step.CTRL && channel != Step.MIC)) return
        if (status != 0) return fail("$channel notification setup failed (GATT $status)")
        next(if (channel == Step.CTRL) Step.MIC else Step.READY)
    }
}

/** CTRL telemetry can stay healthy while the audio characteristic has stalled. */
internal class MicWatch {
    private var last: Long? = null
    fun enable(now: Long) { if (last == null) last = now }
    fun disable() { last = null }
    fun frame(now: Long) { if (last != null) last = now }
    fun stalled(now: Long) = last?.let { now - it >= 4_000L } ?: false
}

/** Hold at most one reordered successor and the two possible reboot frames. */
internal class GlassesMic(
    private val onDecodedFrame: (() -> Unit)? = null,
    private val audio: (ShortArray, Int) -> Unit
) {
    private companion object {
        const val MAX_GAP = 250 // five seconds; larger jumps start a new timeline
        const val MAX_SILENCE = 5
    }

    private val decoder = Adpcm()
    private val pcm = ShortArray(FRAME_SAMPLES)
    private val silence = ShortArray(MAX_SILENCE * FRAME_SAMPLES)
    private var last = -1
    private var pending: ByteArray? = null
    private var restartZero: ByteArray? = null
    private var restartNext: ByteArray? = null // 1, or 2 arriving ahead of 1
    val waiting get() = pending != null || restartZero != null || restartNext != null
    val heldSequence get() = pending?.let { sequence(it) } ?: -1
    var packets = 0
        private set
    var lost = 0
        private set
    var malformed = 0
        private set

    fun reset() {
        restart()
        packets = 0
        lost = 0
        malformed = 0
    }

    fun restart() {
        pending = null
        clearCandidates()
        last = -1
    }

    private fun clearCandidates() {
        restartZero = null
        restartNext = null
    }

    private fun acceptRestart(zero: ByteArray, next: ByteArray) {
        restart()
        deliver(zero)
        deliver(next)
    }

    private fun sequence(packet: ByteArray) =
        (packet[0].toInt() and 255) or ((packet[1].toInt() and 255) shl 8)

    fun receive(packet: ByteArray): Boolean {
        if (packet.size != FRAME_BYTES || packet[4].toInt() !in 0..88) {
            malformed++
            return false
        }
        val seq = sequence(packet)
        // Either 0/1 or 0/2 can be late after wrap. Let the old timeline continue
        // until the original deadline unless all three opening frames arrive.
        if (last in 3..MAX_GAP) {
            val zero = restartZero
            if (seq == 0) {
                if (zero != null) return false
                restartZero = packet
                return true
            }
            if (seq == 1 || (seq == 2 && zero != null)) {
                val next = restartNext
                if (next == null) {
                    restartNext = packet
                    return true
                }
                if (zero == null || seq == sequence(next)) return false
                acceptRestart(zero, if (seq == 1) packet else next)
                deliver(if (seq == 2) packet else next)
                return true
            }
        }
        if (last != -1) {
            val distance = (seq - last) and 0xffff
            if (distance == 0 || distance >= 65536 - MAX_GAP) return false
            val held = pending
            if (distance == 2 && held != null) return false
            clearCandidates()
            if (distance == 1) {
                deliver(packet)
                releasePending()
                return true
            }
            // The held successor closes the first gap; measure the next gap from it.
            val ahead = if (held == null) distance else (seq - sequence(held)) and 0xffff
            if (ahead > MAX_GAP + 1) {
                restart()
            } else {
                if (held != null) releasePending()
                if (ahead == 2) {
                    pending = packet // API 33 supplies a snapshot, not the mutable characteristic.
                    return true
                }
            }
        }
        deliver(packet)
        return true
    }

    fun releasePending() {
        // Without a continuation, retain the two-packet reboot heuristic. A lone
        // candidate expires without advancing the decoder or the watchdog.
        val zero = restartZero
        val next = restartNext
        if (zero != null && next != null) return acceptRestart(zero, next)
        clearCandidates()
        val packet = pending ?: return
        pending = null
        deliver(packet)
    }

    private fun deliver(packet: ByteArray) {
        val seq = sequence(packet)
        val gap = (seq - last - 1) and 0xffff
        // Larger jumps are discontinuities. Never synthesize more than 100 ms of silence.
        if (last != -1 && gap in 1..MAX_GAP) {
            lost += gap
            if (gap <= MAX_SILENCE) audio(silence, gap * FRAME_SAMPLES)
        }
        last = seq
        packets++
        decoder.decode(packet, pcm)
        onDecodedFrame?.invoke()
        audio(pcm, FRAME_SAMPLES)
    }
}

/** One asynchronous GATT write at a time. CTRL always precedes the next unsubmitted audio frame. */
internal class GlassesOutput(
    private val busyCode: Int,
    capacityFrames: Int = 30 * 50,
    private val failed: (String) -> Unit
) {
    enum class Channel { CTRL, SPK }

    private val controls = ArrayDeque<ByteArray>()
    private val pcm by lazy(LazyThreadSafetyMode.NONE) { ShortArray(capacityFrames * FRAME_SAMPLES) }
    private val encoder = Adpcm()
    private val frame = ByteArray(FRAME_BYTES)
    private var prepared: ByteArray? = null
    private var preparedSamples = 0
    private var head = 0
    private var size = 0
    private var sequence = 0
    private var tailAt = 0L
    private var playUntil = 0L
    private var busySince = -1L
    private var retryAt = 0L
    var inFlight: Channel? = null
        private set
    var dropped = 0
        private set
    val queuedMs get() = (size + 15) / 16

    fun reset() {
        clear(false)
        sequence = 0
        dropped = 0
    }

    fun clear(countDrops: Boolean) {
        if (countDrops) {
            dropped += (size + FRAME_SAMPLES - 1) / FRAME_SAMPLES
            if (inFlight == Channel.SPK) dropped++
        }
        controls.clear()
        inFlight = null
        resetRetry()
        flush()
    }

    private fun resetRetry() {
        busySince = -1
        retryAt = 0
    }

    private fun flush() {
        head = 0
        size = 0
        prepared = null
        playUntil = 0
        encoder.reset()
    }

    fun command(text: String) {
        if (controls.size >= 32) return failed("Glasses control queue full")
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > FRAME_BYTES) return failed("Glasses command too large")
        if (text == "flush") flush()
        if (controls.isEmpty()) resetRetry() // First CTRL preempts any unsubmitted busy SPK.
        controls.addLast(bytes)
    }

    fun enqueue(samples: ShortArray, count: Int, now: Long) {
        require(count in 0..samples.size)
        if (count == 0) return
        val n = minOf(count, pcm.size - size)
        if (n < count) dropped += (count - n + FRAME_SAMPLES - 1) / FRAME_SAMPLES
        if (n == 0) return
        val tail = (head + size) % pcm.size
        val first = minOf(n, pcm.size - tail)
        samples.copyInto(pcm, tail, 0, first)
        if (first < n) samples.copyInto(pcm, 0, first, n)
        size += n
        tailAt = now + 80
    }

    /** Returns the next wakeup delay, or null if idle/waiting for onCharacteristicWrite. */
    fun pump(now: Long, write: (Channel, ByteArray) -> Int): Long? {
        if (inFlight != null) return null
        if (now < retryAt) return retryAt - now
        val command = controls.firstOrNull()
        val channel = if (command != null) Channel.CTRL else Channel.SPK
        if (command == null && prepared == null) {
            if (size == 0) return null
            if (size < FRAME_SAMPLES && now < tailAt) return tailAt - now
            if (playUntil > now + 380) return playUntil - now - 380 // at most 400 ms ahead
            if (now > playUntil + 300) encoder.reset()
            preparedSamples = minOf(size, FRAME_SAMPLES)
            val packet = if (preparedSamples == FRAME_SAMPLES) frame else ByteArray(HEADER_BYTES + (preparedSamples + 1) / 2)
            encoder.encode(packet, sequence, pcm, head, preparedSamples)
            prepared = packet
        }
        val result = write(channel, command ?: checkNotNull(prepared))
        if (result == busyCode) {
            // Android has not accepted the operation. Retain the exact payload and sequence number.
            if (busySince < 0) busySince = now
            if (now - busySince < 200) {
                retryAt = now + 10
                return 10L
            }
        }
        if (result != 0) {
            failed("$channel write rejected (Bluetooth $result)")
            return null
        }
        resetRetry()
        inFlight = channel
        if (command != null) {
            controls.removeFirst()
        } else {
            size -= preparedSamples
            head = if (size == 0) 0 else (head + preparedSamples) % pcm.size
            prepared = null
            sequence = (sequence + 1) and 0xffff
            playUntil = maxOf(now, playUntil) + (preparedSamples + 15) / 16
        }
        return null
    }

    fun written(channel: Channel, status: Int) {
        if (inFlight != channel) return
        if (status != 0) return failed("$channel write failed (GATT $status)")
        inFlight = null
    }
}
