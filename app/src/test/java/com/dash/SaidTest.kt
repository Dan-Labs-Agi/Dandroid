package com.dash

import com.dash.control.Orchestrator.Decision
import com.dash.control.Orchestrator.Kind
import com.dash.control.Pending
import com.dash.control.Said
import com.dash.control.Said.Began
import com.dash.control.Said.Meaning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SaidTest {
    private fun said(began: Began, text: String, other: String = "") =
        Said(began).also { it.text = text; it.other = other }.meaning()

    @Test fun afterStartNoWakeWordIsNeededAndOneIsTakenOff() {
        assertEquals(Meaning("open Spotify", null, true), said(Began.CALLED, "open Spotify"))
        assertEquals(Meaning("open Spotify", null, true), said(Began.CALLED, "Hey Dani, open Spotify"))
        assertEquals(Meaning("", null, true), said(Began.CALLED, ""))
    }

    @Test fun theWakeWordAsARealVoiceWasWrittenDownStillCounts() {
        fun words(text: String) = said(Began.NAME, text).let { if (it.sure) it.words else null }
        assertEquals("please pause.", words("Dani, please pause."))
        assertEquals("play Despacito", words("Song. Hey Rani, play Despacito"))
        assertEquals("", words("Song. Hey Rani,"))
        assertEquals("play next song.", words("Here Dani play next song."))
        assertEquals("gaana chalao.", words("He Dani gaana chalao."))
        assertEquals("go down", words("Hi, Donny! hey Danny, go down"))
        assertEquals("go down", words("and then we all went out and hey Dani go down"))
        for (other in listOf("Rani is coming", "Danish, go down", "heading down the road", "I can again")) assertEquals(other, null, words(other))
    }

    @Test fun theVersionThatCaughtTheNameIsTheOwnersAndTheOtherGoesAlong() {
        assertEquals(Meaning("pause it.", "Head and pause it.", true), said(Began.NAME, "Head and pause it.", "Hey Dani, pause it."))
        assertEquals(Meaning("play this Pasito", "play Despacito", true), said(Began.NAME, "Hey Dani, play this Pasito", "Hey, Dani, play Despacito"))
        // The same words are no second version.
        assertEquals(Meaning("pause", null, true), said(Began.NAME, "Hey Dani, pause", "Hey, Dani. Pause."))
        // One heard only the name, the other what followed it.
        assertEquals("pause", said(Began.NAME, "Hey Dani", "Hey Dani, pause").words)
        // Vowel signs tell Hindi words apart.
        assertEquals("गीत", said(Began.NAME, "Hey Dani, गाते", "Hey Dani, गीत").also)
    }

    @Test fun overheardTalkIsForDashOnlyWhenItSaysTheName() {
        assertEquals(Meaning("open YouTube", null, false), said(Began.OVERHEARD, "open YouTube"))
        assertEquals(Meaning("Danny is here", null, false), said(Began.OVERHEARD, "Danny is here"))
        assertFalse(said(Began.OVERHEARD, "Hey Daniel, pass the salt").sure)
        // The words before the name were somebody else's.
        assertEquals(Meaning("stop", null, true), said(Began.WITHIN, "arre wait, hey Dani stop"))
        assertEquals(Meaning("go home", null, true), said(Began.WITHIN, "go home, hey Dani."))
        // The detector heard a name that nobody wrote down.
        assertFalse(said(Began.WITHIN, "we were heading down").sure)
    }

    @Test fun bothRecognizersMustHaveAnswered() {
        val said = Said(Began.NAME)
        said.text = "Hey Dani"
        assertFalse(said.ready)
        said.other = ""
        assertTrue(said.ready)
    }

    @Test fun onlyTheFirstAnswerCountsAndNobodyWaitsLongForOverheardTalk() {
        val both = Said(Began.NAME)
        assertFalse(both.first("Hey Dani, go home"))
        assertTrue(both.second("Hey Dani, go home."))
        assertFalse(both.first("again") || both.second("again") || both.late())
        assertEquals("Hey Dani, go home", both.text)
        // Nobody has written down what was said to Dash: the slow one is still waited for.
        val called = Said(Began.NAME)
        assertFalse(called.late())
        assertTrue(called.first("Hey Dani, go home"))
        // Fish has it, so Sarvam's failure up to eight seconds later holds nothing up.
        val lost = Said(Began.NAME).also { it.second("Hey Dani, go home") }
        assertTrue(lost.late())
        assertFalse(lost.first("", trouble = "lost"))
        assertNull(lost.trouble)
        assertTrue(Said(Began.OVERHEARD).late())
    }

    private val pending = Pending()

    private fun begin(began: Began, talking: Boolean = pending.talking(NOW)) = Said(began).also { pending.begin(it, talking) }
    private fun Said.words(text: String, running: Boolean = true): Boolean {
        this.text = text; other = ""
        return pending.heard(this, NOW, running)
    }

    @Test fun whatWasSaidFirstIsJudgedFirstWhicheverWordsComeFirst() {
        val one = begin(Began.NAME)
        val two = begin(Began.NAME)
        two.words("Hey Dani, play Despacito")
        assertNull(pending.next())
        one.words("Hey Dani, open Spotify")
        assertEquals(one, pending.next())
        pending.remove(one)
        assertEquals(two, pending.next())
        assertEquals("play Despacito", two.meaning().words)
    }

    @Test fun sixtySecondsAfterTheLastExchangeOnlyTheWakeWordIsHeard() {
        pending.talkedAt = NOW
        assertTrue(pending.talking(NOW + 59_999))
        assertFalse(pending.talking(NOW + 60_000))
        // Begun in time, it counts however late its words come.
        val last = begin(Began.OVERHEARD, pending.talking(NOW + 59_999))
        assertTrue(last in pending && last.talking)
        val late = begin(Began.OVERHEARD, pending.talking(NOW + 60_000))
        assertFalse(late in pending)
        // The name in the middle of it is heard all the same.
        late.began = Began.WITHIN
        assertTrue(pending.begin(late, false))
        assertTrue(begin(Began.NAME, false) in pending)
        // A phone that has only just started is in no conversation.
        assertFalse(Pending().talking(0))
    }

    @Test fun threeFollowUpsNeedNoWakeWordAndTalkToAFriendDoesNotKeepListeningOn() {
        pending.talkedAt = NOW
        var now = NOW
        repeat(3) {
            now += 50_000
            val next = begin(Began.OVERHEARD, pending.talking(now))
            next.words("scroll down")
            assertEquals(Kind.DO, pending.verdict(next, next.meaning().sure, Decision(Kind.DO)))
            pending.remove(next)
            pending.talkedAt = now
        }
        val friend = begin(Began.OVERHEARD, pending.talking(now + 50_000))
        friend.words("are you coming for dinner")
        assertEquals(Kind.IGNORE, pending.verdict(friend, false, Decision(Kind.IGNORE)))
        assertFalse(pending.talking(now + 60_000))
    }

    @Test fun withoutAJudgementOnlyWhatWasSaidToDashIsDone() {
        val friend = begin(Began.OVERHEARD, true)
        assertEquals(Kind.IGNORE, pending.verdict(friend, false, null))
        assertEquals(Kind.DO, pending.verdict(begin(Began.NAME), true, null))
    }

    @Test fun stopDropsWhatWasSaidBeforeItAndKeepsWhatCameAfter() {
        val judging = begin(Began.NAME).also { it.words("Hey Dani, open Spotify") }
        assertEquals(judging, pending.next())
        val unheard = begin(Began.NAME)
        val stop = begin(Began.NAME)
        val after = begin(Began.NAME)
        assertTrue(stop.words("Hey Dani, stop."))
        assertNull(pending.verdict(judging, true, Decision(Kind.DO)))
        assertEquals(listOf(after), pending.toList())
        assertFalse(unheard in pending)
        // In conversation "stop" needs no name while something runs. A friend's "wait" is only judged, and over music with nothing running it means the music.
        assertTrue(begin(Began.OVERHEARD, true).words("stop"))
        assertFalse(begin(Began.OVERHEARD, true).words("stop", running = false))
        assertFalse(begin(Began.OVERHEARD, true).words("wait"))
        assertFalse(begin(Began.NAME).also { it.music = true }.words("Hey Dani, stop", running = false))
    }

    @Test fun volumeDownDropsAJudgementUnderWayAndEndsTheConversation() {
        pending.talkedAt = NOW
        val judging = begin(Began.NAME).also { it.words("Hey Dani, open Spotify") }
        val room = begin(Began.OVERHEARD)
        pending.clear()
        assertNull(pending.verdict(judging, true, Decision(Kind.DO)))
        assertNull(pending.verdict(judging, true, null))
        assertFalse(pending.talking(NOW))
        assertFalse(pending.begin(room, false))
        assertTrue(begin(Began.NAME) in pending)
    }

    private companion object { const val NOW = 1_000_000L }
}
