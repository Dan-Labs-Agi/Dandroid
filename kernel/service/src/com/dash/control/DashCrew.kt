package com.dash.control

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View
import android.view.animation.PathInterpolator

/** The named cursors of a plan, one color each. They only show what happens; presses never wait for them. */
internal class DashCrew(context: Context) : View(context) {
    private companion object {
        const val GLIDE_MS = 260L
        const val PULSE_MS = 260f
        const val FADE_MS = 160L
        val COLORS = intArrayOf(0xff2f6bff.toInt(), 0xffe5484d.toInt(), 0xff1f9d61.toInt(), 0xffc2570c.toInt(), 0xff8e4ec6.toInt())
    }
    private class Cursor(val color: Int, var fromX: Float, var fromY: Float) {
        var toX = fromX
        var toY = fromY
        var x = fromX
        var y = fromY
        var pressedAt = -1L
    }
    private val d = resources.displayMetrics.density
    private val cursors = LinkedHashMap<String, Cursor>()
    private val arrow = Path().apply {
        moveTo(0f, 0f); lineTo(0f, 20*d); lineTo(5*d, 15.5f*d); lineTo(8.5f*d, 23*d)
        lineTo(12*d, 21.3f*d); lineTo(8.6f*d, 14*d); lineTo(15*d, 14*d); close()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
    private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12 * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val glide = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = GLIDE_MS
        interpolator = PathInterpolator(.2f, 0f, .15f, 1f)
        addUpdateListener {
            val t = it.animatedValue as Float
            cursors.values.forEach { c -> c.x = c.fromX + (c.toX - c.fromX) * t; c.y = c.fromY + (c.toY - c.fromY) * t }
            invalidate()
        }
    }
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    /** Moves these cursors together, in screen pixels. Any others leave. Returns how long it takes. */
    fun point(targets: List<Pair<String, PointF>>): Long {
        glide.cancel()
        animate().cancel()
        alpha = 1f
        visibility = VISIBLE
        cursors.keys.retainAll(targets.map { it.first }.toSet())
        for ((name, at) in targets) {
            val cursor = cursors.getOrPut(name) {
                val color = COLORS.firstOrNull { color -> cursors.values.none { it.color == color } } ?: COLORS[0]
                Cursor(color, resources.displayMetrics.widthPixels / 2f, resources.displayMetrics.heightPixels / 2f)
            }
            cursor.fromX = cursor.x
            cursor.fromY = cursor.y
            cursor.toX = at.x
            cursor.toY = at.y
        }
        glide.start()
        return GLIDE_MS
    }

    fun press(name: String) {
        cursors[name]?.pressedAt = System.nanoTime() / 1_000_000
        invalidate()
    }

    fun leave() {
        if (visibility == GONE) return
        animate().alpha(0f).setDuration(FADE_MS).withEndAction { clear() }.start()
    }

    fun clear() {
        glide.cancel()
        cursors.clear()
        visibility = GONE
    }

    override fun onDraw(canvas: Canvas) {
        val now = System.nanoTime() / 1_000_000
        var pulsing = false
        for ((name, c) in cursors) {
            val age = if (c.pressedAt < 0) 1f else (now - c.pressedAt) / PULSE_MS
            if (age < 1f) {
                pulsing = true
                line.color = c.color
                line.alpha = (255 * (1 - age)).toInt()
                line.strokeWidth = 3 * d
                canvas.drawCircle(c.x, c.y, (10 + 18 * age) * d, line)
            }
            canvas.save()
            canvas.translate(c.x, c.y)
            fill.color = c.color
            canvas.drawPath(arrow, fill)
            line.color = Color.WHITE
            line.strokeWidth = 1.5f * d
            canvas.drawPath(arrow, line)
            val w = words.measureText(name) + 14*d
            // Keep the name on the screen near its right and bottom edges.
            val left = if (c.x + 12*d + w > width) -w - 2*d else 12*d
            val top = if (c.y + 46*d > height) -26*d else 22*d
            canvas.drawRoundRect(left, top, left + w, top + 20*d, 10*d, 10*d, fill)
            canvas.drawText(name, left + 7*d, top + 14.3f*d, words)
            canvas.restore()
        }
        if (pulsing) postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }
}
