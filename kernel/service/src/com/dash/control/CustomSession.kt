package com.dash.control

import com.dash.agent.voice.SpeechFailure

/**
 * What a custom-model session does next. A voice session ([loop]) listens, runs one request and listens
 * again until it is ended; a typed or glasses task runs once and never listens. This class only decides:
 * [DashForeground] carries out each [Step]. Times are milliseconds from one clock. Main thread only.
 *
 * With [woken], [DashEars] hears the wake word, so there is no recognizer to open, pause or stand by.
 * LISTENING then also covers waiting for the wake word, which [standby] tells apart.
 */
internal class CustomSession(val loop: Boolean, private val woken: Boolean = false) {
    /** LISTENING includes the short gaps before the recognizer is opened again. */
    enum class State { STARTING, LISTENING, PAUSED, WORKING, ENDED }
    enum class Why { DONE, SILENCE, RECOGNIZER, NO_RECOGNIZER }

    sealed interface Step {
        data object None : Step
        /** Open the microphone. Its callbacks must carry [turn], so late ones are told apart. */
        data class Listen(val turn: Int) : Step
        /** Close the microphone and wait for the music to stop or for [tap]. */
        data object Pause : Step
        /** [woken] only: nothing to open or close, only the state to show. */
        data object Idle : Step
        data class Run(val text: String) : Step
        data class Stop(val why: Why) : Step
    }

    var state = State.STARTING
        private set
    private var turn = 0
    private var open = false
    private var openedAt = 0L
    private var retryAt = 0L
    private var failures = 0
    /** The last sign of speech, or when listening last became possible again. */
    private var quietSince = 0L
    /** The owner asked for this listen, so music does not stop it. */
    private var tapped = false
    private var music = false
    private var musicSince: Long? = null
    /** [woken]: the wake word opened the utterance being taken, so its words must begin with it too. */
    var named = false
        private set
    /** After [SILENCE_MS] the microphone stays on, but only what begins with the wake word is run. */
    var standby = false
        private set
    private var standbySince = 0L
    /** The time of the last [tick] or [partial], for [heard], which is told none. */
    private var clock = 0L

    /** The owner tapped Start. [resumed]: Dash came back by itself instead, so even the first command needs the wake word. */
    fun startVoice(now: Long, resumed: Boolean = false): Step {
        if (state != State.STARTING) return Step.None
        if (woken) {
            // After a tap the first command needs no wake word.
            named = resumed
            standby = resumed
            state = State.LISTENING
            quietSince = now
            return Step.Idle
        }
        tapped = true
        return listen(now)
    }

    /**
     * The wake word: the next utterance is for Dash. A running request is the caller's to cancel. [within] an
     * utterance, the wake word is not where that one begins.
     */
    fun wake(now: Long, within: Boolean = false): Step {
        if (!woken || state != State.LISTENING && state != State.WORKING) return Step.None
        state = State.LISTENING
        standby = false
        named = !within
        quietSince = now
        return Step.Idle
    }

    /** Speech without the wake word is being taken. Whether it is for Dash is for the orchestrator to say. */
    fun overhear() { named = false }

    /** Goes on with a request that something which was not for Dash cut into. */
    fun carryOn(): Step {
        if (state != State.LISTENING) return Step.None
        standby = false
        state = State.WORKING
        return Step.Run(CARRY_ON)
    }

    /** [woken]: words are still coming in. */
    fun speaking(now: Long) {
        if (!woken || state != State.LISTENING) return
        standby = false
        quietSince = now
    }

    /**
     * Whether [text] is for Dash: the first command after Start, or it begins with the wake word. The phone's
     * own detector also wakes on words that only sound like it, so the transcription has the last word.
     */
    fun addressed(text: String) = !named || withoutWake(text) != null

    /** [text] without the wake word. */
    fun command(text: String) = withoutWake(text) ?: text.trim()

    /** The whole utterance, wake word and all. */
    fun said(text: String): Step {
        if (!woken || state != State.LISTENING) return Step.None
        val meant = addressed(text)
        var words = text.trim()
        withoutWake(words)?.let { words = it }
        while (true) words = afterWake(words) ?: break
        standby = !meant || words.isEmpty() || stops(words)
        if (standby) return Step.Idle
        state = State.WORKING
        return Step.Run(words)
    }

