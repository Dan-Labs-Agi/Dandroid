package com.dandroid.glasses

/** Firmware replies in order, without turn IDs. Never have two gate-off requests outstanding. */
internal class DuplexGate {
    private enum class Phase { WAIT_ON, ON, WAIT_OFF, OFF, DRAIN_OFF }
    private var phase = Phase.WAIT_ON
    private var deadline = 0L
    private var baseline = 0
    private var hasMic = false
    val confirmed get() = phase == Phase.OFF

    fun reset() {
        phase = Phase.WAIT_ON
        deadline = 0L
        hasMic = false
    }

    /** True means issue mic on + gate off, starting a new bounded prebuffer. */
    fun begin(now: Long, packets: Int): Boolean {
        deadline = now + TIMEOUT_MS
        return requestOff(now, packets)
    }

    fun gateOn(now: Long, packets: Int): Boolean {
        // Even a duplicate of the initial on must not discharge a cancelled turn's off.
        if (phase != Phase.WAIT_ON) return false
        phase = Phase.ON
        return requestOff(now, packets)
    }

    private fun requestOff(now: Long, packets: Int): Boolean {
        if (phase != Phase.ON || now >= deadline) return false
        phase = Phase.WAIT_OFF
        baseline = packets
        return true
    }

    fun gateOff() {
        phase = when (phase) {
            Phase.WAIT_OFF -> Phase.OFF
            Phase.DRAIN_OFF -> Phase.WAIT_ON
            else -> phase
        }
    }

    fun audio(packets: Int): Boolean {
        if (phase != Phase.WAIT_OFF && !confirmed) return false
        // Gap-filling silence does not increment the decoded MIC packet counter.
        if (!hasMic) hasMic = packets != baseline
        return hasMic
    }

    fun authorized(now: Long) = confirmed && hasMic && now < deadline

    /** True means restore gate on. Cancelling while waiting for a barrier must not queue another. */
    fun end(): Boolean {
        deadline = 0L
        hasMic = false
        phase = when (phase) {
            Phase.WAIT_OFF -> Phase.DRAIN_OFF
            Phase.OFF -> Phase.WAIT_ON
            else -> return false
        }
        return true
    }

    companion object { const val TIMEOUT_MS = 3_500L }
}

/** All transitions are serialized by the service. No local wake audio belongs to a cloud session. */
internal class Conversation {
    enum class State { DISCONNECTED, IDLE, STANDBY, OPENING, LIVE }
    enum class Button { TALK, INTERRUPT, END }
    var state = State.DISCONNECTED; private set
    var handsFree = false; private set
    var speaking = false; private set
    val active get() = state == State.OPENING || state == State.LIVE
    val standby get() = state == State.STANDBY
    private var sustainedVad = false
    private var downAt: Long? = null
    private var deadline = 0L
    private var playbackDeadline = 0L
    private var unplayedMs = 0
    private var silentTail = 0
    private var retry = 0
    private var awakeUntil = 0L

    fun connected() {
        state = State.IDLE
        sleep()
    }

    /** A brief flap does not reset the backoff. A healthy link does. */
    fun stable() {
        retry = 0
        awakeUntil = 0L
    }

    fun disconnected(userStopped: Boolean) {
        state = State.DISCONNECTED
        sleep()
        if (userStopped) {
            handsFree = false
            stable()
        }
    }

    /** A series of failed attempts must not renew the CPU lock indefinitely. */
    fun retryAwakeMs(now: Long): Long {
        if (awakeUntil == 0L) awakeUntil = now + 60_000L
        return (awakeUntil - now).coerceAtLeast(0L)
    }

    fun reconnectDelayMs(): Long {
        val delay = minOf(20_000L, 1_000L shl retry)
        if (retry < 5) retry++
        return delay
    }

    fun enableWake(enable: Boolean) {
        handsFree = enable && state != State.DISCONNECTED
        if (!active || !enable) sleep()
    }

    fun buttonDown(now: Long) {
        if (state != State.DISCONNECTED && downAt == null) downAt = now
    }

    fun buttonUp(now: Long): Button? {
        val start = downAt ?: return null
        downAt = null
        return when {
            now - start >= 1_500L -> if (active) Button.END else null
            active -> Button.INTERRUPT
            else -> Button.TALK
        }
    }

    fun begin(now: Long, keyword: Boolean): Boolean {
        if (!standby && (keyword || state != State.IDLE)) return false
        downAt = null
        state = State.OPENING
        deadline = now + 12_000L
        return true
    }

    fun ready(now: Long, model: String): Boolean {
        if (state != State.OPENING || now >= deadline) return false
        state = State.LIVE
        sustainedVad = model == "gpt-realtime" || model == "gpt-realtime-2.1"
        deadline = now + SILENCE_MS
        return true
    }

    // Queued callbacks can run after silence expires but before the service's timeout handler.
    fun liveAt(now: Long) = state == State.LIVE && remaining(now) > 0L

    fun speech(now: Long, active: Boolean) {
        if (!liveAt(now)) return
        // Transcript activity is a pulse: only VAD guarantees a matching speech-stopped edge.
        speaking = sustainedVad && active
        deadline = maxOf(deadline, now + SILENCE_MS)
    }

    private fun backlog(queuedMs: Int, bufferMs: Int) =
        queuedMs.coerceIn(0, 30_000) + bufferMs.coerceIn(0, 8_000)

    /** Live can stream silence indefinitely. Track the last audible sample within the 16 kHz queue. */
    fun playback(now: Long, samples: ShortArray, queuedMs: Int, bufferMs: Int): Int {
        if (!liveAt(now)) return 0
        val total = backlog(queuedMs, bufferMs)
        val last = samples.indexOfLast { it > 400 || it < -400 }
        if (last >= 0) {
            silentTail = samples.lastIndex - last
            unplayedMs = (total - silentTail / 16).coerceAtLeast(0)
            playbackDeadline = now + unplayedMs + SILENCE_MS
        } else if (unplayedMs > 0) {
            silentTail += samples.size
            playbackProgress(now, queuedMs, bufferMs)
        }
        return total
    }

    fun playbackProgress(now: Long, queuedMs: Int, bufferMs: Int) {
        if (unplayedMs == 0 || !liveAt(now)) return
        val left = (backlog(queuedMs, bufferMs) - silentTail / 16).coerceAtLeast(0)
        // Rebase only on evidence of drain. A repeated/stale buffer reading cannot renew the timer.
        if (left >= unplayedMs) return
        unplayedMs = left
        // An empty queue proves playback ended by now, not that it lasted until this poll.
        val projected = now + left + SILENCE_MS
        playbackDeadline = if (left == 0) minOf(playbackDeadline, projected) else projected
    }

    private fun clearPlayback() {
        unplayedMs = 0
        playbackDeadline = 0L
    }

    fun interrupted(now: Long) {
        if (!liveAt(now)) return
        clearPlayback()
        deadline = now + SILENCE_MS
    }

    fun remaining(now: Long) = when {
        speaking -> SILENCE_MS
        active -> (maxOf(deadline, playbackDeadline) - now).coerceAtLeast(0L)
        else -> 0L
    }

    fun sleep() {
        downAt = null
        speaking = false
        clearPlayback()
        if (state != State.DISCONNECTED) state = if (handsFree) State.STANDBY else State.IDLE
    }

    companion object { const val SILENCE_MS = 30_000L }
}
