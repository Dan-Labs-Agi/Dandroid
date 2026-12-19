package com.dandroid.agent.safety

/**
 * plan2 P6: offline replacement for a cloud "risky" flag. Classifies a tap from the label of
 * the element under it (from the accessibility tree) and Sico's own one-line summary.
 */
object RiskClassifier {
    enum class Level { NONE, CONFIRM, PAYMENT }
    data class Risk(val level: Level, val word: String? = null)

    /**
     * [label] is the text of the tapped element and its clickable ancestor, or null when it has
     * none (an unlabelled icon). Then only the summary decides: treating every unlabelled icon as
     * risky would ask the user on nearly every step, so this is a deliberate relaxation of plan2 P6.
     */
    fun classify(label: String?, summary: String): Risk {
        for (text in listOfNotNull(label?.takeIf { it.isNotBlank() }, summary)) {
            Words.firstMatch(text, SafetyLists.paymentVerbs)?.let { return Risk(Level.PAYMENT, it) }
        }
        for (text in listOfNotNull(label?.takeIf { it.isNotBlank() }, summary)) {
            Words.firstMatch(text, SafetyLists.riskyVerbs)?.let { return Risk(Level.CONFIRM, it) }
        }
        return Risk(Level.NONE)
    }
}
