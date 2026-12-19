package com.dandroid.agent

import com.dandroid.agent.Orchestrator.Gate
import com.dandroid.agent.Orchestrator.Outcome
import com.dandroid.agent.safety.SafetyPolicy
import com.dandroid.agent.safety.SafetyPolicy.Verdict
import com.dandroid.agent.safety.ScreenInfo
import com.dandroid.agent.vault.Placeholders
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class OrchestratorSafetyTest {
    private class Script(vararg val steps: Action, val summaries: List<String> = emptyList()) : Executor {
        val tasks = mutableListOf<String>()
        val histories = mutableListOf<List<String>>()
        var i = 0
        override suspend fun predict(task: String, history: List<String>, screenshot: File): Prediction {
            tasks += task
            histories += history.toList()
            val action = steps[minOf(i, steps.size - 1)]
            val summary = summaries.getOrElse(i) { "step ${i + 1}" }
            i++
            return Prediction(action, summary, "", 0)
        }
    }

    private class Run(val outcome: Outcome, val done: List<Action>, val reports: List<String>)

    private fun run(
        sico: Executor,
        guard: suspend (Prediction) -> Verdict = { Verdict.Allow },
        confirm: suspend (String) -> Boolean = { false },
        gate: suspend () -> Gate = { Gate.READY },
        execute: suspend (Action) -> Boolean = { true },
        clock: () -> Long = { 0L },
    ): Run {
        val done = mutableListOf<Action>()
        val reports = mutableListOf<String>()
        var screen = 0L
        val outcome = runBlocking {
            Orchestrator(sico, { File("frame.jpg") }, { screen }, { a -> done += a; screen++; execute(a) },
                {}, { reports += it }, clock = clock, guard = guard, confirm = confirm, awaitUsable = gate).run("Do it")
        }
        return Run(outcome, done, reports)
    }

    // --- P1: lock lifecycle ---
    @Test fun pausesWhileLockedAndResumesOnAFreshScreen() {
        // Locked while Sico was thinking about step 1: that prediction must be thrown away.
        val gates = ArrayDeque(listOf(Gate.READY, Gate.RESUMED))
        val sico = Script(Action.Click(1, 1), Action.Click(2, 2), Action.Status(true))
        val result = run(sico, gate = { gates.removeFirstOrNull() ?: Gate.READY })
        assertEquals(Outcome.Done(null), result.outcome)
        assertEquals(listOf(Action.Click(2, 2)), result.done)
    }

    @Test fun stopsWhenLockedTooLong() {
        val result = run(Script(Action.Click(1, 1)), gate = { Gate.EXPIRED })
        assertEquals(Outcome.Stopped(Orchestrator.LOCKED_TOO_LONG), result.outcome)
        assertTrue(result.done.isEmpty())
    }

    @Test fun pausedTimeDoesNotCountTowardTheTimeLimit() {
        var now = 0L
        var first = true
        val gate: suspend () -> Gate = {
            if (first) { first = false; now += Orchestrator.MAX_MS + 1; Gate.RESUMED } else Gate.READY
        }
        val result = run(Script(Action.Click(1, 1), Action.Status(true)), gate = gate, clock = { now })
        assertEquals(Outcome.Done(null), result.outcome)
    }

    @Test fun lockGateWaitsForUnlock() = runBlocking {
        val gate = LockGate(maxPauseMs = 5_000)
        assertEquals(Gate.READY, gate.await())
        gate.lock()
        launch { kotlinx.coroutines.delay(50); gate.unlock() }
        assertEquals(Gate.RESUMED, gate.await())
        gate.lock()
        assertEquals(Gate.EXPIRED, LockGate(maxPauseMs = 50).apply { lock() }.await())
    }

    // --- P3 to P6: verdicts ---
    @Test fun paymentDenialHandsTheTaskBack() {
        val result = run(Script(Action.Click(1, 1)), guard = { Verdict.Deny("Finish this payment yourself", handOff = true) })
        assertEquals(Outcome.HandedOff("Finish this payment yourself"), result.outcome)
        assertTrue(result.done.isEmpty())
    }

    @Test fun blockedActionsAreNeverExecutedAndSicoIsTold() {
        val sico = Script(Action.Click(1, 1), Action.Click(2, 2), Action.Status(true))
        val result = run(sico, guard = { p -> if (p.action == Action.Click(1, 1)) Verdict.Deny("nope") else Verdict.Allow })
        assertEquals(listOf(Action.Click(2, 2)), result.done)
        assertEquals(listOf("step 1 (blocked: nope)"), sico.histories[1])
    }

    @Test fun repeatedBlocksStopTheTask() {
        val sico = Script(Action.Click(1, 1), Action.Click(2, 2), Action.Click(3, 3), Action.Click(4, 4))
        val result = run(sico, guard = { Verdict.Deny("nope") })
        assertTrue(result.outcome is Outcome.Stopped)
        assertTrue(result.done.isEmpty())
    }

    @Test fun riskyActionsRunOnlyAfterAYes() {
        val sico = Script(Action.Click(1, 1), Action.Status(true))
        val confirm: suspend (Prediction) -> Verdict = { Verdict.Confirm("Send?") }
        val no = run(sico, guard = confirm, confirm = { false })
        assertTrue(no.outcome is Outcome.Stopped)
        assertTrue(no.done.isEmpty())
        val yes = run(Script(Action.Click(1, 1), Action.Status(true)), guard = confirm, confirm = { it == "Send?" })
        assertEquals(listOf(Action.Click(1, 1)), yes.done)
    }

    // --- P9: the vault value never enters the loop's text ---
    @Test fun vaultSecretNeverAppearsInHistoryReportsOrTasks() {
        val sentinel = "S3NT1NEL-9917"
        val placeholder = Placeholders.of("bank_login")
        val sico = Script(Action.Click(1, 1), Action.InputText(placeholder), Action.Status(true),
            summaries = listOf("Tap the password box", "Fill the saved password", "done"))
        val screen = ScreenInfo("com.example.bank", listOf("Login"), focusedSecret = true)
        var typed: String? = null
        val result = run(sico,
            guard = { p -> SafetyPolicy.check(p.action, screen, null, p.summary) },
            // Stands in for ActionExecutor + VaultFill: resolves the placeholder outside the loop.
            execute = { a -> if (a is Action.InputText && Placeholders.whole(a.text) == "bank_login") typed = sentinel; true })
        assertEquals(Outcome.Done(null), result.outcome)
        assertEquals(sentinel, typed)
        val everything = sico.tasks + sico.histories.flatten() + result.reports + result.done.map(Action::toString)
        assertTrue(everything.none { sentinel in it })
    }
}
