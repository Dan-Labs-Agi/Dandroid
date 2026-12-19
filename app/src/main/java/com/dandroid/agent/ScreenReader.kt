package com.dandroid.agent

import android.app.KeyguardManager
import android.graphics.Rect
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import com.dandroid.agent.safety.ScreenInfo
import com.dandroid.skydive.SkydiveEditor
import com.dandroid.skydive.SkydiveWindows

/**
 * Reads [ScreenInfo] for the safety checks from the accessibility tree, on the phone. Bounded so
 * a huge tree cannot stall a step. Any failure returns [ScreenInfo.UNREADABLE] (fail closed).
 */
internal object ScreenReader {
    // Past this, the screen counts as unreadable and taps are refused (fail closed).
    private const val MAX_NODES = 1500
    private const val MAX_TEXT = 200

    fun locked(ax: SkydiveWindows) =
        ax.getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(PowerManager::class.java)!!.isInteractive

    fun read(ax: SkydiveWindows): ScreenInfo = try {
        val locked = locked(ax)
        val root = ax.windows.firstOrNull { it.isFocused }?.root
        if (root == null) ScreenInfo.UNREADABLE.copy(locked = locked)
        else {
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
                for (i in 0 until node.childCount) node.getChild(i)?.let(pending::addLast)
            }
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ScreenInfo(
                pkg = root.packageName?.toString(),
                texts = texts,
                focusedSecret = focused != null && secret(focused),
                secretVisible = secretVisible,
                locked = locked,
                // A truncated tree may hide a payment prompt: only a complete read counts as readable.
                readable = pending.isEmpty(),
            )
        }
    } catch (e: Exception) {
        ScreenInfo.UNREADABLE
    }

    /**
     * The label of the element under a tap at ([x], [y]) in 0..1000 coordinates: the text of the
     * nearest clickable ancestor of the deepest node there, or its descendants' text. Null when
     * there is none (an unlabelled icon).
     */
    fun labelAt(ax: SkydiveWindows, screen: Rect, x: Int, y: Int): String? = try {
        val px = screen.left + x * screen.width() / 1000
        val py = screen.top + y * screen.height() / 1000
        val root = ax.windows.firstOrNull { it.isFocused }?.root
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
            own(target) ?: descendants(target)
        }
    } catch (e: Exception) { null }

    private fun secret(node: AccessibilityNodeInfo) = node.isPassword || SkydiveEditor.sensitive(node.inputType)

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
