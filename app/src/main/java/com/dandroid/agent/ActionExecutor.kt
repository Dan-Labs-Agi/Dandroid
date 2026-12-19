package com.dandroid.agent

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import com.dandroid.agent.vault.Placeholders
import com.dandroid.agent.vault.VaultFill
import com.dandroid.skydive.SkydiveEditor
import com.dandroid.skydive.SkydiveGesture
import com.dandroid.skydive.SkydiveWindows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Runs Sico's actions through the accessibility service. Every action first passes
 * [SkydiveWindows.target], which refuses the lock screen, password fields, permission
 * and installer dialogs, and Dandroid's own windows.
 */
internal class ActionExecutor(
    private val ax: SkydiveWindows, private val gesture: SkydiveGesture, private val screen: Rect,
) {
    private companion object { const val SCALE = 1000 }

    suspend fun execute(action: Action): Boolean = withContext(Dispatchers.Main) {
        if (action == Action.Wait) return@withContext true.also { delay(1000) }
        if (action == Action.Home) return@withContext ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        // plan2 P9: vault placeholders bypass target(), which refuses password fields; VaultFill
        // runs its own checks (app binding, unlock window, lock screen, own window).
        if (action is Action.InputText) Placeholders.whole(action.text)?.let { return@withContext VaultFill.fill(ax, it) }
        val target = runCatching { ax.target() }.getOrNull() ?: return@withContext false
        when (action) {
            is Action.Click -> tap(action.x, action.y)
            is Action.LongPress -> tap(action.x, action.y, long = true)
            is Action.DoubleTap -> tap(action.x, action.y) && tap(action.x, action.y)
            is Action.Drag -> drag(action.x1, action.y1, action.x2, action.y2)
            is Action.Scroll -> {
                // Match Sico's harness: swipe from the centre, 40% of the width vertically, 20% sideways.
                val dy = (400L * screen.width() / screen.height()).toInt()
                when (action.direction) {
                    Action.Direction.DOWN -> drag(500, 500, 500, 500 - dy)
                    Action.Direction.UP -> drag(500, 500, 500, 500 + dy)
                    Action.Direction.LEFT -> drag(500, 500, 300, 500)
                    Action.Direction.RIGHT -> drag(500, 500, 700, 500)
                }
            }
            is Action.InputText -> SkydiveEditor.apply(ax, target, JSONObject(), action.text)
            Action.Enter -> SkydiveEditor.apply(ax, target, JSONObject().put("key", "enter"), null)
            Action.Back -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            else -> false
        }
    }

    private suspend fun tap(x: Int, y: Int, long: Boolean = false): Boolean {
        val params = JSONObject().put("x", x).put("y", y)
        if (long) params.put("mouse_button", "right")
        return gesture("click", params)
    }

    private suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int) = gesture("drag",
        JSONObject().put("from_x", x1).put("from_y", y1).put("to_x", x2).put("to_y", y2))

    private suspend fun gesture(method: String, params: JSONObject) = suspendCancellableCoroutine { done ->
        gesture.apply(method, params, SCALE, SCALE) { ok -> if (done.isActive) done.resume(ok) }
    }
}
