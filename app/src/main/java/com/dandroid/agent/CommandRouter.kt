package com.dandroid.agent

/**
 * plan2 P2: simple system commands are handled by fixed phrases, never by a model. Matching is
 * exact after removing polite filler, so "lock icon" or "unlock" never match "lock".
 */
object CommandRouter {
    enum class Command { LOCK, HOME, BACK, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, VOLUME_UP, VOLUME_DOWN }

    private val filler = setOf(
        "please", "pls", "plz", "can", "could", "would", "you", "hey", "hi", "dandroid", "now", "the", "my",
        "for", "me", "just", "kindly", "jaldi", "zara", "do", "de", "dijiye", "karo", "kar", "kardo", "karna",
        "करो", "कर", "दो", "करें", "दीजिए", "मेरा",
    )

    private val phrases: Map<String, Command> = buildMap {
        fun add(command: Command, vararg texts: String) = texts.forEach { put(it, command) }
        add(Command.LOCK, "lock phone", "lock screen", "lock", "lock device", "turn off screen", "screen off",
            "phone lock", "lock it", "फोन लॉक", "लॉक")
        add(Command.HOME, "go home", "home", "home screen", "go to home screen", "go to home", "home jao",
            "home pe jao", "home par jao")
        add(Command.BACK, "go back", "back", "back jao", "peeche jao", "piche jao", "wapas jao")
        add(Command.RECENTS, "recents", "recent apps", "show recent apps", "open recents", "open recent apps")
        add(Command.NOTIFICATIONS, "notifications", "open notifications", "show notifications")
        add(Command.QUICK_SETTINGS, "quick settings", "open quick settings")
        add(Command.VOLUME_UP, "volume up", "increase volume", "turn up volume", "turn volume up", "louder",
            "volume badhao", "awaaz badhao", "aawaz badhao", "volume tez")
        add(Command.VOLUME_DOWN, "volume down", "decrease volume", "turn down volume", "turn volume down",
            "quieter", "volume kam", "awaaz kam", "aawaz kam", "volume dheere")
    }

    fun match(task: String): Command? {
        val words = task.lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() && it !in filler }
        return phrases[words.joinToString(" ")]
    }
}
