package com.dandroid.agent.safety

/**
 * plan2 P4: payments are a hard stop. The agent may navigate up to a payment screen, never
 * through it. Detection is local: foreground package plus accessibility text.
 */
object PaymentGuard {
    /** Why this screen is a payment context, or null if it is not. */
    fun reason(screen: ScreenInfo): String? {
        if (screen.pkg != null && screen.pkg in SafetyLists.paymentPackages) return "a payment app is open"
        Words.firstMatch(screen.joined, SafetyLists.paymentScreenPhrases)?.let { return "the screen asks for \"$it\"" }
        if (SecretPatterns.hasCardNumber(screen.joined)) return "a card number is on screen"
        return null
    }
}
