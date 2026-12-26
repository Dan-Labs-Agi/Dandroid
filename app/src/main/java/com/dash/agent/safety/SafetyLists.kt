package com.dash.agent.safety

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
        "money.super.payments",                   // super.money
        "com.nextbillion.groww",                  // Groww
        "com.sbi.lotusintouch",                   // YONO SBI
        "com.sbi.upi",                            // BHIM SBI Pay
        "com.snapwork.hdfc",                      // HDFC Bank
        "com.csam.icici.bank.imobile",            // iMobile ICICI
        "com.axis.mobile",                        // Axis Mobile
        "com.msf.kbank.mobile",                   // Kotak
        "com.mobikwik_new",                       // MobiKwik
        "com.freecharge.android",                 // Freecharge
        "com.dreamplug.androidapp",               // CRED
    )

    /** Screen text that means "this is a payment or secret-entry screen" (P4, P5). */
    val paymentScreenPhrases = listOf(
        "upi pin", "enter pin", "enter your pin", "enter upi pin", "atm pin", "mpin", "cvv", "cvc",
        "confirm payment", "payment of", "pay securely", "card number", "expiry date",
        "भुगतान", "यूपीआई पिन",
    )

    /**
     * Screen text that marks a screen as holding secrets (P5). Payment phrases count too, and so do
     * password fields and shown values ("PIN: 4821"), so "password" or "pin" alone ("Pin to profile",
     * "Password manager") does not hide a screen.
     */
    val secretScreenPhrases = listOf(
        "otp", "one time password", "one-time password", "verification code", "passcode",
        "enter password", "enter your password", "enter the password", "current password", "new password",
        "confirm password", "your password is", "your pin", "current pin", "new pin", "confirm pin",
        "security code", "recovery phrase", "seed phrase", "private key",
    )

    /** Tapping these is never done by the agent, in any mode: the user finishes it (P4). */
    val paymentVerbs = listOf(
        "pay", "pay now", "proceed to pay", "make payment", "confirm payment", "send money",
        "transfer", "transfer money", "add money", "withdraw",
        "bhugtan", "bhugtaan", "paise bhejo", "भुगतान", "पैसे भेजें",
    )

    /**
     * Tapping these needs the user's explicit OK (P6), wherever they are in a button's name. English plus a starter set of Hindi and
     * Hinglish words: plan2 §6 lists this as needing a native-speaker review.
     */
    val riskyVerbs = listOf(
        "send", "publish", "repost", "reply all", "delete", "remove", "erase", "clear data",
        "factory reset", "reset", "install", "uninstall", "buy", "buy now", "order now", "place order", "place your order",
        "purchase", "trash", "discard", "empty bin",
        "subscribe", "submit", "confirm", "sign out", "log out", "logout", "voice call", "video call", "audio call",
        "bhejo", "bhejein", "bhej do", "hatao", "hata do", "mitao", "delete karo", "kharido", "order karo",
        "भेजें", "भेजो", "हटाएं", "मिटाएं", "खरीदें", "पुष्टि करें", "इंस्टॉल करें",
    )

    /** These need the user's OK too, but are as often nouns, so [RiskClassifier] looks at the words around them. */
    val ambiguousVerbs = setOf("post", "share", "forward", "block", "report", "call")
    /** Before an ambiguous word, these make it a noun: "start a post". */
    val articles = setOf("a", "an", "the", "this", "that", "my", "your", "new", "missed")
    /** After an ambiguous word, these make it a noun: "call history". */
    val nounEndings = setOf("log", "logs", "history", "settings", "office", "impressions", "analytics", "details", "card")

    /** On an app icon or a tab, only these change anything. */
    val removalVerbs = listOf(
        "delete", "remove", "erase", "clear data", "factory reset", "install", "uninstall",
        "hatao", "hata do", "mitao", "delete karo", "हटाएं", "मिटाएं", "इंस्टॉल करें",
    )

    /** A summary that starts with one of these is about getting somewhere. */
    val openingVerbs = setOf("open", "opening", "go", "going", "view", "show", "see", "search", "find", "switch", "scroll", "focus")
}
