package com.dandroid.agent.safety

/** Whole-word, case-insensitive phrase matching shared by the safety checks. */
internal object Words {
    private val separators = Regex("[^\\p{L}\\p{M}\\p{N}]+")

    fun tokens(text: String): List<String> = text.lowercase().split(separators).filter { it.isNotEmpty() }

    /** True when [phrase] appears in [text] as consecutive whole words. */
    fun contains(text: String, phrase: String): Boolean {
        val words = tokens(text)
        val target = tokens(phrase)
        if (target.isEmpty() || words.size < target.size) return false
        return (0..words.size - target.size).any { i -> target.indices.all { words[i + it] == target[it] } }
    }

    fun firstMatch(text: String, phrases: Collection<String>): String? = phrases.firstOrNull { contains(text, it) }
}
