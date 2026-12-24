package com.dash.agent

import android.os.SystemClock
import com.dash.agent.safety.SafetyPolicy
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.io.File

/**
 * The offline loop from PLAN_MOBILE §5: screen → Sico → safety check → execute → settle → repeat.
 * Sico plans and tracks progress itself through its own `<summary>` history.
 *
 * plan2 additions: every action passes [guard] (P3–P6); risky ones need [confirm]; payments hand
 * the task back to the user; and [awaitUsable] pauses the loop while the phone is locked (P1).
 */
class Orchestrator(
    private val sico: Executor,
    private val snapshot: suspend () -> File,
    private val fingerprint: () -> Long,
    private val execute: suspend (Action) -> Boolean,
    private val settle: suspend () -> Unit,
    private val report: (String) -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val guard: suspend (Prediction) -> SafetyPolicy.Verdict = { SafetyPolicy.Verdict.Allow },
    private val confirm: suspend (String) -> Boolean = { false },
    private val awaitUsable: suspend () -> Gate = { Gate.READY },
) {
    sealed interface Outcome {
        data class Done(val answer: String?) : Outcome
        data object Infeasible : Outcome
        data class Stopped(val reason: String) : Outcome
        /** The user must finish this themselves (payments). */
        data class HandedOff(val reason: String) : Outcome
    }

    /** Lock state as seen by the loop: ready, ready again after a pause, or paused too long. */
    enum class Gate { READY, RESUMED, EXPIRED }

    companion object {
        const val MAX_ACTIONS = 40
        /** Active time only: time spent paused on the lock screen does not count. */
        const val MAX_MS = 10 * 60_000L
        const val PREDICT_TIMEOUT_MS = 120_000L
        const val NO_PROGRESS_LIMIT = 3
        const val LOCKED_TOO_LONG = "Paused too long while the phone was locked"
    }

    suspend fun run(task: String): Outcome {
        val started = clock()
        var paused = 0L
        val history = mutableListOf<String>()
        var unchanged = 0
        var repeated = 0
        var blocked = 0
        var last: Action? = null
        var failures = 0

        /** Waits out a lock; paused time is excluded from [MAX_MS]. */
        suspend fun usable(): Gate {
            val before = clock()
            val gate = awaitUsable()
            if (gate == Gate.RESUMED) paused += clock() - before
            return gate
        }

        for (step in 1..MAX_ACTIONS) {
            if (clock() - started - paused > MAX_MS) return Outcome.Stopped("Time limit reached")
            if (usable() == Gate.EXPIRED) return Outcome.Stopped(LOCKED_TOO_LONG)
            report("Thinking… (step $step)")
            val shot = snapshot()
            val prediction = try {
                withTimeout(PREDICT_TIMEOUT_MS) { sico.predict(task, history, shot) }
            } catch (e: ActionParser.Invalid) {
                if (++failures >= NO_PROGRESS_LIMIT) return Outcome.Stopped("The local model gave unreadable answers")
                continue
            } catch (e: TimeoutCancellationException) {
                // Not a cancellation of the task: report it instead of ending the loop silently.
                return Outcome.Stopped("The local model took too long to answer")
            }
            failures = 0
            when (val action = prediction.action) {
                is Action.Answer -> return Outcome.Done(action.text)
                is Action.Status -> return if (action.complete) Outcome.Done(null) else Outcome.Infeasible
                else -> Unit
            }
            repeated = if (prediction.action == last) repeated + 1 else 0
            last = prediction.action
            if (repeated >= NO_PROGRESS_LIMIT - 1) return Outcome.Stopped("Stuck repeating the same action")

            // The phone may have locked while Sico was thinking: never act on a screen from before a lock.
            when (usable()) {
                Gate.EXPIRED -> return Outcome.Stopped(LOCKED_TOO_LONG)
                Gate.RESUMED -> { last = null; repeated = 0; continue } // re-plan on a fresh screen
                Gate.READY -> Unit
            }
            val note = prediction.summary.ifEmpty { describe(prediction.action) }
            when (val verdict = guard(prediction)) {
                is SafetyPolicy.Verdict.Deny -> {
                    if (verdict.handOff) return Outcome.HandedOff(verdict.reason)
                    history += "$note (blocked: ${verdict.reason})"
                    if (++blocked >= NO_PROGRESS_LIMIT) return Outcome.Stopped("Stopped: ${verdict.reason}")
                    continue
                }
                is SafetyPolicy.Verdict.Confirm -> {
                    report(verdict.reason)
                    if (!confirm(verdict.reason)) return Outcome.Stopped("You said no: ${verdict.reason}")
                }
                SafetyPolicy.Verdict.Allow -> Unit
            }
            blocked = 0
            report(note)
            val before = fingerprint()
            val executed = execute(prediction.action)
            settle()
            unchanged = if (executed && fingerprint() != before) 0 else unchanged + 1
            if (unchanged >= NO_PROGRESS_LIMIT) return Outcome.Stopped("Nothing on screen is changing")
            history += note + if (executed) "" else " (failed)"
        }
        return Outcome.Stopped("Step limit reached")
    }

    private fun describe(action: Action) = when (action) {
        is Action.Click -> "Tap"
        is Action.DoubleTap -> "Double-tap"
        is Action.LongPress -> "Long-press"
        is Action.Drag -> "Drag"
        is Action.InputText -> "Type \"${action.text.take(40)}\""
        is Action.Scroll -> "Scroll ${action.direction.name.lowercase()}"
        Action.Back -> "Go back"
        Action.Home -> "Go home"
        is Action.OpenApp -> "Open ${action.name}"
        Action.Enter -> "Press Enter"
        Action.Wait -> "Wait"
        is Action.Answer, is Action.Status -> "Finish"
    }
}
