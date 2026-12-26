package com.dash.control

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.CharacterStyle
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * The mascot's one speech bubble. The resting text stays until it is replaced. A message covers it for its
 * reading time, and then the resting text returns, so neither needs a second place on the screen.
 * [onVisibility] runs after the bubble appears or disappears.
 */
internal class DashAnnouncement(context: Context, private val onVisibility: () -> Unit) : FrameLayout(context) {
    private val words = TextView(context).apply {
        maxLines = 4
        textSize = DashBubble.TEXT_SIZE
        typeface = DashBubble.typeface
        setTextColor(Color.WHITE)
        includeFontPadding = false
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val bubble = DashBubble(resources.displayMetrics.density, words.paint)
    private var resting: String? = null
    private var restingDots = false
    private var message: String? = null
    private var dots: ValueAnimator? = null
    private val expiry = Runnable { hush() }

    // Change only the paint of the existing glyphs. Their advances and baseline stay fixed.
    private class Dot : CharacterStyle() {
        var opacity = 255
        override fun updateDrawState(paint: TextPaint) { paint.alpha = opacity }
    }

    private fun showConnecting(value: String) {
        val text = SpannableString(value)
        val marks = List(3) { i ->
            val start = value.length - 3 + i
            Dot().also { text.setSpan(it, start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        words.text = text
        dots = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1050L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { animation ->
                marks.forEachIndexed { i, dot ->
                    val phase = animation.animatedFraction - i * 0.18
                    dot.opacity = (166 + 89 * cos(2 * PI * phase)).roundToInt()
                }
                words.invalidate()
            }
            start()
        }
    }

    init {
        visibility = INVISIBLE
        background = bubble
        words.setLineSpacing(bubble.lineGap.toFloat(), 1f)
        addView(words, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        bubble.fit(words.lineCount, height)
        // The newest words of a long resting text are last. A message is cut at its end instead.
        words.scrollTo(0, if (message == null) (words.layout.height - words.height).coerceAtLeast(0) else 0)
    }

    /** Limits the whole bubble to [width] pixels. */
    fun limit(width: Int) {
        val room = (width - 2 * bubble.side).coerceAtLeast(1)
        if (words.maxWidth != room) words.maxWidth = room
    }

    /** Points the tail at [y], measured from the top of the bubble. */
    fun aim(y: Float, right: Boolean) = bubble.aim(width, height, y, right)

    /** Shows [value] until the next call; null leaves nothing to rest on. [animateDots] moves its last three dots. */
    fun rest(value: String?, animateDots: Boolean = false) {
        if (value == resting && animateDots == restingDots) return
        resting = value
        restingDots = animateDots
        // News beats an old message: the owner's words show as they are spoken.
        if (message == null) render() else if (value != null) hush()
    }

    /** Shows [value] for [durationMs]. Replacing the message starts a fresh reading interval. */
    fun say(value: String, durationMs: Long): Boolean {
        if (value.isBlank() || value.length > 8192) return false
        message = value.trim()
        removeCallbacks(expiry)
        postDelayed(expiry, durationMs)
        render()
        return true
    }

    /** Ends the current message early. */
    fun hush() {
        if (message == null) return
        removeCallbacks(expiry)
        message = null
        render()
    }

    private fun render() {
        animate().cancel()
        dots?.cancel()
        dots = null
        val value = message ?: resting
        if (value == null) {
            animate().alpha(0f).setDuration(160).withEndAction {
                visibility = INVISIBLE
                words.text = null
                onVisibility()
            }.start()
            return
        }
        alpha = 1f
        words.ellipsize = if (message == null) null else TextUtils.TruncateAt.END
        if (message == null && restingDots && ValueAnimator.areAnimatorsEnabled()) showConnecting(value)
        else words.text = value
        if (visibility != VISIBLE) {
            visibility = VISIBLE
            onVisibility()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(expiry)
        animate().cancel()
        dots?.cancel()
        super.onDetachedFromWindow()
    }
}
