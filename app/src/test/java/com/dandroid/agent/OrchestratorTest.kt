package com.dandroid.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class OrchestratorTest {
    private class Script(vararg val steps: Action) : Executor {
        val histories = mutableListOf<List<String>>()
        var i = 0
        override suspend fun predict(task: String, history: List<String>, screenshot: File): Prediction {
            histories += history.toList()
            val action = steps[minOf(i, steps.size - 1)]
            i++
            return Prediction(action, "step $i", "", 0)
        }
    }

    private fun run(sico: Executor, changes: Boolean = true, ok: Boolean = true): Pair<Orchestrator.Outcome, List<Action>> {
        val done = mutableListOf<Action>()
        var screen = 0L
        val outcome = runBlocking {
            Orchestrator(sico, { File("frame.jpg") }, { screen }, { a -> done += a; if (changes) screen++; ok },
                {}, {}, clock = { 0L }).run("Turn on Wi-Fi")
        }
        return outcome to done
    }

    @Test fun runsUntilSicoSaysComplete() {
        val sico = Script(Action.Click(1, 1), Action.Scroll(Action.Direction.DOWN), Action.Status(true))
        val (outcome, done) = run(sico)
        assertEquals(Orchestrator.Outcome.Done(null), outcome)
        assertEquals(listOf(Action.Click(1, 1), Action.Scroll(Action.Direction.DOWN)), done)
        assertEquals(listOf(emptyList(), listOf("step 1"), listOf("step 1", "step 2")), sico.histories)
    }

    @Test fun returnsAnswersAndInfeasible() {
        assertEquals(Orchestrator.Outcome.Done("42"), run(Script(Action.Answer("42"))).first)
        assertEquals(Orchestrator.Outcome.Infeasible, run(Script(Action.Status(false))).first)
    }

    @Test fun stopsWhenTheScreenNeverChanges() {
        val sico = Script(Action.Click(1, 1), Action.Click(2, 2), Action.Click(3, 3), Action.Click(4, 4))
        val (outcome, done) = run(sico, changes = false)
        assertTrue(outcome is Orchestrator.Outcome.Stopped)
        assertEquals(3, done.size)
    }

    @Test fun stopsWhenRepeatingTheSameAction() {
        val (outcome, done) = run(Script(Action.Click(5, 5)))
        assertTrue(outcome is Orchestrator.Outcome.Stopped)
        assertEquals(2, done.size)
    }

    @Test fun marksFailedActionsInHistory() {
        val sico = Script(Action.Back, Action.Status(true))
        run(sico, ok = false)
        assertEquals(listOf("step 1 (failed)"), sico.histories[1])
    }
}
