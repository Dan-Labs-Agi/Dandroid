package com.dandroid.agent.safety

/**
 * Data, not logic: the lists the safety checks read. Edit here, never in the checks.
 * Matching is case-insensitive on whole words (see [Words]).
 */
object SafetyLists {
    /**
     * Payment and UPI apps the agent never operates (plan2 P4). Package names are from memory:
     * verify each on a real phone with `adb shell pm list packages` and extend for banking apps.
     */
    val paymentPackages = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay (India)
        "com.phonepe.app",                        // PhonePe
        "net.one97.paytm",                        // Paytm
        "in.org.npci.upiapp",                     // BHIM
        "com.google.android.apps.walletnfcrel",   // Google Wallet
    )

    /** Screen text that means "this is a payment or secret-entry screen" (P4, P5). */
    val paymentScreenPhrases = listOf(
        "upi pin", "enter pin", "enter your pin", "enter upi pin", "atm pin", "mpin", "cvv", "cvc",
        "confirm payment", "payment of", "pay securely", "card number", "expiry date",
        "भुगतान", "यूपीआई पिन",
    )

    /** Screen text that marks a screen as holding secrets (P5). Payment phrases count too. */
    val secretScreenPhrases = listOf(
        "otp", "one time password", "one-time password", "verification code", "password", "passcode",
        "pin", "security code", "recovery phrase", "seed phrase", "private key",
    )

    /** Tapping these is never done by the agent, in any mode: the user finishes it (P4). */
    val paymentVerbs = listOf(
        "pay", "pay now", "proceed to pay", "make payment", "confirm payment", "send money",
        "transfer", "transfer money", "add money", "withdraw",
        "bhugtan", "bhugtaan", "paise bhejo", "भुगतान", "पैसे भेजें",
    )

    /**
     * Tapping these needs the user's explicit OK (P6). English plus a starter set of Hindi and
     * Hinglish words: plan2 §6 lists this as needing a native-speaker review.
     */
    val riskyVerbs = listOf(
        "send", "post", "share", "publish", "reply all", "forward", "delete", "remove", "erase", "clear data",
        "factory reset", "reset", "install", "uninstall", "buy", "buy now", "order now", "place order", "purchase",
        "subscribe", "submit", "confirm", "sign out", "log out", "logout", "block", "report", "call",
        "bhejo", "bhejein", "bhej do", "hatao", "hata do", "mitao", "delete karo", "kharido", "order karo",
        "भेजें", "भेजो", "हटाएं", "मिटाएं", "खरीदें", "पुष्टि करें", "इंस्टॉल करें",
    )
}