    fun startTask(text: String): Step {
        if (state != State.STARTING) return Step.None
        state = State.WORKING
        return Step.Run(text)
    }

    /** Call often. [playing] is whether any app is playing media right now. */
    fun tick(now: Long, playing: Boolean): Step {
        clock = now
        if (woken) return if (state == State.LISTENING && now - quietSince >= STANDBY_MS) stop(Why.SILENCE) else Step.None
        followMusic(now, playing)
        return when (state) {
            // A song does not end standby: the words after it were not necessarily meant for Dash.
            // Nor does it put off the end of standby.
            State.PAUSED -> when {
                standbyOver(now) -> stop(Why.SILENCE)
                music -> Step.None
                else -> listen(now, standby)
            }
            State.LISTENING -> {
                if (!standby && now - quietSince >= SILENCE_MS) {
                    standby = true
                    standbySince = now
                    tapped = false
                }
                when {
                    music && !tapped -> pause()
                    standbyOver(now) -> stop(Why.SILENCE)
                    !open && now >= retryAt -> openMicrophone(now)
                    else -> Step.None
                }
            }
            else -> Step.None
        }
    }

    /** The owner tapped the paused session: listen once, even over music. */
    fun tap(now: Long): Step {
        if (state != State.PAUSED) return Step.None
        tapped = true
        return listen(now)
    }

    fun partial(turn: Int, now: Long) {
        clock = now
        if (current(turn)) quietSince = now
    }

    /** [text] is what the recognizer made of it, wake word and all. */
    fun heard(turn: Int, text: String): Step {
        if (!current(turn)) return Step.None
        open = false
        failures = 0
        val after = afterWake(text)
        if (standby && after == null) {
            // Not said to Dash: dropped here, and the next tick listens again.
            retryAt = clock
            return Step.None
        }
        if (after != null && after.isEmpty()) {
            tapped = true
            return listen(clock)
        }
        standby = false
        state = State.WORKING
        return Step.Run(after ?: text)
    }

    fun missed(turn: Int, kind: SpeechFailure.Kind, now: Long): Step {
        if (!current(turn)) return Step.None
        open = false
        if (kind == SpeechFailure.Kind.UNUSABLE) return stop(Why.NO_RECOGNIZER)
        // A recognizer that hears "nothing" at once is broken, and restarting it at once would spin.
        if (kind == SpeechFailure.Kind.NO_SPEECH && now - openedAt >= MIN_LISTEN_MS) {
            failures = 0
            if (music) return pause()
            tapped = false
            retryAt = now
            return Step.None
        }
        if (++failures == MAX_FAILURES) return stop(Why.RECOGNIZER)
        retryAt = now + (BACKOFF_MS shl (failures - 1))
        return Step.None
    }

    /** "Hey Dani, ..." while a request runs: [said] is what followed. Nothing or "stop" ends it and listens. */
    fun interrupt(said: String, now: Long): Step {
        if (state != State.WORKING || !loop) return Step.None
        if (said.isNotEmpty() && !stops(said)) return Step.Run(said)
        if (woken) return idle(now)
        tapped = true
        return listen(now)
    }

    /** The running request is over, however it went. [fatal] means no later request could work either. */
    fun finished(now: Long, fatal: Boolean = false): Step {
        if (state != State.WORKING) return Step.None
        if (!loop || fatal) return stop(Why.DONE)
        if (woken) return idle(now)
        tapped = false
        return if (music) pause() else listen(now)
    }

    /** True only the first time. Nothing listens or runs afterwards. */
    fun end(): Boolean {
        if (state == State.ENDED) return false
        stop(Why.DONE)
        return true
    }

    private fun current(turn: Int) = state == State.LISTENING && open && turn == this.turn

    private fun idle(now: Long): Step {
        state = State.LISTENING
        standby = true
        quietSince = now
        return Step.Idle
    }

    private fun stops(words: String) = words.lowercase().trim(*PUNCTUATION) in STOP

