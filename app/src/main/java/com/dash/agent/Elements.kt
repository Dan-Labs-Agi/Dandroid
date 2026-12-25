package com.dash.agent

import com.dash.agent.safety.Place
import com.dash.agent.safety.Words

/** Something on screen that can be touched. Edges are in 0..1000 coordinates, like every action. */
internal data class Element(
    val label: String, val left: Int, val top: Int, val right: Int, val bottom: Int,
    val place: Place = Place.BUTTON,
    /** For a switch or checkbox: whether it is on. */
    val on: Boolean? = null,
    /** Whether the app takes a press on it directly, without a finger on the screen. */
    val clickable: Boolean = true,
) {
    val x get() = (left + right) / 2
    val y get() = (top + bottom) / 2
    val area get() = (right - left) * (bottom - top)
    fun contains(x: Int, y: Int) = x in left..right && y in top..bottom
}

/** Finds the button a model named, so a tap lands on the real one and not on a guessed point. */
internal object Elements {
    private const val LISTED = 40
    private const val NAME = 48
    /** How far a button that only partly matches the name may be from where the model pointed. */
    private const val NEAR = 150

    /** A model may copy a whole line of the list instead of only the name. */
    private val listed = Regex("^\"(.*)\"(, (on|off))?( at \\d+,\\d+)?$|( \\((on|off)\\))$")
    private fun wanted(button: String): String {
        val line = listed.find(button.trim()) ?: return button
        return if (line.value.startsWith("\"")) line.groupValues[1] else button.trim().removeSuffix(line.value)
    }

    private fun name(text: String) = Words.tokens(text).joinToString(" ")

    fun named(all: List<Element>, button: String): Boolean {
        val wanted = name(wanted(button))
        return wanted.isNotEmpty() && all.any { matches(it, wanted) }
    }

    /** Long names are cut in the list, so the start of one counts as the whole. */
    private fun matches(element: Element, wanted: String) =
        name(element.label) == wanted || name(shorten(element.label)) == wanted

    /** Every button with exactly this name. A row that holds a checkbox of the same name counts once. */
    fun all(all: List<Element>, button: String): List<Element> {
        val wanted = name(wanted(button))
        if (wanted.isEmpty()) return emptyList()
        val same = all.filter { matches(it, wanted) }
        return same.filter { outer -> same.none { it !== outer && it.clickable && it.area < outer.area && outer.contains(it.x, it.y) } }
    }

    /**
     * Buttons that probably are [button], for a screen the model has not seen and had to guess names on:
     * "Search" also finds "Search, tab 2 of 4", and with [loose] "Search songs".
     */
    fun likely(all: List<Element>, button: String, loose: Boolean): List<Element> {
        all(all, button).ifEmpty { null }?.let { return it }
        val name = wanted(button)
        all(all.filter { ',' in it.label }.map { it.copy(label = it.label.substringBefore(',')) }, name)
            .ifEmpty { null }?.let { found -> return all.filter { e -> found.any { e.copy(label = it.label) == it } } }
        return if (loose) all.filter { Words.contains(it.label, name) } else emptyList()
    }

    /** The app called [name] among [apps], as label and package. Null when none or several could be meant. */
    fun app(apps: List<Pair<String, String>>, name: String): String? {
        val wanted = Words.tokens(name).let { if (it.size > 1 && it.last() == "app") it.dropLast(1) else it }.joinToString(" ")
        if (wanted.isEmpty()) return null
        fun only(found: List<Pair<String, String>>) = found.map { it.second }.distinct().singleOrNull()
        val same = apps.filter { name(it.first) == wanted }
        return if (same.isNotEmpty()) only(same) else only(apps.filter { Words.contains(it.first, wanted) })
    }

    /** The button called [button], nearest to ([x], [y]) when there are several. */
    fun find(all: List<Element>, button: String, x: Int, y: Int): Element? {
        val wanted = name(wanted(button))
        if (wanted.isEmpty()) return null
        fun distance(e: Element) = (e.x - x) * (e.x - x) + (e.y - y) * (e.y - y)
        return all.filter { matches(it, wanted) }.minByOrNull(::distance)
            ?: all.filter { Words.contains(it.label, wanted) && (it.contains(x, y) || distance(it) <= NEAR * NEAR) }
                .minByOrNull(::distance)
    }

    /** A point on [target] that no smaller button covers: its center if possible. */
    fun aim(all: List<Element>, target: Element, x: Int, y: Int): Pair<Int, Int> {
        fun free(px: Int, py: Int) = all.none { it !== target && it.area < target.area && it.contains(px, py) }
        val columns = listOf(target.x, (target.left + target.x) / 2, (target.x + target.right) / 2)
        val rows = listOf(target.y, (target.top + target.y) / 2, (target.y + target.bottom) / 2)
        for (py in rows) for (px in columns) if (free(px, py)) return px to py
        return if (target.contains(x, y)) x to y else target.x to target.y
    }

    /** What the model is told, from top to bottom: `"Bluetooth", on at 500,240`. */
    fun describe(all: List<Element>): List<String> = all.sortedWith(compareBy({ it.y }, { it.x })).take(LISTED).map {
        "\"${shorten(it.label)}\"" + (when (it.on) { true -> ", on"; false -> ", off"; null -> "" }) + " at ${it.x},${it.y}"
    }

    private fun shorten(label: String) = label.replace(Regex("\\s+"), " ").trim().take(NAME).trim()
}
