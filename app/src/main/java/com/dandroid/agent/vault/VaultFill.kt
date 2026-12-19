package com.dandroid.agent.vault

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.dandroid.agent.ScreenReader
import com.dandroid.skydive.SkydiveWindows
import java.nio.CharBuffer

/**
 * plan2 P9: the ONLY code path allowed to type into a password field. Fills `{{vault:id}}` into
 * the focused field when every check passes; the value is never returned, logged or stored.
 */
internal object VaultFill {
    private const val TAG = "DandroidVault"

    /** When the last fill happened (elapsedRealtime), for the cloud frame hold in CloudGate. */
    @Volatile var lastFillAt: Long? = null
        private set

    fun fill(ax: SkydiveWindows, id: String): Boolean {
        if (ScreenReader.locked(ax)) return refuse("phone is locked")
        val entry = Vault.entries(ax).firstOrNull { it.id == id } ?: return refuse("no such entry")
        val root = ax.windows.firstOrNull { it.isFocused }?.root ?: return refuse("no focused window")
        val pkg = root.packageName?.toString() ?: return refuse("unknown app")
        if (pkg == ax.packageName) return refuse("Dandroid's own window")
        if (pkg !in entry.apps) return refuse("entry not allowed in $pkg")
        val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return refuse("no focused field")
        if (!node.refresh() || !node.isEditable || !node.isEnabled || !node.isFocused) return refuse("field not editable")

        val value = try { Vault.reveal(ax, id) } catch (e: Vault.Locked) { null } ?: return refuse("vault is locked")
        return try {
            // No clipboard, no IME: one SET_TEXT straight into the node.
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, CharBuffer.wrap(value))
            })
            if (ok) lastFillAt = SystemClock.elapsedRealtime()
            Log.i(TAG, if (ok) "Filled ${entry.id} into $pkg" else "Fill of ${entry.id} rejected by $pkg")
            ok
        } finally {
            value.fill('\u0000') // best effort: Android copies the text into the target app
        }
    }

    private fun refuse(why: String): Boolean { Log.i(TAG, "Vault fill refused: $why"); return false }
}
