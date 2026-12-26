package com.dash

import com.dash.agent.voice.SpeechFailure.Kind
import com.dash.control.CustomSession
import com.dash.control.CustomSession.State
import com.dash.control.CustomSession.Step
import com.dash.control.CustomSession.Why
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomSessionTest {
    private val session = CustomSession(loop = true)

    private fun CustomSession.play(from: Long, until: Long, music: Boolean): List<Step> =
        (from..until step 250).map { tick(it, music) }.filter { it != Step.None }

    @Test fun everyOutcomeReturnsToListeningForTheNextRequest() {
        assertEquals(Step.Listen(1), session.startVoice(0))
        // Success, success=false, a timeout and refusals all reach the session as a finished request.
        for (turn in 1..5) {
            assertEquals(Step.Run("request $turn"), session.heard(turn, "request $turn"))
            assertEquals(Step.None, session.tick(turn * 1_000L, false))
            assertEquals(State.WORKING, session.state)
            assertEquals(Step.Listen(turn + 1), session.finished(turn * 1_000L))
        }
    }

    @Test fun aFatalFailureEndsTheSession() {
        session.startVoice(0)
        session.heard(1, "request")
        assertEquals(Step.Stop(Why.DONE), session.finished(10, fatal = true))
        assertFalse(session.end())
    }

    @Test fun aOneShotTaskRunsOnceAndNeverListens() {
        val once = CustomSession(loop = false)
        assertEquals(Step.Run("typed"), once.startTask("typed"))
        assertEquals(emptyList<Step>(), once.play(0, 5_000, music = false))
        assertEquals(Step.Stop(Why.DONE), once.finished(5_000))
        assertEquals(emptyList<Step>(), once.play(5_000, 300_000, music = false))
        assertEquals(Step.None, once.startVoice(300_000))
    }

    @Test fun nothingListensOrRunsAfterTheEnd() {
        val states = listOf<(CustomSession) -> Unit>(
            {}, { it.startVoice(0) }, { it.startVoice(0); it.heard(1, "request") },
            { it.startVoice(0); it.heard(1, "request"); it.play(0, 2_000, music = true); it.finished(2_000) },
        )
        for (reach in states) {
            val ended = CustomSession(loop = true).also(reach)
            assertTrue(ended.end())
            assertFalse(ended.end())
            ended.partial(1, 10)
            assertEquals(Step.None, ended.heard(1, "late request"))
            assertEquals(Step.None, ended.missed(1, Kind.RETRY, 10))
            assertEquals(Step.None, ended.finished(10))
            assertEquals(Step.None, ended.tap(10))
            assertEquals(Step.None, ended.startVoice(10))
            assertEquals(Step.None, ended.startTask("late"))
            assertEquals(emptyList<Step>(), ended.play(0, 300_000, music = false))
            assertEquals(State.ENDED, ended.state)
        }
    }

    @Test fun twoMinutesWithoutSpeechStandByAndThirtyMoreEndOnce() {
        session.startVoice(0)
        session.partial(1, 60_000)
        assertEquals(Step.None, session.tick(179_999, false))
        assertFalse(session.standby)
        assertEquals(Step.None, session.tick(180_000, false))
        assertTrue(session.standby)
        assertEquals(State.LISTENING, session.state)
        val end = 180_000 + CustomSession.STANDBY_MS
        assertEquals(Step.None, session.tick(end - 1, false))
        assertEquals(Step.Stop(Why.SILENCE), session.tick(end, false))
        assertEquals(Step.None, session.tick(end + 250, false))
    }

    @Test fun standbyRunsOnlyWhatStartsWithTheWakeWord() {
        session.startVoice(0)
        session.tick(CustomSession.SILENCE_MS, false)
        assertEquals(Step.None, session.heard(1, "Danny said open Spotify"))
        assertEquals(Step.Listen(2), session.tick(121_000, false))
        assertTrue(session.standby)
        // A song passes, and it is still only listening for its name.
        assertEquals(listOf(Step.Pause), session.play(121_000, 123_000, music = true))
        assertEquals(listOf(Step.Listen(3)), session.play(123_000, 126_000, music = false))
        assertTrue(session.standby)
        assertEquals(Step.Listen(4), session.heard(3, "Hey Dani"))
        assertFalse(session.standby)
        assertEquals(Step.Run("open Spotify"), session.heard(4, "open Spotify"))
        session.finished(130_000)
        session.tick(130_000 + CustomSession.SILENCE_MS, false)
        assertEquals(Step.Run("गाना चलाओ"), session.heard(5, "हे दानी, गाना चलाओ"))
        assertFalse(session.standby)
    }

    @Test fun musicDoesNotPutOffTheEndOfStandby() {
        val end = CustomSession.SILENCE_MS + CustomSession.STANDBY_MS
        session.startVoice(0)
        session.tick(CustomSession.SILENCE_MS, false)
        session.play(121_000, 123_000, music = true)
        session.play(123_000, 126_000, music = false)
        assertEquals(Step.Stop(Why.SILENCE), session.tick(end, false))
        // A song that outlasts standby ends it on time.
        val playing = CustomSession(loop = true)
        playing.startVoice(0)
        playing.tick(CustomSession.SILENCE_MS, false)
        assertEquals(listOf(Step.Pause, Step.Stop(Why.SILENCE)), playing.play(121_000, end, music = true))
    }

    @Test fun theWakeAndStopWordsWorkInHindiAndKannada() {
        assertEquals("गाना चलाओ", CustomSession.afterWake("हाय डैनी गाना चलाओ"))
        assertEquals("", CustomSession.afterWake("ओके डेनी।"))
        assertEquals("ಹಾಡು ಹಾಕು", CustomSession.afterWake("ಹೇ ದಾನಿ, ಹಾಡು ಹಾಕು"))
        assertEquals("", CustomSession.afterWake("ಓಕೆ ಡ್ಯಾನಿ"))
        assertEquals(null, CustomSession.afterWake("दानी ने कहा गाना चलाओ"))
        assertEquals(null, CustomSession.afterWake("हे दानीश"))
        assertEquals(null, CustomSession.afterWake("ಹೇ ದಾನಿಗಳು"))
        for (word in listOf("stop.", "रुको।", "रहने दो", "बस॥", "ನಿಲ್ಲಿಸು", "ಸಾಕು.", "ನಿಲ್ಲು")) {
            val working = CustomSession(loop = true).apply { startVoice(0); heard(1, "request") }
            assertTrue(word, working.interrupt(word, 10) is Step.Listen)
        }
    }

    @Test fun silentRecognizerRestartsDoNotExtendTheTwoMinutes() {
        session.startVoice(0)
        var turn = 1
        var stopped: Step = Step.None
        for (now in 5_000L..120_000L step 5_000) {
            session.missed(turn, Kind.NO_SPEECH, now)
            stopped = session.tick(now, false)
            if (stopped is Step.Listen) turn = stopped.turn
        }
        assertTrue(session.standby)
    }

    @Test fun musicPausesListeningAndOneTapListensOnce() {
        session.startVoice(0)
        session.heard(1, "play jazz")
        assertEquals(emptyList<Step>(), session.play(0, 2_000, music = true))
        assertEquals(Step.Pause, session.finished(2_000))
        // Paused time is not silence: the song may last longer than two minutes.
        assertEquals(emptyList<Step>(), session.play(2_000, 300_000, music = true))
        assertEquals(Step.Listen(2), session.tap(300_000))
        assertEquals(Step.None, session.tap(300_001))
        assertEquals(emptyList<Step>(), session.play(300_000, 304_000, music = true))
        assertEquals(Step.Pause, session.missed(2, Kind.NO_SPEECH, 304_000))
        assertEquals(emptyList<Step>(), session.play(304_000, 310_000, music = true))
        session.tap(310_000)
        session.heard(3, "next song")
        assertEquals(Step.Pause, session.finished(312_000))
    }

    @Test fun musicStoppingResumesButTheGapBetweenSongsDoesNot() {
        session.startVoice(0)
        session.heard(1, "play jazz")
        session.play(0, 2_000, music = true)
        session.finished(2_000)
        assertEquals(emptyList<Step>(), session.play(2_250, 3_750, music = false))
        assertEquals(emptyList<Step>(), session.play(4_000, 6_000, music = true))
        assertEquals(listOf(Step.Listen(2)), session.play(6_250, 9_000, music = false))
    }

    @Test fun musicThatStartsWhileListeningClosesTheMicrophoneButABeepDoesNot() {
        session.startVoice(0)
        session.heard(1, "open settings")
        session.finished(1_000)
        assertEquals(emptyList<Step>(), session.play(1_000, 1_500, music = true))
        assertEquals(emptyList<Step>(), session.play(1_750, 2_000, music = false))
        assertEquals(listOf(Step.Pause), session.play(2_250, 4_000, music = true))
        assertEquals(Step.None, session.heard(2, "sung words"))
    }

    @Test fun failuresBackOffAndTheFifthInARowEnds() {
        session.startVoice(0)
        var now = 0L
        for ((failure, wait) in listOf(500L, 1_000L, 2_000L, 4_000L).withIndex()) {
            assertEquals(Step.None, session.missed(failure + 1, Kind.RETRY, now))
            assertEquals(Step.None, session.tick(now + wait - 1, false))
            now += wait
            assertEquals(Step.Listen(failure + 2), session.tick(now, false))
        }
        assertEquals(Step.Stop(Why.RECOGNIZER), session.missed(5, Kind.RETRY, now))
    }

    @Test fun aRecognizerThatHearsNothingAtOnceCannotSpin() {
        session.startVoice(0)
        session.missed(1, Kind.NO_SPEECH, 5)
        assertEquals(Step.None, session.tick(250, false))
        assertEquals(Step.Listen(2), session.tick(505, false))
    }

    @Test fun anUnusableRecognizerEndsAtOnceAndStaleTurnsAreIgnored() {
        session.startVoice(0)
        session.missed(1, Kind.NO_SPEECH, 5_000)
        assertEquals(Step.Listen(2), session.tick(5_000, false))
        assertEquals(Step.None, session.heard(1, "stale"))
        assertEquals(Step.Stop(Why.NO_RECOGNIZER), session.missed(2, Kind.UNUSABLE, 6_000))
    }

    @Test fun withTheWakeWordHeardElsewhereNoRequestOutlivesAWakeOrAStop() {
        val session = CustomSession(loop = true, woken = true)
        assertEquals(Step.Idle, session.startVoice(0))
        // The first command after Start needs no wake word.
        assertEquals(Step.Run("open Spotify"), session.said("open Spotify"))
        // Nothing that arrives while a request runs replaces it.
        assertEquals(Step.None, session.said("overheard"))
        assertEquals(Step.Idle, session.wake(10))
        assertEquals(State.LISTENING, session.state)
        // The cancelled request cannot finish into the new one.
        assertEquals(Step.None, session.finished(20))
        assertEquals(Step.Idle, session.said("Hey Dani, stop."))
        assertTrue(session.standby)
        // The phone woke on something that only sounded like the name.
        session.wake(30)
        assertEquals(Step.Idle, session.said("heading down the road"))
        assertTrue(session.standby)
        session.wake(35)
        assertEquals(Step.Run("go down"), session.said("Hi, Donny! hey Danny, go down"))
        assertEquals(Step.Idle, session.finished(40))
        val end = 40 + CustomSession.STANDBY_MS
        assertEquals(emptyList<Step>(), session.play(end - 1_000, end - 1, music = true))
        assertEquals(Step.Stop(Why.SILENCE), session.tick(end, true))
    }

    @Test fun heyDaniCutsInWithACorrectionAndOnlyWithTheGreeting() {
        assertEquals("go down", CustomSession.afterWake("Hey Dani, go down"))
        assertEquals("search for rice", CustomSession.afterWake("ok danny search for rice"))
        assertEquals("", CustomSession.afterWake("hey Danny"))
        assertEquals(null, CustomSession.afterWake("Danny said open Spotify"))
        assertEquals(null, CustomSession.afterWake("hey Danish, go down"))
        val session = CustomSession(loop = true)
        session.startTask("open spotify")
        assertEquals(CustomSession.Step.Run("go down"), session.interrupt("go down", 10))
        assertEquals(CustomSession.State.WORKING, session.state)
        assertTrue(session.interrupt("stop", 20) is CustomSession.Step.Listen)
        // Nothing to cut into once it is listening again, and a single typed task is never interrupted.
        assertEquals(CustomSession.Step.None, session.interrupt("go down", 30))
    }

    @Test fun aSessionThatCameBackAfterAPaymentRunsNothingWithoutTheWakeWord() {
        val session = CustomSession(loop = true, woken = true)
        session.startVoice(0, resumed = true)
        assertEquals(CustomSession.Step.Idle, session.said("open Spotify"))
        session.wake(10)
        // As Sarvam wrote it for a Hindi voice.
        assertEquals(CustomSession.Step.Run("gaana chalao."), session.said("He Dani gaana chalao."))
    }

    @Test fun theWakeWordAsARealVoiceWasWrittenDownStillCounts() {
        fun woken(text: String): Step { val session = CustomSession(loop = true, woken = true); session.startVoice(0); session.wake(1); return session.said(text) }
        // From the owner's phone: "hey" was lost, and words from before the wake word came along.
        assertEquals(Step.Run("please pause."), woken("Dani, please pause."))
        assertEquals(Step.Run("play Despacito"), woken("Song. Hey Rani, play Despacito"))
        assertEquals(Step.Idle, woken("Song. Hey Rani,"))
        // Not the name, or too far in to be what woke it.
        for (other in listOf("Rani is coming", "Danish, go down", "and then we all went out and hey Dani go down")) assertEquals(other, Step.Idle, woken(other))
    }

    @Test fun aRequestGoesOnWhenWhatCutIntoItWasNotForDash() {
        val session = CustomSession(loop = true, woken = true)
        session.startVoice(0)
        session.said("play Despacito")
        session.wake(10)
        assertFalse(session.addressed("heading down the road"))
        assertEquals(Step.Run(CustomSession.CARRY_ON), session.carryOn())
        assertEquals(State.WORKING, session.state)
        // Nothing to go on with twice.
        assertEquals(Step.None, session.carryOn())
        // Without the wake word every word is taken, for the orchestrator to judge.
        session.finished(20)
        session.overhear()
        assertFalse(session.named)
        assertEquals(Step.Run("open YouTube"), session.said("open YouTube"))
        assertTrue(CustomSession.calls("arre wait, hey Dani stop")); assertFalse(CustomSession.calls("Danny is here"))
    }
}
