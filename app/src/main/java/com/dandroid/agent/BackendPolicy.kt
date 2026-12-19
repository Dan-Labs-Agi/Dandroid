package com.dandroid.agent

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

/**
 * Chooses where Sico runs: Vulkan first, CPU when Vulkan is missing, broken or measured slower.
 *
 * Everything learned is stored per phone build + app version + model, so a driver update or a new
 * app build tests the GPU again, while a GPU that crashed or lost to the CPU is not retried every task.
 *
 * The rules, in order:
 *  1. No Vulkan 1.2 compute in the system feature list → CPU. Nothing is forced on an unsupported GPU.
 *  2. A GPU attempt that never reported back (the worker died while loading or verifying) → GPU failed.
 *  3. GPU failed before (load error, the engine ran on the CPU, or inference error) → CPU.
 *  4. Not enough free RAM for the GPU path → CPU, for this load only.
 *  5. Both calibrated → the faster one; Vulkan keeps a 15% preference.
 *  6. Otherwise Vulkan, calibrated after it loads.
 */
class BackendPolicy(context: Context, private val size: ModelFiles.Size) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("sico_backend", Context.MODE_PRIVATE)
    private val key = "${size.name}|${Build.FINGERPRINT}|${versionCode()}"

    enum class GpuHealth { UNTESTED, TRYING, OK, FAILED }

    data class Decision(val backend: Backend, val reason: String)

    /** Calibrated prompt-processing time, or a lower bound when the run was cut off. */
    data class Timing(val ms: Long, val lowerBound: Boolean)

    var gpuHealth: GpuHealth
        get() = runCatching { GpuHealth.valueOf(prefs.getString("$key|gpu", null) ?: "") }.getOrDefault(GpuHealth.UNTESTED)
        private set(value) { prefs.edit().putString("$key|gpu", value.name).commit() }

    val gpuFailure: String? get() = prefs.getString("$key|gpuWhy", null)

    fun timing(backend: Backend): Timing? {
        val ms = prefs.getLong("$key|${backend.name}|ms", -1)
        return if (ms < 0) null else Timing(ms, prefs.getBoolean("$key|${backend.name}|lb", false))
    }

    fun vulkanSupported(): Boolean {
        val pm = app.packageManager
        return pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, VULKAN_1_2) &&
            pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_COMPUTE, 0)
    }

    fun choose(availableBytes: Long): Decision {
        if (!vulkanSupported()) return Decision(Backend.CPU, "no Vulkan 1.2 compute on this phone")
        if (gpuHealth == GpuHealth.TRYING) gpuFailed("the engine stopped during a GPU load")
        if (gpuHealth == GpuHealth.FAILED) return Decision(Backend.CPU, "GPU failed before: $gpuFailure")
        if (availableBytes < size.bytes * GPU_RAM_FACTOR)
            return Decision(Backend.CPU, "only ${availableBytes / MB} MB free, the GPU path needs ${size.bytes * GPU_RAM_FACTOR / MB}")
        val gpu = timing(Backend.VULKAN)
        val cpu = timing(Backend.CPU)
        if (gpu != null && cpu != null && gpu.ms > cpu.ms * PREFER_GPU)
            return Decision(Backend.CPU, "CPU measured faster (${cpu.ms} ms vs GPU ${if (gpu.lowerBound) ">" else ""}${gpu.ms} ms)")
        if (gpu != null && gpu.lowerBound && cpu == null)
            return Decision(Backend.CPU, "GPU took over ${gpu.ms} ms; measuring the CPU")
        return Decision(Backend.VULKAN, if (gpu == null) "GPU first, not yet measured" else "GPU measured ${gpu.ms} ms")
    }

    /** Time limit for a GPU calibration: no point waiting once it is clearly slower than the CPU. */
    fun gpuCalibrationLimit(): Long = timing(Backend.CPU)?.let { (it.ms * PREFER_GPU).toLong() + 1 } ?: GPU_CALIBRATION_MS

    fun needsCalibration(backend: Backend): Boolean = timing(backend)?.let {
        // A GPU lower bound is re-measured only when the CPU result says the GPU could still win.
        backend == Backend.VULKAN && it.lowerBound && timing(Backend.CPU)?.let { cpu -> it.ms <= cpu.ms * PREFER_GPU } == true
    } ?: true

    /** Written before a GPU load and committed synchronously, so a native crash leaves it behind. */
    fun beginGpuAttempt() { gpuHealth = GpuHealth.TRYING }

    fun gpuVerified() { gpuHealth = GpuHealth.OK }

    /** An attempt that was cancelled (not crashed) tells us nothing; forget it. */
    fun resetGpuAttempt() { gpuHealth = GpuHealth.UNTESTED }

    fun gpuFailed(reason: String) {
        Log.w(TAG, "GPU disabled for ${size.label} on this build: $reason")
        prefs.edit().putString("$key|gpu", GpuHealth.FAILED.name).putString("$key|gpuWhy", reason).commit()
    }

    fun recordCalibration(backend: Backend, ms: Long?, limitMs: Long) {
        prefs.edit().putLong("$key|${backend.name}|ms", ms ?: limitMs)
            .putBoolean("$key|${backend.name}|lb", ms == null).apply()
    }

    override fun toString() = "gpu=$gpuHealth${gpuFailure?.let { " ($it)" }.orEmpty()} " +
        "vulkanMs=${timing(Backend.VULKAN)} cpuMs=${timing(Backend.CPU)}"

    @Suppress("DEPRECATION")
    private fun versionCode(): Long = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
    }.getOrDefault(0L)

    companion object {
        private const val TAG = "DandroidAgent"
        private const val MB = 1_048_576L
        /** VK_API_VERSION_1_2 — ggml's Vulkan backend needs 1.2. */
        private const val VULKAN_1_2 = 0x402000
        /** Measured: the 0.8B on Vulkan holds ~1.1 GB of GPU buffers plus ~0.5 GB resident on top of the files. */
        private const val GPU_RAM_FACTOR = 2.5
        /** Vulkan wins ties and anything up to 15% slower: it leaves the CPU free for the phone. */
        private const val PREFER_GPU = 1.15
        /** A first GPU calibration slower than this is cut off and the CPU is measured instead. */
        const val GPU_CALIBRATION_MS = 30_000L
        const val CPU_CALIBRATION_MS = 180_000L
    }
}
