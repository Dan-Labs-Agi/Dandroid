package com.dash.control

/**
 * One thing said near the phone, from its first sound until Dash has dealt with it. All that is known of it is
 * here, so nothing about one utterance can be taken for another's. [began], [sound] and [endedAt] are set by the
 * audio thread, the rest on the main thread.
 */
internal class Said(@Volatile var began: Began) {
    enum class Began {
        /** The owner pressed Start, or had just called Dash by name. */
        CALLED,
        /** It opens with the wake word, as the phone's own detector heard it. */
        NAME,
        /** The wake word came in the middle of it. */
        WITHIN,
        /** Nobody called Dash: whether it was meant for Dash is for the orchestrator to judge. */
        OVERHEARD,
    }

    val sound = mutableListOf<ByteArray>()
    /** The two recognizers' versions, "" when one heard nothing or gave none. */
    var text: String? = null
    var other: String? = null
    var language: String? = null
    var trouble: String? = null
    /** Whether music was playing when it began: Dash holds it while listening. */
    var music = false
    /** Whether the owner was in conversation with Dash when it began. */
    var talking = false
    /** When its last sound was heard and when its words were known, in elapsedRealtime. */
    @Volatile var endedAt = 0L
    /** Nobody spoke in the time given for it. */
    @Volatile var silent = false
    var heardAt = 0L

    /** Somebody called Dash, as far as is known before the words are: what is running waits for them. */
    val called get() = began != Began.OVERHEARD
    val ready get() = text != null && other != null

    /** What Sarvam, or below Fish, made of it. Only the first answer counts. True when that was the last one missing. */
    fun first(words: String, language: String? = null, trouble: String? = null): Boolean {
        if (text != null) return false
        text = words
        this.language = language
        this.trouble = trouble
        return ready
    }

    fun second(words: String): Boolean {
        if (other != null) return false
        other = words
        return ready
    }

    /** Time is up. Only words said to Dash that nobody has written down yet are worth waiting longer for. */
    fun late(): Boolean {
        val last = second("")
        return (!called || other!!.isNotEmpty()) && first("") || last
    }

    /** [sure]: said to Dash for certain. [also]: the other recognizer's version, when it differs. */
    data class Meaning(val words: String, val also: String?, val sure: Boolean)

    /** The detector also wakes on words that only sound like the name, so what was written down has the last word. */
    fun meaning(): Meaning {
        val versions = listOf(text, other).map { it.orEmpty().trim() }.filter { it.isNotEmpty() }
        val commands = versions.map { said ->
            when (began) {
                Began.CALLED -> CustomSession.withoutWake(said) ?: said
                Began.NAME -> CustomSession.withoutWake(said) ?: CustomSession.afterCall(said)
                else -> CustomSession.afterCall(said)
            }
        }
        val best = commands.indexOfFirst { !it.isNullOrEmpty() }.takeIf { it >= 0 } ?: commands.indexOfFirst { it != null }
        val words = if (best >= 0) commands[best]!! else versions.firstOrNull().orEmpty()
        val rest = versions.indices.firstOrNull { it != maxOf(best, 0) }?.let { commands[it] ?: versions[it] }
        fun plain(said: String) = said.filter { it.isLetterOrDigit() || it.category in MARKS }.lowercase()
        return Meaning(words, rest?.takeIf { words.isNotEmpty() && plain(it).isNotEmpty() && plain(it) != plain(words) && CustomTask.allowed(it) },
            best >= 0 || began == Began.CALLED)
    }

    private companion object {
        /** A Devanagari or Kannada vowel sign is part of its word. */
        val MARKS = setOf(CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK)
    }
}

/**
 * Everything said that Dash has not dealt with, in the order it was said, whichever words come first. Whatever is
 * no longer in it does nothing any more, also when its judgement comes later. Main thread only.
 */
internal class Pending(private val all: MutableList<Said> = mutableListOf()) : List<Said> by all {
    /** When the owner and Dash last had to do with each other. For [TALK_MS] after it no wake word is needed. */
    var talkedAt = -TALK_MS

    fun talking(now: Long) = now - talkedAt < TALK_MS

    /** [talking]: the room is listened to without the wake word. False when [said] is nobody's business. */
    fun begin(said: Said, talking: Boolean): Boolean {
        if (said in all) return true
        if (!said.called && !talking) return false
        said.talking = talking
        return all.add(said)
    }

    /**
     * The words of [said] are known. True when they are "stop", which is obeyed at once and drops what was said before
     * it. With no request [running], "stop" over music is about the music, which is judged like anything else.
     */
    fun heard(said: Said, now: Long, running: Boolean): Boolean {
        said.heardAt = now
        val meaning = said.meaning()
        val stop = if (meaning.sure) CustomSession.stops(meaning.words) && (running || !said.music)
            // In conversation a plain "stop" needs no name either: stopping by mistake costs less than not stopping.
            else running && said.talking && !said.called && CustomSession.stopsUnnamed(meaning.words)
        if (!stop) return false
        talkedAt = now
        all.subList(0, all.indexOf(said) + 1).clear()
        return true
    }

    /** The next to judge: never one before what was said earlier. */
    fun next() = all.firstOrNull()?.takeIf { it.heardAt > 0 }

    /** What to do about [said], now that it was judged. Null: it was stopped. No judgement: only what was [sure]ly said to Dash is done. */
    fun verdict(said: Said, sure: Boolean, decision: Orchestrator.Decision?): Orchestrator.Kind? =
        if (said !in all) null else decision?.kind ?: if (sure) Orchestrator.Kind.DO else Orchestrator.Kind.IGNORE

    fun remove(said: Said) = all.remove(said)

    /** Volume-down: nothing said so far counts, and only the wake word is heard after it. */
    fun clear() {
        all.clear()
        talkedAt = -TALK_MS
    }

    companion object { const val TALK_MS = 60_000L }
}
