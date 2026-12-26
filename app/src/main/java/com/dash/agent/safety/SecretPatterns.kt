package com.dash.agent.safety

/**
 * Recognises secrets in free text: card numbers (with a Luhn check), PIN/OTP/password
 * disclosures, and known vault values. Used to keep secrets out of typed text and cloud calls.
 */
object SecretPatterns {
    private val cardCandidate = Regex("(?<!\\d)(?:\\d[ -]?){12,18}\\d(?!\\d)")
    // "pin is 4821", "OTP: 482193", "password = hunter2", "mera pin 4821 hai"
    private val disclosure = Regex(
        "\\b(pin|upi pin|atm pin|mpin|otp|cvv|cvc|passcode|password|pass code|verification code)\\b" +
            "\\s*(?:is|was|:|=|hai|h|number)?\\s*[\"']?([A-Za-z0-9@#\$%^&*!_.-]{3,})",
        RegexOption.IGNORE_CASE,
    )

    // On a screen "Password" is often just a title, so the value must have a digit or follow ":" or "=".
    private val shown = Regex(
        "\\b(pin|mpin|otp|cvv|cvc|passcode|password|pass code|verification code)\\b" +
            "(?:\\s*[:=]\\s*|\\s*(?:is|was|hai|h|number)?\\s*[\"']?(?=[A-Za-z@#\$%^&*!_.-]*\\d))[\"']?[A-Za-z0-9@#\$%^&*!_.-]{3,}",
        RegexOption.IGNORE_CASE,
    )

    // "मेरा पिन 4821 है", "ನನ್ನ ಪಿನ್ 4821". No \b, which may not see these scripts, and "पिन कोड" is a postcode.
    private val native = Regex(
        "(?<![\\p{L}\\p{M}])(?:पिन|ओटीपी|सीवीवी|पासवर्ड|ಪಿನ್|ಒಟಿಪಿ|ಸಿವಿವಿ|ಪಾಸ್\u200C?ವರ್ಡ್)" +
            "(?:\\s*(?:नंबर|है|ಸಂಖ್ಯೆ|[:=-]))*\\s*\\p{Nd}{3,}",
    )

    /** True when screen text shows a secret, not just the word for one. */
    fun shownOnScreen(text: String): Boolean =
        hasCardNumber(text) || shown.containsMatchIn(text) || native.containsMatchIn(text)

    fun hasCardNumber(text: String): Boolean =
        cardCandidate.findAll(text).any { luhn(it.value.filter(Char::isDigit)) }

    fun hasDisclosure(text: String): Boolean = disclosure.containsMatchIn(text) || native.containsMatchIn(text)

    /** True when [text] contains any secret, including any of [known] (e.g. vault values). */
    fun containsSecret(text: String, known: Collection<String> = emptyList()): Boolean =
        hasCardNumber(text) || hasDisclosure(text) || known.any { it.length >= 3 && text.contains(it) }

    internal fun luhn(digits: String): Boolean {
        if (digits.length !in 13..19) return false
        var sum = 0
        digits.reversed().forEachIndexed { i, c ->
            var d = c - '0'
            if (i % 2 == 1) { d *= 2; if (d > 9) d -= 9 }
            sum += d
        }
        return sum % 10 == 0
    }
}
