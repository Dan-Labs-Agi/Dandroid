package com.dandroid.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Keeps the newest screen frame in memory, downscaled so the long edge is [longEdge] pixels.
 * Sico's coordinates are normalised, so downscaling needs no coordinate conversion.
 */
class ScreenSource(
    private val context: Context, private val projection: MediaProjection,
    screenWidth: Int, screenHeight: Int, longEdge: Int = LONG_EDGE,
) : AutoCloseable {
    companion object {
        /** Vision tokens and encode time grow with pixels; this is the biggest speed lever on slow phones. */
        const val LONG_EDGE = 640
    }

    private val scale = minOf(1f, longEdge.toFloat() / maxOf(screenWidth, screenHeight))
    private val width = (screenWidth * scale).toInt() and 1.inv()
    private val height = (screenHeight * scale).toInt() and 1.inv()
    private val thread = HandlerThread("Dandroid-screen").apply { start() }
    private val handler = Handler(thread.looper)
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
    private val latest = AtomicReference<Bitmap?>()
    @Volatile private var changedAt = 0L
    /** True once Android ended screen sharing; the last frame is then stale and must not be used. */
    @Volatile var stopped = false
        private set
    private val display: VirtualDisplay

    init {
        projection.registerCallback(object : MediaProjection.Callback() {
            // Android may end screen sharing, e.g. while the phone is locked (plan2 P1).
            override fun onStop() { stopped = true }
        }, handler)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val rowWidth = plane.rowStride / plane.pixelStride
                val padded = Bitmap.createBitmap(rowWidth, height, Bitmap.Config.ARGB_8888)
                padded.copyPixelsFromBuffer(plane.buffer)
                val frame = if (rowWidth == width) padded else Bitmap.createBitmap(padded, 0, 0, width, height)
                // Never recycle the old frame here: snapshot() may still be encoding it.
                latest.set(frame)
                changedAt = SystemClock.elapsedRealtime()
            } finally { image.close() }
        }, handler)
        display = projection.createVirtualDisplay("Dandroid", width, height,
            context.resources.displayMetrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler) ?: error("Could not mirror the screen")
    }

    /** Waits until the screen has been still for [quietMs], up to [maxMs]. */
    suspend fun settle(quietMs: Long = 300, maxMs: Long = 2500) {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < maxMs) {
            if (latest.get() != null && SystemClock.elapsedRealtime() - changedAt >= quietMs) return
            delay(50)
        }
    }

    /** Writes the newest frame as a JPEG and returns it, waiting for the first frame if needed. */
    suspend fun snapshot(): File {
        if (stopped) error("Screen sharing ended. Start the task again.")
        val start = SystemClock.elapsedRealtime()
        var frame = latest.get()
        while (frame == null) {
            if (SystemClock.elapsedRealtime() - start > 5000) error("No screen frames")
            delay(50)
            frame = latest.get()
        }
        val dir = File(context.cacheDir, "agent").apply { mkdirs() }
        val file = File(dir, "frame.jpg")
        file.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        return file
    }

    /** A cheap fingerprint of the current frame, used to notice when an action changed nothing. */
    fun fingerprint(): Long {
        val frame = latest.get() ?: return 0
        var hash = 1125899906842597L
        val step = maxOf(1, frame.width / 24)
        for (y in 0 until frame.height step step) for (x in 0 until frame.width step step)
            hash = 31 * hash + (frame.getPixel(x, y) and 0xf0f0f0)
        return hash
    }

    override fun close() {
        display.release()
        reader.close()
        projection.stop()
        thread.quitSafely()
    }
}
