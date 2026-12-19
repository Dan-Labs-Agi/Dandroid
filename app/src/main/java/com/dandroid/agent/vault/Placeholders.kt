package com.dandroid.agent.vault

/**
 * `{{vault:<id>}}` placeholders (plan2 §3). Models only ever see and emit these; the value is
 * swapped in by [VaultFill] at the moment of typing and never travels back.
 */
object Placeholders {
    private val one = Regex("\\{\\{vault:([a-z0-9_]{1,32})\\}\\}")
    private val any = Regex("\\{\\{\\s*vault", RegexOption.IGNORE_CASE)

    fun of(id: String) = "{{vault:$id}}"

    /** The entry id when [text] is exactly one placeholder (surrounding spaces allowed), else null. */
    fun whole(text: String): String? = one.matchEntire(text.trim())?.groupValues?.get(1)

    /** True when [text] contains anything that looks like a placeholder, well-formed or not. */
    fun mentions(text: String): Boolean = any.containsMatchIn(text)

    /**
     * The note appended to Sico's task so it can choose a secret by label. Labels only, never
     * values. Empty when there is nothing usable.
     */
    fun hint(entries: List<Pair<String, String>>): String {
        if (entries.isEmpty()) return ""
        return "\n\nSaved secrets. Never type a password, PIN or code yourself. To fill one, use input_text " +
            "with exactly its placeholder and nothing else:\n" +
            entries.joinToString("\n") { (id, label) -> "- ${of(id)}: $label" }
    }

    /** Turns a user label into an id: lowercase letters, digits and underscores, max 32. */
    fun idFor(label: String): String =
        label.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(32).ifEmpty { "secret" }
}
