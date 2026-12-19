package com.dandroid

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dandroid.agent.Action
import com.dandroid.agent.Backend
import com.dandroid.agent.DeviceMonitor
import com.dandroid.agent.ModelFiles
import com.dandroid.agent.SicoExecutor
import com.dandroid.agent.SicoTuning
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Times Sico steps on this phone for one engine setting. Run one variant per invocation
 * (scripts/bench-gpu.sh runs the whole matrix and adds GPU memory, GPU load and thermal readings):
 *   adb shell am instrument -w -e class com.dandroid.SicoBenchmark -e variant vulkan -e model 0.8b \
 *     com.dandroid.debug.test/androidx.test.runner.AndroidJUnitRunner
 * Needs the model (scripts/push-model.sh) and files/bench/screen.png in the app's storage.
 * Results go to logcat under tag SicoBench.
 */
@RunWith(AndroidJUnit4::class)
class SicoBenchmark {
    private val variants = mapOf(
        "vulkan" to SicoTuning(backend = Backend.VULKAN),
        "vulkan-mmcpu" to SicoTuning(backend = Backend.VULKAN, projectorOnGpu = false),
        "vulkan-fa" to SicoTuning(backend = Backend.VULKAN, flashAttention = true),
        "vulkan-fa-kvq8" to SicoTuning(backend = Backend.VULKAN, flashAttention = true, kvCacheType = "q8_0"),
        "vulkan-ub256" to SicoTuning(backend = Backend.VULKAN, batchSize = 256, ubatchSize = 256),
        "vulkan-half" to SicoTuning(backend = Backend.VULKAN, gpuLayers = 12),
        "cpu" to SicoTuning(backend = Backend.CPU),
        "cpu2big" to SicoTuning(backend = Backend.CPU, threads = 2, threadsBatch = 2, cpuMask = "c0"),
        "cpu4" to SicoTuning(backend = Backend.CPU, threads = 4, threadsBatch = 4),
        "cpu6" to SicoTuning(backend = Backend.CPU, threads = 6, threadsBatch = 6),
        "cpu8" to SicoTuning(backend = Backend.CPU, threads = 8, threadsBatch = 8),
        "cpu-fa" to SicoTuning(backend = Backend.CPU, flashAttention = true),
        "cpu-prefix" to SicoTuning(backend = Backend.CPU, sharePrefix = true),
        "vulkan-prefix" to SicoTuning(backend = Backend.VULKAN, sharePrefix = true),
    )

    @Test fun step(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val name = args.getString("variant", "vulkan")
        val edge = args.getString("edge", "640").toInt()
        val runs = args.getString("runs", "4").toInt()
        val task = args.getString("task", "Open LinkedIn")
        val size = ModelFiles.Size.SICO_0_8B
        val tuning = requireNotNull(variants[name]) { "Unknown variant $name" }.copy(verbosity = 2)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val files = ModelFiles.find(context, size)
        assumeNotNull(files)
        val monitor = DeviceMonitor(context)

        val shot = scaled(File(context.filesDir, "bench/screen.png"), edge, File(context.cacheDir, "bench-$edge.jpg"))
        val sico = SicoExecutor(context, tuning)
        Log.i(TAG, "BEGIN model=${size.label} variant=$name edge=$edge ($tuning) ${monitor.snapshot()}")
        try {
            sico.load(files!!)
            val check = sico.verify()
            Log.i(TAG, "VERIFY variant=$name device=${check.device} placement=[${check.placement}] " +
                "gpuLayers=${check.gpuLayers} tps=${check.tokensPerSecond} warmup=${check.ms}ms")
            val times = mutableListOf<Long>()
            repeat(runs) { i ->
                val p = sico.predict(task, emptyList(), shot)
                val where = (p.action as? Action.Click)?.let { "${it.x},${it.y}" } ?: p.action.toString()
                Log.i(TAG, "run ${i + 1} variant=$name ms=${p.ms} device=${p.device} action=$where | ${monitor.snapshot()}")
                times += p.ms
            }
            val warm = times.drop(1).ifEmpty { times }
            Log.i(TAG, "RESULT model=${size.label} variant=$name edge=$edge load=${sico.loadMs} " +
                "verifiedDevice=${check.device} first=${times.first()} warmAvg=${warm.average().toLong()} " +
                "warmMin=${warm.min()} warmMax=${warm.max()} ($tuning) | ${monitor.snapshot()}")
        } catch (e: Throwable) {
            Log.e(TAG, "FAILED model=${size.label} variant=$name: $e | ${monitor.snapshot()}", e)
            throw e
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
