package com.dash.control

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.graphics.drawable.shapes.Shape
import kotlin.math.roundToInt

/** Shared by the live messages and the captions painted onto the annotation layer. */
internal class DashBubble(private val density: Float, text: Paint) : ShapeDrawable(RectShape()) {
    companion object {
        const val TEXT_SIZE = 17f
        private const val TAIL = 7f
        val typeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    // Keep the 12 x 8 dp inset as a minimum and scale it with larger rendered type.
    private val unit = maxOf(density, text.textSize / TEXT_SIZE)
    val side = (12 * unit).roundToInt()
    // Android adds line spacing only between baselines. Split the remaining leading
    // between the top and bottom to keep the same 19:17 line height for one line too.
    val lineGap = (text.textSize * 19 / TEXT_SIZE).roundToInt() - text.getFontMetricsInt(null)
    private val vertical = (8 * unit).roundToInt()
    val top = vertical + Math.floorDiv(lineGap, 2)
    val bottom = 2 * vertical + lineGap - top
    var cornerRadius = 0f
        private set
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = 0x26ffffff
    }

    init {
        paint.color = 0xf5111111.toInt()
        paint.setShadowLayer(8 * density, 0f, 4 * density, 0x40000000)
        setPadding(side, top, side, bottom)
    }

    fun fit(lines: Int, height: Int) {
        cornerRadius = if (lines == 1) height / 2f else minOf(24 * unit, height / 3f)
    }

    // The body and its tail as one shape, so neither the fill nor the outline shows a seam.
    private var speech: Path? = null

    /**
     * Gives a bubble of this size a small tail on its [right] or left side, pointing at [y] measured from its top.
     * Like the outline, the tail sits outside the bounds and doesn't change text layout. Call after [fit].
     */
    fun aim(width: Int, height: Int, y: Float, right: Boolean) {
        val edge = if (right) width.toFloat() else 0f
        val out = if (right) density else -density
        // The base stays on the straight part of the side. The tip leans toward a target above or below it.
        val base = y.coerceAtMost(height - cornerRadius).coerceAtLeast(cornerRadius)
        val tip = y.coerceIn(base - 8 * density, base + 8 * density)
        val tail = Path().apply {
            moveTo(edge - 4 * out, base - 6 * density)
            lineTo(edge + TAIL * out, tip)
            lineTo(edge - 4 * out, base + 6 * density)
            close()
        }
        speech = Path().apply {
            addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), cornerRadius, cornerRadius, Path.Direction.CW)
            op(tail, Path.Op.UNION)
        }
        invalidateSelf()
    }

    override fun onDraw(shape: Shape, canvas: Canvas, paint: Paint) {
        speech?.let {
            canvas.drawPath(it, paint)
            canvas.drawPath(it, outline)
            return
        }
        canvas.drawRoundRect(0f, 0f, shape.width, shape.height, cornerRadius, cornerRadius, paint)
        // The one-pixel stroke sits outside the fill and doesn't change text layout.
        val r = cornerRadius + .5f
        canvas.drawRoundRect(-.5f, -.5f, shape.width + .5f, shape.height + .5f, r, r, outline)
    }
}
