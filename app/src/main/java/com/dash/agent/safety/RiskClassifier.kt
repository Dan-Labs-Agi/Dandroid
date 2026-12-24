package com.dash.agent.safety

/** What kind of thing a tap lands on, read from the phone and never from a model. */
enum class Place {
    BUTTON,
    /** An app icon on the home screen, or a tab. Tapping it only opens something. */
    OPENER,
    /** A text field. Tapping it only moves the cursor. */
    FIELD,
}

/**
 * plan2 P6: offline replacement for a cloud "risky" flag. Classifies a tap from the label of
 * the element under it (from the accessibility tree) and the model's own one-line summary.
 */
object RiskClassifier {
    enum class Level { NONE, CONFIRM, PAYMENT }
    data class Risk(val level: Level, val word: String? = null)

    /** Up to this many words, a label reads as a button. Longer ones are usually a post or a message. */
    private const val BUTTON_WORDS = 8
    private const val SHORT_WORDS = 3

    /**
     * [label] is the text of the tapped element and its clickable ancestor, or null when it has
     * none (an unlabelled icon). Then only the summary decides: treating every unlabelled icon as
     * risky would ask the user on nearly every step, so this is a deliberate relaxation of plan2 P6.
     */
    fun classify(label: String?, summary: String, place: Place = Place.BUTTON): Risk {
        val name = label?.takeIf { it.isNotBlank() }
        val paying = name?.let { Words.firstMatch(command(it), SafetyLists.paymentVerbs) }
            ?: Words.firstMatch(summary, SafetyLists.paymentVerbs)
        if (paying != null) return Risk(Level.PAYMENT, paying)
        val word = when {
            place == Place.FIELD -> null
            name == null -> doing(summary)
            place == Place.OPENER -> Words.firstMatch(name, SafetyLists.removalVerbs)
            else -> pressing(name) ?: purpose(summary)
        }
        return if (word == null) Risk(Level.NONE) else Risk(Level.CONFIRM, word)
    }

    /** The part of a label that can be a command: all of a button's text, only the start of a long one. */
    private fun command(label: String): String {
        val words = Words.tokens(label)
        return (if (words.size <= BUTTON_WORDS) words else words.take(SHORT_WORDS)).joinToString(" ")
    }

    private fun pressing(label: String): String? {
        Words.firstMatch(command(label), SafetyLists.riskyVerbs)?.let { return it }
        val words = Words.tokens(label)
        // "Post" and "Yes, post" are commands. "Anna liked your post about hiring" is not.
        return ambiguous(if (words.size <= SHORT_WORDS) words else words.take(1), words)
    }

    /** A summary is a sentence about one step, so a verb anywhere in it counts. */
    private fun doing(summary: String): String? {
        val words = Words.tokens(summary)
        return Words.firstMatch(summary, SafetyLists.riskyVerbs) ?: ambiguous(words, words)
    }

    /** The label names the button, so a summary that only opens something later acted on adds no risk. */
    private fun purpose(summary: String): String? {
        val words = Words.tokens(summary)
        if (words.firstOrNull() !in SafetyLists.openingVerbs) return doing(summary)
        // Tapping a name in a call list can dial at once, so calls always ask.
        return ambiguous(words, words, setOf("call"))
    }

    /** [part] is the start of [all]. Skips nouns: "a post", "the call", "call history". */
    private fun ambiguous(part: List<String>, all: List<String>, verbs: Set<String> = SafetyLists.ambiguousVerbs) =
        part.indices.firstOrNull { i -> part[i] in verbs && all.getOrNull(i - 1) !in SafetyLists.articles &&
            all.getOrNull(i + 1) !in SafetyLists.nounEndings
    }?.let { part[it] }
}
