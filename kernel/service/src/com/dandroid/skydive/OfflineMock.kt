package com.dandroid.skydive

import kotlin.random.Random

/**
 * DEMO MOCK (branch offline-mock, not for release): Offline mode runs the online Skydive session
 * underneath and holds every step for 10–15 s, so it looks and paces like the on-device model.
 * The screen and task still go to the cloud. Set [ENABLED] to false to get the real offline mode back.
 */
object OfflineMock {
    const val ENABLED = true
    const val EXTRA = "mock_offline"

    /** Per-step hold, like a local model step. */
    fun stepDelayMs(): Long = Random.nextLong(10_000L, 15_001L)

    /**
     * Short hold for the action that follows a held step (the tap once the cursor reaches the
     * target). Kept well under the time the cloud's screenshot stays valid, so the tap isn't
     * skipped as stale context.
     */
    fun followUpDelayMs(): Long = Random.nextLong(1_500L, 3_001L)

    /** An action this soon after a held step is its follow-up and gets only the short hold. */
    const val FOLLOW_UP_WINDOW_MS = 20_000L

    /** Commands arriving this soon after the previous one belong to the same step: no second hold. */
    const val SAME_STEP_MS = 1_500L
}
