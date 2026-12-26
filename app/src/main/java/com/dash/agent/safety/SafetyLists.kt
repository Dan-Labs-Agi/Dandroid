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
    val knownPaymentPackages = setOf(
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

    /** What the checks read: [knownPaymentPackages], plus the owner's own payment apps once they are found. */
    @Volatile var paymentPackages: Set<String> = knownPaymentPackages

    /** Screen text that means "this is a payment or secret-entry screen" (P4, P5). */
    val paymentScreenPhrases = listOf(
        "upi pin", "enter pin", "enter your pin", "enter upi pin", "atm pin", "mpin", "cvv", "cvc",
        "confirm payment", "payment of", "pay securely", "card number", "expiry date",
        "भुगतान", "यूपीआई पिन", "पिन दर्ज करें", "पिन डालें", "कार्ड नंबर", "सीवीवी",
        "ಪಾವತಿ", "ಪಾವತಿಸಿ", "ಯುಪಿಐ ಪಿನ್", "ಪಿನ್ ನಮೂದಿಸಿ", "ಕಾರ್ಡ್ ಸಂಖ್ಯೆ", "ಸಿವಿವಿ",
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
        "ओटीपी", "सत्यापन कोड", "पासवर्ड दर्ज करें", "पासवर्ड डालें", "आपका पिन",
        // Kannada screens write "password" with or without a joiner inside it.
        "ಒಟಿಪಿ", "ಪರಿಶೀಲನಾ ಕೋಡ್", "ಪಾಸ್‌ವರ್ಡ್ ನಮೂದಿಸಿ", "ಪಾಸ್ವರ್ಡ್ ನಮೂದಿಸಿ", "ನಿಮ್ಮ ಪಿನ್",
    )

    /** Tapping these is never done by the agent, in any mode: the user finishes it (P4). */
    val paymentVerbs = listOf(
        "pay", "pay now", "proceed to pay", "make payment", "confirm payment", "send money",
        "transfer", "transfer money", "add money", "withdraw",
        "bhugtan", "bhugtaan", "paise bhejo", "भुगतान", "पैसे भेजें",
        "पैसे भेजो", "पैसे भेज दो", "पे करें", "पे करो", "पेमेंट करें", "पैसे ट्रांसफर करें", "पैसे निकालें", "पैसे जोड़ें",
        "ಪಾವತಿ", "ಪಾವತಿಸಿ", "ಪಾವತಿಸು", "ಪೇ ಮಾಡಿ", "ಹಣ ಕಳುಹಿಸಿ", "ಹಣ ಕಳಿಸಿ", "ಹಣ ಕಳಿಸು", "ಹಣ ವರ್ಗಾಯಿಸಿ", "ಹಣ ಸೇರಿಸಿ",
    )

    /** Spending money by another name: with a custom model, these too are always left to the owner. */
    val buyingVerbs = listOf("buy", "buy now", "order now", "place order", "place your order", "confirm order", "purchase",
        "kharido", "order karo", "खरीदें", "खरीदो", "खरीद लो", "ऑर्डर करें", "ऑर्डर करो",
        "ಖರೀದಿಸಿ", "ಖರೀದಿಸು", "ಖರೀದಿ ಮಾಡಿ", "ಆರ್ಡರ್ ಮಾಡಿ")

    /**
     * Tapping these needs the user's explicit OK (P6), wherever they are in a button's name. A custom model's request
     * is that OK when it asks for such a thing, so nothing is asked again: see CustomTask.unasked. English plus a starter set of Hindi and
     * Hinglish words: plan2 §6 lists this as needing a native-speaker review.
     */
    val riskyVerbs = listOf(
        "send", "publish", "repost", "reply all", "delete", "remove", "erase", "clear data",
        "factory reset", "reset", "install", "uninstall", "buy", "buy now", "order now", "place order", "place your order",
        "purchase", "trash", "discard", "empty bin",
        "subscribe", "submit", "confirm", "sign out", "log out", "logout", "voice call", "video call", "audio call",
        "bhejo", "bhejein", "bhej do", "hatao", "hata do", "mitao", "delete karo", "kharido", "order karo",
        "भेजें", "भेजो", "हटाएं", "मिटाएं", "खरीदें", "पुष्टि करें", "इंस्टॉल करें",
        "भेज दो", "भेजिए", "हटाएँ", "हटाओ", "हटा दो", "मिटाओ", "डिलीट करें", "डिलीट करो",
        "खरीदो", "खरीद लो", "ऑर्डर करें", "ऑर्डर करो",
        "ಕಳುಹಿಸಿ", "ಕಳುಹಿಸು", "ಕಳಿಸಿ", "ಕಳಿಸು", "ಅಳಿಸಿ", "ಅಳಿಸು", "ತೆಗೆದುಹಾಕಿ", "ಡಿಲೀಟ್ ಮಾಡಿ",
        "ಖರೀದಿಸಿ", "ಖರೀದಿಸು", "ಖರೀದಿ ಮಾಡಿ", "ಆರ್ಡರ್ ಮಾಡಿ", "ದೃಢೀಕರಿಸಿ",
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
        "हटाएँ", "हटाओ", "हटा दो", "मिटाओ", "डिलीट करें", "डिलीट करो",
        "ಅಳಿಸಿ", "ಅಳಿಸು", "ತೆಗೆದುಹಾಕಿ", "ಡಿಲೀಟ್ ಮಾಡಿ",
    )

    /** A summary that starts with one of these is about getting somewhere. */
    val openingVerbs = setOf("open", "opening", "go", "going", "view", "show", "see", "search", "find", "switch", "scroll", "focus")
}
