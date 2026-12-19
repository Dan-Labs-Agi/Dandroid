package com.dandroid.agent.safety

/**
 * What the safety checks know about the current screen, read on the phone from the
 * accessibility tree. Never built from a model's output.
 *
 * @param pkg foreground app, or null when it could not be read (treated as unsure).
 * @param texts visible text and content descriptions, bounded.
 * @param focusedSecret the focused input is a password or numeric-password field.
 * @param secretVisible any password or numeric-password field is on screen.
 * @param readable false when the tree could not be read at all (fail closed).
 */
data class ScreenInfo(
    val pkg: String?,
    val texts: List<String>,
    val focusedSecret: Boolean = false,
    val secretVisible: Boolean = focusedSecret,
    val locked: Boolean = false,
    val readable: Boolean = true,
) {
    val joined: String by lazy { texts.joinToString("\n") }

    companion object {
        val UNREADABLE = ScreenInfo(null, emptyList(), readable = false)
    }
}
