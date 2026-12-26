package com.dash.control

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.graphics.PathParser
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Shows a line picture the model made: on a dark card so its colours read over any app, or, given a place,
 * straight over what is on the screen there.
 * It is only decoration: it takes no touches, and a screen reader skips it.
 */
internal class DashDrawing(context: Context) : View(context) {
    private class Item(val path: Path, val shape: DrawingShapes.Shape)

    private var items = emptyList<Item>()
    private var progress = 1f
    /** Where on this view the picture lies over the app, or null when it is on the card. */
    private var over: RectF? = null
    /** Pixels to one canvas unit of line width, when the paths are already in pixels. */
    private var unit = 1f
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

    /**
     * Replaces the current picture. Returns false, and keeps what is on screen, when nothing in [picture] can be
     * drawn. [place]: stretch it over this part of the display instead of showing it on the card.
     */
    fun show(picture: JSONObject, place: RectF? = null): Boolean {
        val spot = place?.let {
            val at = IntArray(2).also(::getLocationOnScreen)
            RectF(it).apply { offset(-at[0].toFloat(), -at[1].toFloat()) }
        }
        if (spot != null && !RectF.intersects(spot, RectF(0f, 0f, width.toFloat(), height.toFloat()))) return false
        val fit = spot?.let { Matrix().apply { setRectToRect(RectF(0f, 0f, DrawingShapes.SIZE, DrawingShapes.SIZE), it, Matrix.ScaleToFit.FILL) } }
        val next = DrawingShapes.parse(picture).mapNotNull { shape ->
            // The parser throws on data it cannot read. The model wrote this, so lose one path, not the app.
            runCatching { PathParser.createPathFromPathData(shape.d) }.getOrNull()?.let { path ->
                fit?.let(path::transform)
                Item(path, shape)
            }
        }.filter { item ->
            // A line that is all outside would be reported as drawn and never seen.
            val box = RectF().also { item.path.computeBounds(it, true) }
            val canvas = spot ?: RectF(0f, 0f, DrawingShapes.SIZE, DrawingShapes.SIZE)
            box.left <= canvas.right && box.right >= canvas.left && box.top <= canvas.bottom && box.bottom >= canvas.top
        }
        if (next.isEmpty()) return false
        remove()
        items = next
        over = spot
        unit = if (spot == null) 1f else (min(spot.width(), spot.height()) / DrawingShapes.SIZE).coerceAtLeast(resources.displayMetrics.density)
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

    /** What was drawn over the app belongs to that screen, so it goes as soon as the screen does. */
    fun screenMoved() { if (over != null) remove() }

    /** Drops the picture at once, with everything still scheduled for it. */
    private fun remove() {
        removeCallbacks(expiry)
        animate().cancel()
        reveal?.cancel()
        reveal = null
        items = emptyList()
        over = null
        unit = 1f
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
        over?.let { spot ->
            val edge = MARGIN * unit
            canvas.clipRect(spot.left - edge, spot.top - edge, spot.right + edge, spot.bottom + edge)
            drawItems(canvas)
            canvas.restore()
            return
        }
        canvas.translate((width - side) / 2, (height - side) / 2)
        canvas.scale(side / DrawingShapes.SIZE, side / DrawingShapes.SIZE)
        // The card is a little larger than the picture, so a line along the edge keeps its full width.
        val end = DrawingShapes.SIZE + MARGIN
        canvas.drawRoundRect(-MARGIN, -MARGIN, end, end, CORNER, CORNER, card)
        canvas.clipRect(-MARGIN, -MARGIN, end, end)
        drawItems(canvas)
        canvas.restore()
    }

    private fun drawItems(canvas: Canvas) = items.forEachIndexed { index, item ->
        val part = (progress * items.size - index).coerceAtMost(1f)
        if (part > 0f) draw(canvas, item, part)
    }

    /** Draws the first [part] of a line as a pen would. A filled shape has no such order, so it fades in. */
    private fun draw(canvas: Canvas, item: Item, part: Float) {
        val shape = item.shape
        val path = if (shape.fill) item.path else trace(item.path, part)
        val opacity = if (shape.fill) part else 1f
        // Black on the dark card would vanish without a light edge.
        if (Color.luminance(shape.color) < .12f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (if (shape.fill) RIM else shape.width + RIM) * unit
            paint.color = Color.WHITE
            paint.alpha = (180 * opacity).toInt()
            canvas.drawPath(path, paint)
        }
        paint.style = if (shape.fill) Paint.Style.FILL else Paint.Style.STROKE
        paint.strokeWidth = shape.width * unit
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

/** The [square] of [jpeg], enlarged for the model's closer look, or null when it cannot be read. */
internal fun closerPicture(jpeg: ByteArray, square: IntArray): ByteArray? {
    val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
    val part = Bitmap.createBitmap(full, square[0], square[1], square[2], square[2])
    val large = Bitmap.createScaledBitmap(part, 576, 576, true)
    return java.io.ByteArrayOutputStream().also { large.compress(Bitmap.CompressFormat.JPEG, 60, it) }.toByteArray()
}

/** Checks a picture from the model. It uses no Android graphics, so a plain JVM test can cover it. */
internal object DrawingShapes {
    /** [d] is tidied path data, [color] is opaque ARGB, and [width] is in canvas units. */
    data class Shape(val d: String, val color: Int, val width: Float, val fill: Boolean)

    /** Pictures are drawn on a square canvas with sides this long. */
    const val SIZE = 100f
    private const val PLACE_UNITS = 1000f
    private const val MIN_PLACE = .004f
    /** How many times the target's longer side the closer look takes in, and the fewest pixels it does. */
    private const val CLOSER = 3
    private const val MIN_CLOSER = 96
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

    /**
     * Where the model found what it was to draw on, as left, top, right and bottom fractions of the picture it saw.
     * Null when that is no real place in the picture: nothing is drawn at a guess.
     */
    fun place(picture: JSONObject): FloatArray? {
        val box = picture.optJSONArray("box")?.takeIf { it.length() == 4 && picture.opt("found") == true } ?: return null
        val at = FloatArray(4) { ((box.opt(it) as? Number)?.toFloat() ?: return null) / PLACE_UNITS }
        return at.takeIf { all -> all.all { it in 0f..1f } && all[2] - all[0] >= MIN_PLACE && all[3] - all[1] >= MIN_PLACE }
    }

    /**
     * The square of a [width] by [height] picture to look at again to place a drawing well, as left, top and side in
     * its pixels: the model reads a tall picture's small things too low. Null when [place] is large enough already.
     */
    fun closer(place: FloatArray, width: Int, height: Int): IntArray? {
        val side = (max((place[2] - place[0]) * width, (place[3] - place[1]) * height) * CLOSER).toInt().coerceAtLeast(MIN_CLOSER)
        if (side >= min(width, height)) return null
        fun from(low: Float, high: Float, size: Int) = ((low + high) / 2 * size - side / 2f).toInt().coerceIn(0, size - side)
        return intArrayOf(from(place[0], place[2], width), from(place[1], place[3], height), side)
    }

    /** What to ask of the closer look, where a word such as "third" no longer has the rest of the screen to count in. */
    fun closerWords(what: String, first: JSONObject) = "$what\nThis is a closer look at a part of the screen. " +
        "It was already found there, near the middle: ${first.optString("target").take(80)}"

    /** [place], found in the [square] that [closer] gave, as fractions of the whole [width] by [height] picture. */
    fun whole(place: FloatArray, square: IntArray, width: Int, height: Int) = FloatArray(4) {
        val across = it % 2 == 0
        (square[if (across) 0 else 1] + place[it] * square[2]) / if (across) width else height
    }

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
