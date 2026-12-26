package com.dash.control

import android.graphics.PixelFormat
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.widget.FrameLayout
import org.json.JSONObject

/** One full-screen layer that never catches a touch. Every message is in the bubble beside the mascot. */
internal class DashOverlays(private val ax: DashWindows, announcementMs: Long) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private val ink = DashInk(ax)
    private val drawing = DashDrawing(ax)
    private val pointer = DashPointer(ax, announcementMs)
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(drawing, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
    }
    private val layerParams = WindowManager.LayoutParams(MATCH_PARENT, MATCH_PARENT, TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON,
        PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    init {
        pointer.connecting()
        wm.addView(layer, layerParams)
    }

    fun connected(voice: Boolean) = pointer.connected(voice)

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String) = layer.isAttachedToWindow && pointer.announce(value)

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            pointer.hush()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun picture(value: JSONObject): Boolean = layer.isAttachedToWindow && drawing.show(value)

    /** Draws [value] over [place], in pixels of the display. */
    fun mark(value: JSONObject, place: android.graphics.RectF): Boolean = layer.isAttachedToWindow && drawing.show(value, place)

    /** The app scrolled, so what was drawn over it no longer lies where it should. */
    fun scrolled() = drawing.screenMoved()

    fun clearPicture() = drawing.clear()

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) {
        pointer.point(x, y, press, travelMs)
    }

    /** Retires ink and marks, which belong to one window. A picture on its card and what Dash is saying outlast the change. */
    fun targetChanged(available: Boolean) {
        ink.clear()
        drawing.screenMoved()
        pointer.targetChanged(available)
    }

    /**
     * Keeps [message] in the bubble until the next call. [tap] is what a paused session waits for. The bubble
     * can't be touched, so the session's notification offers it; here it only lets the screen turn off as usual.
     */
    fun status(message: String, tap: (() -> Unit)?) {
        if (layer.parent == null) return
        listening(tap == null)
        pointer.status(message)
    }

    /**
     * Keeps the screen on while Dash listens or works, and hides the layer from screen readers, which would
     * otherwise speak into the open microphone. When it does neither, they read the bubble's text as it changes.
     */
    private fun listening(on: Boolean) {
        layer.importantForAccessibility = if (on) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        val flags = if (on) layerParams.flags or FLAG_KEEP_SCREEN_ON else layerParams.flags and FLAG_KEEP_SCREEN_ON.inv()
        if (flags == layerParams.flags) return
        layerParams.flags = flags
        wm.updateViewLayout(layer, layerParams)
    }

    /** Leaves only the mascot, where it last was, saying [message]. The layer then outlives the session. */
    fun showEndPill(message: String): Boolean {
        if (DashWindows.instance !== ax || layer.parent == null ||
            ax.getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(android.os.PowerManager::class.java)!!.isInteractive) return false
        drawing.clear()
        listening(false)
        pointer.status(message)
        pointer.hush()
        targetChanged(false)
        ax.keepEndPill(layer, 5_000L)
        return true
    }

    override fun close() {
        targetChanged(false)
        drawing.clear()
        if (layer.parent != null) wm.removeViewImmediate(layer)
    }
}
