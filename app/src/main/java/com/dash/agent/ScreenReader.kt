package com.dash.agent

import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Rect
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import com.dash.agent.safety.Place
import com.dash.agent.safety.ScreenInfo
import com.dash.control.DashEditor
import com.dash.control.DashWindows

/**
 * Reads [ScreenInfo] for the safety checks from the accessibility tree, on the phone. Bounded so
 * a huge tree cannot stall a step. Any failure returns [ScreenInfo.UNREADABLE] (fail closed).
 */
internal object ScreenReader {
    // Past this, the screen counts as unreadable and taps are refused (fail closed).
    private const val MAX_NODES = 1500
    private const val MAX_TEXT = 200
    private const val MAX_ELEMENTS = 150
    private const val ROLE = "AccessibilityNodeInfo.roleDescription"

    /** One reading of the screen: what the safety checks need, and what can be touched. */
    class Seen(val info: ScreenInfo, val elements: List<Element>, private val nodes: List<AccessibilityNodeInfo> = emptyList()) {
        fun node(element: Element) = elements.indexOfFirst { it === element }.let(nodes::getOrNull)
    }
    /** The element under a tap. */
    data class Touched(val label: String?, val place: Place)

    fun locked(ax: DashWindows) =
        ax.getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(PowerManager::class.java)!!.isInteractive

    fun read(ax: DashWindows): ScreenInfo = look(ax, null).info

    /** Also lists what can be touched when given the [screen] bounds. */
    fun look(ax: DashWindows, screen: Rect?): Seen = try {
        val locked = locked(ax)
        val root = root(ax)
        if (root == null) Seen(ScreenInfo.UNREADABLE.copy(locked = locked), emptyList())
        else {
            val home = if (screen != null) home(ax) else null
            val elements = ArrayList<Element>()
            val nodes = ArrayList<AccessibilityNodeInfo>()
            val texts = ArrayList<String>()
            var secretVisible = false
            val pending = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            var seen = 0
            while (pending.isNotEmpty() && seen++ < MAX_NODES) {
                val node = pending.removeFirst()
                if (!node.isVisibleToUser) continue
                node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts += it.take(MAX_TEXT) }
                node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts += it.take(MAX_TEXT) }
                node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts += it.take(MAX_TEXT) }
                if (secret(node)) secretVisible = true
                if (screen != null && elements.size < MAX_ELEMENTS && touchable(node))
                    element(node, screen, home)?.let { elements += it; nodes += node }
                for (i in 0 until node.childCount) node.getChild(i)?.let(pending::addLast)
            }
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            Seen(ScreenInfo(
                pkg = root.packageName?.toString(),
                texts = texts,
                focusedSecret = focused != null && secret(focused),
                secretVisible = secretVisible,
                locked = locked,
                // A truncated tree may hide a payment prompt: only a complete read counts as readable.
                readable = pending.isEmpty(),
            ), elements, nodes)
        }
    } catch (e: Exception) {
        Seen(ScreenInfo.UNREADABLE, emptyList())
    }

    // Fetching nodes in batches keeps a busy screen quick to read.
    private fun root(ax: DashWindows) = ax.windows.firstOrNull { it.isFocused }
        ?.getRoot(AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_BREADTH_FIRST)

    private fun home(ax: DashWindows): String? = ax.packageManager
        .resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName

    private fun touchable(node: AccessibilityNodeInfo) =
        node.isClickable || node.isLongClickable || node.isEditable || node.isCheckable

    private fun place(node: AccessibilityNodeInfo, home: String?) = when {
        node.isEditable -> Place.FIELD
        node.packageName?.toString() == home && home != null -> Place.OPENER
        node.extras?.getCharSequence(ROLE)?.toString().equals("tab", ignoreCase = true) -> Place.OPENER
        else -> Place.BUTTON
    }

    private fun element(node: AccessibilityNodeInfo, screen: Rect, home: String?): Element? {
        val label = own(node) ?: node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TEXT)
            ?: descendants(node) ?: return null
        val at = Rect().also(node::getBoundsInScreen)
        if (!at.intersect(screen)) return null
        fun across(px: Int) = (px - screen.left) * 1000 / screen.width()
        fun down(py: Int) = (py - screen.top) * 1000 / screen.height()
        return Element(label, across(at.left), down(at.top), across(at.right), down(at.bottom), place(node, home), state(node), node.isClickable && node.isEnabled)
    }

    /** A settings row often holds the switch rather than being one. */
    private fun state(node: AccessibilityNodeInfo): Boolean? {
        val pending = ArrayDeque<AccessibilityNodeInfo>().apply { add(node) }
        var seen = 0
        while (pending.isNotEmpty() && seen++ < 12) {
            val next = pending.removeFirst()
            if (next.isCheckable) return next.isChecked
            for (i in 0 until next.childCount) next.getChild(i)?.let(pending::addLast)
        }
        return null
    }

    /**
     * The element under a tap at ([x], [y]) in 0..1000 coordinates. Its label is the text of the
     * nearest clickable ancestor of the deepest node there, or its descendants' text. Null when
     * there is none (an unlabelled icon).
     */
    fun touchedAt(ax: DashWindows, screen: Rect, x: Int, y: Int): Touched? = try {
        val px = screen.left + x * screen.width() / 1000
        val py = screen.top + y * screen.height() / 1000
        val root = root(ax)
        if (root == null) null else {
            val path = mutableListOf(root)
            val bounds = Rect()
            var descending = true
            while (descending && path.size < 64) {
                descending = false
                val node = path.last()
                for (i in node.childCount - 1 downTo 0) { // later children draw on top
                    val child = node.getChild(i) ?: continue
                    child.getBoundsInScreen(bounds)
                    if (child.isVisibleToUser && bounds.contains(px, py)) { path += child; descending = true; break }
                }
            }
            val target = path.lastOrNull { it.isClickable || it.isLongClickable } ?: path.last()
            Touched(own(target) ?: descendants(target), place(target, home(ax)))
        }
    } catch (e: Exception) { null }

    private fun secret(node: AccessibilityNodeInfo) = node.isPassword || DashEditor.sensitive(node.inputType)

    private fun own(node: AccessibilityNodeInfo) =
        (node.text ?: node.contentDescription)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TEXT)

    private fun descendants(node: AccessibilityNodeInfo): String? {
        val found = mutableListOf<String>()
        val pending = ArrayDeque<AccessibilityNodeInfo>().apply { add(node) }
        var seen = 0
        while (pending.isNotEmpty() && seen++ < 30 && found.size < 3) {
            val next = pending.removeFirst()
            if (next !== node) own(next)?.let { found += it }
            for (i in 0 until next.childCount) next.getChild(i)?.let(pending::addLast)
        }
        return found.joinToString(" ").takeIf { it.isNotEmpty() }
    }
}
