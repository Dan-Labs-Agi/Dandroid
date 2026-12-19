package com.dandroid

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dandroid.agent.Action
import com.dandroid.agent.ModelFiles
import com.dandroid.agent.SicoExecutor
import com.dandroid.agent.SicoTuning
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Times Sico steps on this phone for one engine setting. Run one variant per invocation:
 *   adb shell am instrument -w -e class com.dandroid.SicoBenchmark -e variant cpu4 -e edge 640 \
 *     com.dandroid.debug.test/androidx.test.runner.AndroidJUnitRunner
 * Needs the model (scripts/push-model.sh) and files/bench/screen.png in the app's storage.
 * Results go to logcat under tag SicoBench.
 */
@RunWith(AndroidJUnit4::class)
class SicoBenchmark {
    private val variants = mapOf(
        "gpu" to SicoTuning(device = "gpu"),
        "cpu" to SicoTuning(device = "cpu"),
        "cpu2big" to SicoTuning(device = "cpu", threads = 2, threadsBatch = 2, cpuMask = "c0"),
        "cpu4" to SicoTuning(device = "cpu", threads = 4, threadsBatch = 4),
        "cpu6" to SicoTuning(device = "cpu", threads = 6, threadsBatch = 6),
        "cpu8" to SicoTuning(device = "cpu", threads = 8, threadsBatch = 8),
        "cpu4img256" to SicoTuning(device = "cpu", threads = 4, threadsBatch = 4, imageMaxTokens = 256),
    )

    @Test fun step(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val name = args.getString("variant", "cpu")
        val edge = args.getString("edge", "640").toInt()
        val runs = args.getString("runs", "3").toInt()
        val task = args.getString("task", "Open LinkedIn")
        val tuning = requireNotNull(variants[name]) { "Unknown variant $name" }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val files = ModelFiles.find(context)
        assumeNotNull(files)

        val shot = scaled(File(context.filesDir, "bench/screen.png"), edge, File(context.cacheDir, "bench-$edge.jpg"))
        val sico = SicoExecutor(context, tuning)
        try {
            val loadStart = SystemClock.elapsedRealtime()
            sico.load(files!!)
            val loadMs = SystemClock.elapsedRealtime() - loadStart
            val times = mutableListOf<Long>()
            repeat(runs) { i ->
                val p = sico.predict(task, emptyList(), shot)
                val where = (p.action as? Action.Click)?.let { "${it.x},${it.y}" } ?: p.action.toString()
                Log.i(TAG, "run ${i + 1} variant=$name edge=$edge ms=${p.ms} action=$where")
                times += p.ms
            }
            val warm = times.drop(1).ifEmpty { times }
            Log.i(TAG, "RESULT variant=$name edge=$edge load=$loadMs first=${times.first()} " +
                "warmAvg=${warm.average().toLong()} ($tuning)")
        } finally {
            sico.close()
        }
    }

    /** Same downscale + JPEG 85 as ScreenSource. */
    private fun scaled(src: File, longEdge: Int, out: File): File {
        val full = BitmapFactory.decodeFile(src.absolutePath) ?: error("Missing ${src.absolutePath}")
        val scale = minOf(1f, longEdge.toFloat() / maxOf(full.width, full.height))
        val w = (full.width * scale).toInt() and 1.inv()
        val h = (full.height * scale).toInt() and 1.inv()
        val small = Bitmap.createScaledBitmap(full, w, h, true)
        out.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        return out
    }

    companion object { private const val TAG = "SicoBench" }
}
