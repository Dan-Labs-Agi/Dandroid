package com.dash.control

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.widget.*
import com.dash.R
import org.json.JSONObject
import kotlin.math.roundToInt

/** Only a status pill with something to tap intercepts user touches; the cursor, ink and messages never do. */
internal class DashOverlays(private val ax: DashWindows, announcementMs: Long) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(w, h, TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    private val banner = DashAnnouncement(ax, announcementMs)
    private val ink = DashInk(ax)
    private val pointer = DashPointer(ax)
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(banner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { setMargins(dp(16), topInset + dp(8), dp(16), dp(48)) })
    }
    private val layerParams = layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON)
    private var status: TextView? = null
    init {
        pointer.connecting()
        wm.addView(layer, layerParams)
    }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String) = banner.show(value).also { if (it) pointer.dismissGreeting() }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            banner.dismiss()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) {
        pointer.point(x, y, press, travelMs)
    }

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
        banner.dismiss()
    }

    /**
     * Keeps [message] on screen until the next call. With [tap] the pill can be touched, and the screen may
     * turn off as usual. Without it the pill lets touches through, so it can never catch one of Dash's own.
     */
    fun status(message: String, tap: (() -> Unit)?) {
        if (layer.parent == null) return
        val params = layout(WRAP_CONTENT, WRAP_CONTENT, if (tap == null) FLAG_NOT_TOUCHABLE else 0).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInset + dp(6)
            title = "Dash status"
        }
        val shown = status
        val view = shown ?: pill().also {
            it.maxLines = 1
            it.ellipsize = TextUtils.TruncateAt.START // the newest words are last
            status = it
            // Messages go below the pill.
            banner.layoutParams = (banner.layoutParams as FrameLayout.LayoutParams).apply { topMargin = topInset + dp(62) }
        }
        view.maxWidth = wm.maximumWindowMetrics.bounds.width() - dp(32)
        view.text = message
        view.minimumHeight = dp(if (tap == null) 36 else 48)
        view.setOnClickListener(tap?.let { { _: View -> it() } })
        view.isClickable = tap != null
        // While listening, a screen reader would speak into the open microphone.
        view.accessibilityLiveRegion =
            if (tap == null) View.ACCESSIBILITY_LIVE_REGION_NONE else View.ACCESSIBILITY_LIVE_REGION_POLITE
        if (shown == null) wm.addView(view, params) else wm.updateViewLayout(view, params)
        val flags = if (tap == null) layerParams.flags or FLAG_KEEP_SCREEN_ON else layerParams.flags and FLAG_KEEP_SCREEN_ON.inv()
        if (flags != layerParams.flags) {
            layerParams.flags = flags
            wm.updateViewLayout(layer, layerParams)
        }
    }

    private fun pill() = TextView(ax).apply {
        val icon = ax.getDrawable(R.drawable.cursor)!!.apply { setBounds(0, 0, dp(18), dp(18)) }
        background = GradientDrawable().apply {
            setColor(0xff101014.toInt())
            cornerRadius = dp(32).toFloat()
            setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
        }
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(Color.WHITE)
        includeFontPadding = false
        gravity = Gravity.CENTER
        setCompoundDrawables(icon, null, null, null)
        compoundDrawablePadding = dp(7)
        setPadding(dp(17), dp(8), dp(17), dp(8))
        minimumHeight = dp(36)
    }

    fun showEndPill(message: String): Boolean {
        if (DashWindows.instance !== ax || layer.parent == null ||
            ax.getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(android.os.PowerManager::class.java)!!.isInteractive) return false
        close()
        val notice = pill().apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            text = message
        }
        wm.addView(notice, layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInset + dp(6)
            title = "Dash session end"
        })
        ax.keepEndPill(notice, 5_000L)
        return true
    }

    override fun close() {
        targetChanged(false)
        status?.let { if (it.parent != null) wm.removeViewImmediate(it) }
        status = null
        if (layer.parent != null) wm.removeViewImmediate(layer)
    }
}
