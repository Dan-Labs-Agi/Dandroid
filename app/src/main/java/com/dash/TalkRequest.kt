package com.dash

import com.dash.agent.voice.SpeechFailure

/**
 * What one tap on Start does once Dash Controls have answered. A custom model without a task starts a
 * voice session; typing is only ever opened by the user, so it is not a step.
 */
internal enum class StartStep {
    NONE, SETUP, WAIT, TIMEOUT, LISTEN, RUN_TASK, VOICE, SHARE;

    companion object {
        fun next(controls: ControlsWait.Result, custom: Boolean, hasTask: Boolean): StartStep = when (controls) {
            ControlsWait.Result.IDLE -> NONE
            ControlsWait.Result.ENABLE -> SETUP
            ControlsWait.Result.WAIT -> WAIT
            ControlsWait.Result.TIMEOUT -> TIMEOUT
            ControlsWait.Result.READY -> when {
                custom -> if (hasTask) RUN_TASK else LISTEN
                else -> if (hasTask) SHARE else VOICE
            }
        }

        /**
         * Whether Home says that Dash Controls is off. A custom model opens Home without the setup page, and
         * Android turns the controls off when it force-stops Dash. A session, a pending Start or another message comes first.
         */
        fun controlsOff(custom: Boolean, enabled: Boolean, busy: Boolean, message: String) =
            custom && !enabled && !busy && message.isEmpty()
    }
}

/**
 * One spoken request of a custom-model session. Only its first final result counts: [run] gets
 * that text, or [failed] the reason when nothing was recognized. Partial text is only ever shown,
 * and after [cancel] every late recognizer callback is ignored. Main thread only.
 *
 * [warm] is called once, with no text, as soon as the words pause for [STABLE_MS] or are final, so the
 * model's connection can open early. [later] runs a block after a delay in milliseconds.
 */
internal class TalkRequest(
    private val show: (String) -> Unit,
    private val run: (String) -> Unit,
    private val failed: (SpeechFailure?) -> Unit,
    private val warm: () -> Unit,
    private val later: (Long, () -> Unit) -> Unit,
) {
    private var open = true
    private var warmed = false
    private var release: (() -> Unit)? = null
    private var heard = ""

    /** Opens the microphone. [listen] returns how to release it, or null if it could not start. */
    fun begin(listen: (partial: (String) -> Unit, done: (String?, SpeechFailure?) -> Unit) -> (() -> Unit)?) {
        release = listen(::partial, ::finish)
        if (release == null) finish(null, null)
    }

    fun partial(text: String) {
        if (!open || text == heard) return
        heard = text
        show(text)
        if (!warmed) later(STABLE_MS) { if (open && heard == text) warmOnce() }
    }

    fun finish(text: String?, failure: SpeechFailure?) {
        if (!open) return
        open = false
        if (text.isNullOrBlank()) return failed(failure)
        warmOnce()
        run(text.trim())
    }

    fun cancel() {
        if (!open) return
        open = false
        release?.invoke()
    }

    private fun warmOnce() {
        if (warmed) return
        warmed = true
        warm()
    }

    companion object { const val STABLE_MS = 250L }
}
