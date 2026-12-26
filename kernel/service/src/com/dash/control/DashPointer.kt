package com.dash.control

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import com.dash.R
import kotlin.math.roundToInt

/** The cursor tip, pulse and injected touch all share the same screen coordinate.
 * Only the images move. Gesture delivery never waits for an animation.
 * Everything Dash says appears in the one bubble beside the mascot. */
internal class DashPointer(context: Context, private val announcementMs: Long) : FrameLayout(context) {
    private val d = resources.displayMetrics.density
    private val glide = PathInterpolator(.2f, 0f, .15f, 1f)
    private val ink = 0xff161522.toInt()
    // A visual position only. Input authorization and gesture coordinates belong to the current window.
    private var destination: PointF? = null
    private var available = false
    private var safe = Insets.NONE
    private var connecting = false
    private var greeted = false
    private var greeting = false // The bubble's current message is the greeting.
    // The mascot is centred on the point it touches.
    private val cursor = ImageView(context).apply {
        setImageResource(R.drawable.cursor)
        setLayerType(LAYER_TYPE_SOFTWARE, Paint().apply {
            setShadowLayer(2.5f*d, 0f, 1f*d, 0xbd10142c.toInt())
        })
    }
    // Animate only rotation, around the tip. Gliding and pressing own translation and scale.
    private val idle = CursorIdle()
    private val rocking = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = CursorIdle.PERIOD_MS
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { cursor.rotation = idle.angle(it.currentPlayTime) }
    }
    private val pulse = object : View(context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        override fun onDraw(canvas: Canvas) {
            pen.color = ink
            pen.strokeWidth = 5 * d
            canvas.drawCircle(width/2f, height/2f, 27*d, pen)
            pen.color = Color.WHITE
            pen.strokeWidth = 3 * d
            canvas.drawCircle(width/2f, height/2f, 27*d, pen)
        }
    }
    private val bubble = DashAnnouncement(context) { refresh() }.apply {
        // Keep the mascot in front. A separate alpha layer would clip the soft shadow and the tail.
        translationZ = -1f
        forceHasOverlappingRendering(false)
    }
    init {
        clipChildren = false // Let the bubble's shadow and tail extend beyond the text view.
        // Touch coordinates and the parked cursor are measured from the left edge.
        layoutDirection = LAYOUT_DIRECTION_LTR
        addView(pulse, (62*d).toInt(), (62*d).toInt())
        addView(cursor, (44*d).toInt(), (44*d).toInt())
        cursor.pivotX = 22 * d
        cursor.pivotY = 22 * d
        cursor.animate().setUpdateListener { placeBubble() }
        addView(bubble, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START))
        targetChanged(false)
    }

    /** Rests on the connecting text until the session connects or has a status of its own. */
    fun connecting() {
        connecting = true
        bubble.rest(context.getString(R.string.connecting), animateDots = true)
    }

    fun connected(voice: Boolean) {
        if (voice && !greeted) {
            greeted = true
            greeting = bubble.say(context.getString(R.string.voice_greeting), GREETING_MS)
        }
        stopConnecting()
    }

    private fun stopConnecting() {
        if (!connecting) return
        connecting = false
        bubble.rest(null)
    }

    /** The first action retires the greeting. A status or an announcement stays. */
    fun dismissGreeting() {
        if (greeting) hush()
        stopConnecting()
    }

    fun status(message: String) {
        connecting = false
        bubble.rest(message)
    }

    fun announce(message: String) = bubble.say(message, announcementMs).also { if (it) greeting = false }

    /** Ends the greeting or announcement early. The status stays. */
    fun hush() {
        greeting = false
        bubble.hush()
    }

    fun targetChanged(available: Boolean) {
        this.available = available
        pulse.animate().cancel()
        pulse.alpha = 0f
        refresh()
    }

    private fun stopIdle() {
        rocking.cancel()
        cursor.rotation = 0f
        idle.reset()
    }

    override fun onDetachedFromWindow() {
        stopIdle()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        safe = context.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        if (oldw > 0 && oldh > 0) {
            cursor.animate().cancel()
            cursor.alpha = 0f
            destination = null
        }
        refresh()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        placeBubble()
    }

    /** The mascot shows while there is a window to act on or something to say. Showing it never enables input. */
    private fun refresh() {
        if (!available && bubble.visibility != VISIBLE) {
            cursor.animate().cancel()
            cursor.alpha = 0f
            stopIdle()
            return
        }
        if (width == 0 || height == 0) return
        if (cursor.alpha == 0f) {
            val last = destination
            // Park the mascot just left of center, with the eyes one-third down the screen.
            val startX = width * .38f - cursor.measuredWidth / 2f + cursor.pivotX
            val startY = height / 3f - EYES*d + cursor.pivotY
            move(last?.x ?: startX, last?.y ?: startY, false, 0)
        }
        if (isAttachedToWindow && !rocking.isStarted && ValueAnimator.areAnimatorsEnabled()) rocking.start()
    }

    // The free width beside a mascot centred on x.
    private fun roomRight(x: Float) = width - safe.right - MARGIN*d - x - REACH*d
    private fun roomLeft(x: Float) = x - REACH*d - safe.left - MARGIN*d

    /** Wraps the text for the mascot's destination, so it doesn't wrap again on every frame of a glide. */
    private fun limitBubble() {
        val x = destination?.x ?: return
        bubble.limit(minOf(WIDTH*d, maxOf(roomLeft(x), roomRight(x))).toInt())
    }

    /** Keeps the bubble beside the mascot's eyes: on its right if it fits there, otherwise on its left. */
    private fun placeBubble() {
        if (width == 0 || bubble.width == 0) return
        val x = cursor.x + cursor.pivotX
        val eyes = cursor.y + EYES*d
        val onLeft = bubble.width > roomRight(x) && roomLeft(x) > roomRight(x)
        val side = if (onLeft) x - REACH*d - bubble.width else x + REACH*d
        // Neither side may fit while the mascot glides across the middle.
        bubble.x = side.coerceAtMost(width - safe.right - MARGIN*d - bubble.width)
            .coerceAtLeast(safe.left + MARGIN*d).roundToInt().toFloat()
        bubble.y = (eyes - bubble.height / 2f).coerceAtMost(height - safe.bottom - MARGIN*d - bubble.height)
            .coerceAtLeast(safe.top + MARGIN*d).roundToInt().toFloat()
        bubble.aim(eyes - bubble.y, right = onLeft)
    }

    fun point(x: Float, y: Float, press: Boolean = false, travelMs: Long = 100) {
        if (!available) return
        dismissGreeting()
        move(x, y, press, travelMs)
    }

    private fun move(x: Float, y: Float, press: Boolean, travelMs: Long) {
        val moved = destination?.equals(x, y) != true
        if (moved) destination = PointF(x, y)
        if (width == 0 || height == 0) return
        if (rocking.isStarted && (moved || press)) {
            idle.move(rocking.currentPlayTime, if (press) maxOf(travelMs, PRESS_MS) else travelMs)
        }
        val left = x - cursor.pivotX
        val top = y - cursor.pivotY
        val sx = 1f
        val sy = 1f
        // A move and its click often arrive before the same display frame. Scale independently
        // so the click never cancels the trip to the point or delays the injected gesture.
        if (moved || cursor.alpha == 0f) {
            // onSizeChanged runs after measuring the children. Wrap the text outside that layout.
            if (isInLayout) post { limitBubble() } else limitBubble()
            cursor.animate().cancel()
            cursor.scaleX = sx
            cursor.scaleY = sy
            if (cursor.alpha == 0f) {
                cursor.translationX = left
                cursor.translationY = top
                cursor.alpha = 1f
                placeBubble()
            } else {
                cursor.animate().translationX(left).translationY(top)
                    .setDuration(travelMs).setInterpolator(glide).start()
            }
        }
        if (!press) return
        pulse.animate().cancel()
        pulse.translationX = x - 31*d
        pulse.translationY = y - 31*d
        pulse.alpha = 1f
        pulse.scaleX = .25f
        pulse.scaleY = .25f
        pulse.animate().scaleX(1f).scaleY(1f).alpha(0f).setDuration(310).start()
        cursor.scaleX = sx * .82f
        cursor.scaleY = sy * .74f
        cursor.animate().scaleX(sx).scaleY(sy).setDuration(PRESS_MS)
            .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
    }

    private companion object {
        const val GREETING_MS = 3_000L
        const val PRESS_MS = 190L
        // In dp: the eyes below the mascot's top, its centre to the bubble, the screen margin, the widest bubble.
        const val EYES = 24
        const val REACH = 32
        const val MARGIN = 12
        const val WIDTH = 260
    }
}