    /** What follows the wake word: by the looser [WOKEN] when the phone heard it said. */
    private fun withoutWake(said: String) =
        afterWake(said) ?: if (named) WOKEN.find(said)?.let { said.substring(it.range.last + 1).trim() } else null

    private fun standbyOver(now: Long) = standby && now - standbySince >= STANDBY_MS

    private fun listen(now: Long, standby: Boolean = false): Step {
        state = State.LISTENING
        this.standby = standby
        quietSince = now
        failures = 0
        return openMicrophone(now)
    }

    private fun openMicrophone(now: Long): Step {
        open = true
        openedAt = now
        return Step.Listen(++turn)
    }

    private fun pause(): Step {
        open = false
        tapped = false
        state = State.PAUSED
        return Step.Pause
    }

    private fun stop(why: Why): Step {
        open = false
        standby = false
        state = State.ENDED
        return Step.Stop(why)
    }

    /** A recognizer's own beep is not music, and the gap between two songs is not silence. */
    private fun followMusic(now: Long, playing: Boolean) {
        if (playing == music) { musicSince = null; return }
        val since = musicSince ?: now.also { musicSince = it }
        if (now - since < if (playing) MUSIC_ON_MS else MUSIC_OFF_MS) return
        music = playing
        musicSince = null
    }

    companion object {
        // Not \W or \b: they may count only ASCII as a word, and a Devanagari or Kannada vowel sign is part of one.
        private const val WORD = "\\p{L}\\p{M}\\p{N}"
        // How the recogniser may spell the name. A greeting is required, so talk about a Danny is left alone.
        private val WAKE = Regex(
            "^[^$WORD]*(?:hey|hi|okay|ok|हे|हाय|ओके|ಹೇ|ಹಾಯ್|ಓಕೆ)[^$WORD]+" +
                "(?:dani|danny|dany|danni|denny|daniel|dash|दानी|डैनी|डेनी|ದಾನಿ|ಡ್ಯಾನಿ)(?![$WORD])[^$WORD]*",
            RegexOption.IGNORE_CASE,
        )
        /**
         * How the wake word was really written down once the phone's own detector had heard it: other spellings, a lost
         * "hey", or a few words from just before it, since the sound is sent from 1.5 s earlier.
         */
        private const val NAMES = "dani|danny|dany|donny|dhani|daani|dhanni|दानी|डैनी|डेनी|डानी|धानी|ज्ञानी|ದಾನಿ|ಡ್ಯಾನಿ|ಡಾನಿ|ಡೇನಿ"
        private val WOKEN = Regex("^[^$WORD]*(?:(?:[$WORD]+[^$WORD]+){0,3}(?:hey|hi|he|hay|हे|ए|ಹೇ)[^$WORD]+(?:$NAMES|rani)|$NAMES)(?![$WORD])[^$WORD]*",
            RegexOption.IGNORE_CASE)
        private val CALL = Regex("(?<![$WORD])(?:hey|hi|okay|ok|he|हे|ಹೇ)[^$WORD]+(?:$NAMES)(?![$WORD])", RegexOption.IGNORE_CASE)
        /** Whether Dash is called by name anywhere in [text]. */
        fun calls(text: String) = CALL.containsMatchIn(text)

        const val CARRY_ON = "Carry on."
        private val STOP = setOf("stop", "cancel", "stop it", "wait", "enough", "ruk", "ruk jao", "bas",
            "रुको", "रहने दो", "बस", "ನಿಲ್ಲಿಸು", "ಸಾಕು", "ನಿಲ್ಲು")
        private val PUNCTUATION = charArrayOf(' ', '.', ',', '!', '?', '।', '॥')

        /** What followed the wake word, or null when [said] does not start with it. */
        fun afterWake(said: String): String? = WAKE.find(said)?.let { said.substring(it.range.last + 1).trim() }

        const val SILENCE_MS = 120_000L
        const val STANDBY_MS = 30 * 60_000L
        const val MAX_FAILURES = 5
        private const val BACKOFF_MS = 500L
        private const val MIN_LISTEN_MS = 1_000L
        private const val MUSIC_ON_MS = 1_000L
        private const val MUSIC_OFF_MS = 2_000L
    }
}
