package com.dash

import com.dash.ControlsWait.Result
import com.dash.agent.voice.SpeechFailure
import org.junit.Assert.assertEquals
import org.junit.Test

class TalkRequestTest {
    private val shown = mutableListOf<String>()
    private val ran = mutableListOf<String>()
    private val failures = mutableListOf<SpeechFailure?>()
    private var warmed = 0
    private val timers = mutableListOf<() -> Unit>()
    private val request = TalkRequest(shown::add, ran::add, failures::add, { warmed++ },
        { delay, block -> assertEquals(250L, delay); timers.add(block) })
    private var micOpen = false
    private lateinit var recognized: (String?, SpeechFailure?) -> Unit
    private val busy = SpeechFailure("busy", SpeechFailure.Kind.RETRY)

    /** What the home screen does with one tap on Start, for a custom model with no task yet. */
    private fun tapStart(connected: Boolean, enabled: Boolean): StartStep {
        val controls = ControlsWait().apply { begin(0) }.advance(0, connected, enabled)
        val step = StartStep.next(controls, custom = true, hasTask = false)
        if (step == StartStep.LISTEN) request.begin { _, done ->
            micOpen = true
            recognized = done
            { micOpen = false }
        }
        return step
    }

    @Test fun startOnACustomModelListensWithoutTypingAndTheFinalWordsRunOnce() {
        assertEquals(StartStep.LISTEN, tapStart(connected = true, enabled = true))
        assertEquals(true, micOpen)
        recognized("open settings", null)
        recognized("open settings", null)
        assertEquals(listOf("open settings"), ran)
        assertEquals(StartStep.RUN_TASK, StartStep.next(Result.READY, custom = true, hasTask = true))
    }

    @Test fun missingControlsBlockBeforeTheMicrophoneOpens() {
        assertEquals(StartStep.SETUP, tapStart(connected = false, enabled = false))
        assertEquals(StartStep.WAIT, tapStart(connected = false, enabled = true))
        assertEquals(StartStep.TIMEOUT, StartStep.next(Result.TIMEOUT, custom = true, hasTask = false))
        assertEquals(false, micOpen)
    }

    @Test fun homeSaysControlsAreOffOnlyForAnIdleCustomModelWithNothingElseToSay() {
        assertEquals(true, StartStep.controlsOff(custom = true, enabled = false, busy = false, message = ""))
        assertEquals(false, StartStep.controlsOff(custom = true, enabled = true, busy = false, message = ""))
        assertEquals(false, StartStep.controlsOff(custom = false, enabled = false, busy = false, message = ""))
        assertEquals(false, StartStep.controlsOff(custom = true, enabled = false, busy = true, message = ""))
        assertEquals(false, StartStep.controlsOff(custom = true, enabled = false, busy = false, message = "No network"))
    }

    @Test fun otherModelsStillStartVoiceOrShareTheScreen() {
        assertEquals(StartStep.VOICE, StartStep.next(Result.READY, custom = false, hasTask = false))
        assertEquals(StartStep.SHARE, StartStep.next(Result.READY, custom = false, hasTask = true))
    }

    /** Ending the session and music both cancel the request. */
    @Test fun cancellingReleasesTheMicrophoneAndALateFinalNeverRuns() {
        tapStart(connected = true, enabled = true)
        request.partial("delete")
        request.cancel()
        recognized("delete everything", null)
        timers.forEach { it() }
        assertEquals(false, micOpen)
        assertEquals(emptyList<String>(), ran)
        assertEquals(emptyList<SpeechFailure?>(), failures)
        assertEquals(0, warmed)
    }

    @Test fun aRecognizerThatCannotStartFailsWithoutRunning() {
        request.begin { _, _ -> null }
        assertEquals(listOf<SpeechFailure?>(null), failures)
        assertEquals(emptyList<String>(), ran)
    }

    @Test fun onlyStableWordsWarmTheConnectionAndOnlyOnce() {
        request.partial("open")
        request.partial("open settings")
        timers[0]()
        assertEquals(0, warmed)
        request.partial("open settings")
        timers[1]()
        assertEquals(1, warmed)
        request.finish("open settings", null)
        assertEquals(1, warmed)
        assertEquals(2, timers.size)
    }

    @Test fun partialTextIsShownButNeverRuns() {
        request.partial("open")
        request.partial("open settings")
        assertEquals(listOf("open", "open settings"), shown)
        assertEquals(emptyList<String>(), ran)
    }

    @Test fun duplicateAndLateCallbacksAfterTheFinalResultAreIgnored() {
        request.partial("open")
        request.finish(" open settings ", null)
        request.finish("open settings", null)
        request.finish(null, busy)
        request.partial("open camera")
        assertEquals(listOf("open settings"), ran)
        assertEquals(listOf("open"), shown)
        assertEquals(emptyList<SpeechFailure?>(), failures)
    }

    @Test fun cancelBeforeTheFinalResultNeverRuns() {
        request.partial("delete")
        request.cancel()
        request.partial("delete everything")
        request.finish("delete everything", null)
        assertEquals(emptyList<String>(), ran)
        assertEquals(listOf("delete"), shown)
        assertEquals(emptyList<SpeechFailure?>(), failures)
    }

    @Test fun failedRecognitionDoesNotRunThePartialText() {
        request.partial("open")
        request.finish(null, busy)
        request.finish("open settings", null)
        assertEquals(emptyList<String>(), ran)
        assertEquals(listOf<SpeechFailure?>(busy), failures)
    }

    @Test fun blankFinalResultFailsInsteadOfRunning() {
        request.finish("  ", null)
        assertEquals(emptyList<String>(), ran)
        assertEquals(listOf<SpeechFailure?>(null), failures)
    }
}
