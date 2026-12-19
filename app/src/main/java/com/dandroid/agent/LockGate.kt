package com.dandroid.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * plan2 P1: the loop pauses while the phone is locked instead of ending. UI control is never
 * attempted while locked ([com.dandroid.skydive.SkydiveWindows.target] also refuses), and the
 * device is never unlocked by the app. Fed by SCREEN_OFF / USER_PRESENT broadcasts.
 */
class LockGate(private val maxPauseMs: Long = 10 * 60_000L) {
    private val locked = MutableStateFlow(false)

    val isLocked get() = locked.value

    fun lock() { locked.value = true }
    fun unlock() { locked.value = false }

    /** Returns at once if unlocked; otherwise waits for an unlock, up to [maxPauseMs]. */
    suspend fun await(): Orchestrator.Gate {
        if (!locked.value) return Orchestrator.Gate.READY
        val unlocked = withTimeoutOrNull(maxPauseMs) { locked.first { !it } }
        return if (unlocked == null) Orchestrator.Gate.EXPIRED else Orchestrator.Gate.RESUMED
    }
}
