package com.dash.control

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.graphics.PathParser
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min

/**
 * Shows a line picture the model made, on a dark card so its colours read over any app.
 * It is only decoration: it takes no touches, and a screen reader skips it.
 */
internal class DashDrawing(context: Context) : View(context) {
    private class Item(val path: Path, val shape: DrawingShapes.Shape)

    private var items = emptyList<Item>()
    private var progress = 1f
    private var reveal: ValueAnimator? = null
    private val expiry = Runnable { clear() }
    private val card = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xe6101014.toInt() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val measure = PathMeasure()
    private val partial = Path()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    /** Replaces the current picture. Returns false, and keeps what is on screen, when nothing in [picture] can be drawn. */
    fun show(picture: JSONObject): Boolean {
        val next = DrawingShapes.parse(picture).mapNotNull { shape ->
            // The parser throws on data it cannot read. The model wrote this, so lose one path, not the app.
            runCatching { PathParser.createPathFromPathData(shape.d) }.getOrNull()?.let { Item(it, shape) }
        }
        if (next.isEmpty()) return false
        remove()
        items = next
        if (ValueAnimator.areAnimatorsEnabled()) {
            progress = 0f
            reveal = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = REVEAL_MS
                interpolator = LinearInterpolator()
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
        postDelayed(expiry, SHOWN_MS)
        invalidate()
        return true
    }

    /** Fades the picture out. */
    fun clear() {
        removeCallbacks(expiry)
        if (items.isEmpty()) return
        animate().alpha(0f).setDuration(FADE_MS).withEndAction(::remove)
    }

    /** Drops the picture at once, with everything still scheduled for it. */
    private fun remove() {
        removeCallbacks(expiry)
        animate().cancel()
        reveal?.cancel()
        reveal = null
        items = emptyList()
        progress = 1f
        alpha = 1f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        remove()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (items.isEmpty()) return
        val side = min(width, height) * .8f
        canvas.save()
        canvas.translate((width - side) / 2, (height - side) / 2)
        canvas.scale(side / DrawingShapes.SIZE, side / DrawingShapes.SIZE)
        // The card is a little larger than the picture, so a line along the edge keeps its full width.
        val end = DrawingShapes.SIZE + MARGIN
        canvas.drawRoundRect(-MARGIN, -MARGIN, end, end, CORNER, CORNER, card)
        canvas.clipRect(-MARGIN, -MARGIN, end, end)
        items.forEachIndexed { index, item ->
            val part = (progress * items.size - index).coerceAtMost(1f)
            if (part > 0f) draw(canvas, item, part)
        }
        canvas.restore()
    }

    /** Draws the first [part] of a line as a pen would. A filled shape has no such order, so it fades in. */
    private fun draw(canvas: Canvas, item: Item, part: Float) {
        val shape = item.shape
        val path = if (shape.fill) item.path else trace(item.path, part)
        val opacity = if (shape.fill) part else 1f
        // Black on the dark card would vanish without a light edge.
        if (Color.luminance(shape.color) < .12f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = if (shape.fill) RIM else shape.width + RIM
            paint.color = Color.WHITE
            paint.alpha = (180 * opacity).toInt()
            canvas.drawPath(path, paint)
        }
        paint.style = if (shape.fill) Paint.Style.FILL else Paint.Style.STROKE
        paint.strokeWidth = shape.width
        paint.color = shape.color
        paint.alpha = (255 * opacity).toInt()
        canvas.drawPath(path, paint)
    }

    private fun trace(path: Path, part: Float): Path {
        if (part >= 1f) return path
        partial.rewind()
        measure.setPath(path, false)
        var left = 0f
        do left += measure.length while (measure.nextContour())
        left *= part
        measure.setPath(path, false)
        do {
            measure.getSegment(0f, min(left, measure.length), partial, true)
            left -= measure.length
        } while (left > 0f && measure.nextContour())
        return partial
    }

    private companion object {
        const val REVEAL_MS = 1_200L
        const val SHOWN_MS = 30_000L
        const val FADE_MS = 300L
        const val MARGIN = 6f
        const val CORNER = 8f
        const val RIM = 1.2f
    }
}

/** Checks a picture from the model. It uses no Android graphics, so a plain JVM test can cover it. */
internal object DrawingShapes {
    /** [d] is tidied path data, [color] is opaque ARGB, and [width] is in canvas units. */
    data class Shape(val d: String, val color: Int, val width: Float, val fill: Boolean)

    /** Pictures are drawn on a square canvas with sides this long. */
    const val SIZE = 100f
    private const val MAX_PATHS = 60
    private const val MAX_DATA = 2000
    /** Far outside the canvas, yet small enough that no sum of coordinates overflows. */
    private const val MAX_NUMBER = 1000f
    private const val DEFAULT_COLOR = 0xff4fc3f7.toInt()
    private const val DEFAULT_WIDTH = 2.0
    private val COLOR = Regex("#[0-9a-fA-F]{6}")
    private val COMMAND = Regex("[\\s,]*([MLHVCSQTAZmlhvcsqtaz])")
    private val NUMBER = Regex("[\\s,]*([+-]?(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?)")
    private val FLAG = Regex("[\\s,]*([01])")

    /** Reads the first [MAX_PATHS] paths and skips each one that is not valid. */
    fun parse(picture: JSONObject): List<Shape> {
        val paths = picture.optJSONArray("paths") ?: return emptyList()
        return (0 until min(paths.length(), MAX_PATHS)).mapNotNull { index ->
            val path = paths.optJSONObject(index) ?: return@mapNotNull null
            val d = tidy(path.optString("d")) ?: return@mapNotNull null
            val color = path.optString("color").takeIf(COLOR::matches)
                ?.let { it.drop(1).toInt(16) or 0xff000000.toInt() } ?: DEFAULT_COLOR
            val width = path.optDouble("width", DEFAULT_WIDTH).takeUnless(Double::isNaN) ?: DEFAULT_WIDTH
            Shape(d, color, width.coerceIn(.5, 10.0).toFloat(), path.optBoolean("fill"))
        }
    }

    /**
     * Returns [d] with one space before each number, or null if it is not a complete path.
     * SVG lets arc flags run together, as in "a5 5 0 1010 0", but Android's parser needs them apart.
     */
    private fun tidy(d: String): String? {
        if (d.length > MAX_DATA) return null
        val out = StringBuilder(d.length)
        var at = 0
        var draws = false
        fun next(kind: Regex) = kind.matchAt(d, at)?.let {
            at = it.range.last + 1
            it.groupValues[1]
        }
        while (true) {
            val command = next(COMMAND)?.single() ?: break
            if (out.isEmpty() && command.uppercaseChar() != 'M') return null
            out.append(command)
            val needed = when (command.uppercaseChar()) {
                'Z' -> continue
                'H', 'V' -> 1
                'M', 'L', 'T' -> 2
                'S', 'Q' -> 4
                'C' -> 6
                else -> 7
            }
            var count = 0
            while (true) {
                val place = count % needed
                val value = next(if (needed == 7 && place in 3..4) FLAG else NUMBER) ?: break
                val number = value.toFloat()
                if (abs(number) > MAX_NUMBER) return null
                // An arc without a radius makes Android's parser divide by zero.
                if (needed == 7 && place < 2 && number == 0f) return null
                out.append(' ').append(value)
                count++
            }
            if (count == 0 || count % needed != 0) return null
            // A move alone draws nothing, but further points after it are lines.
            if (command.uppercaseChar() != 'M' || count > 2) draws = true
        }
        return if (draws && d.substring(at).isBlank()) out.toString() else null
    }
}
