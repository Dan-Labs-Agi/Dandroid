package com.dandroid.agent

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.util.Log
import com.dandroid.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Keeps Sico in memory only while Offline is chosen. Online frees it: the model is unloaded
 * and the QVAC worker process is stopped, so its memory goes back to the phone. The files stay on disk.
 *
 * Loading is GPU-first (see [BackendPolicy]): Vulkan is loaded, then proven by a real run that the
 * engine reports as executed on the GPU, then timed once against the CPU. Any GPU failure — at load,
 * at verification or mid-task — drops to the CPU and is remembered for this phone build.
 */
object LocalModel {
    private const val TAG = "DandroidAgent"
    private const val WORKER = ":qvac_worker"

    sealed interface State {
        data object Off : State
        data class Loading(val percent: Int) : State
        /** Verifying where the model runs and, once per phone build, timing GPU against CPU. */
        data object Tuning : State
        data object Ready : State
        data class Failed(val reason: String) : State
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Loads and releases never overlap, so a release can't kill a worker that a newer load is using.
    private val gate = Mutex()
    private var loading: Deferred<SicoExecutor>? = null

    @Volatile var state: State = State.Off
        private set

    /** Where the loaded model runs, for the UI and logs: "GPU (Vulkan)" or "CPU". */
    @Volatile var backend: Backend? = null
        private set

    private fun set(next: State) {
        if (state == next) return
        state = next
        main.post { MainActivity.update() }
    }

    /** Offline is chosen: start loading in the background if it isn't loaded or loading yet. */
    fun warm(context: Context) {
        // Don't loop on a broken load; Start retries it.
        if (state is State.Failed) return
        val files = ModelFiles.find(context) ?: return
        start(context.applicationContext, files)
    }

    /**
     * Waits for the model, starting the load if needed. The returned executor survives a GPU failure
     * mid-task by reloading on the CPU and retrying the step, and pauses while the phone is too hot.
     */
    suspend fun ready(context: Context, files: ModelFiles.Found, report: (String) -> Unit = {}): Executor {
        start(context.applicationContext, files).await()
        return Resilient(context.applicationContext, files, report)
    }

    @Synchronized
    private fun start(context: Context, files: ModelFiles.Found, calibrate: Boolean = true): Deferred<SicoExecutor> {
        loading?.let { if (!it.isCompleted || it.getCompletionExceptionOrNull() == null) return it }
        set(State.Loading(0))
        return scope.async {
            gate.withLock {
                try {
                    loadBest(context, files, calibrate).also { set(State.Ready) }
                } catch (e: Throwable) {
                    if (e !is CancellationException) {
                        Log.e(TAG, "Sico failed to load", e)
                        set(State.Failed(e.message ?: e.javaClass.simpleName))
                    }
                    throw e
                }
            }
        }.also { loading = it }
    }

    private suspend fun loadBest(context: Context, files: ModelFiles.Found, calibrate: Boolean): SicoExecutor {
        val policy = BackendPolicy(context, files.size)
        val monitor = DeviceMonitor(context)
        val decision = policy.choose(monitor.availableBytes())
        Log.i(TAG, "Backend for ${files.size.label}: ${decision.backend} — ${decision.reason} [$policy] ${monitor.snapshot()}")
        if (decision.backend == Backend.VULKAN) tryGpu(context, files, policy, calibrate)?.let { return it }
        return loadCpu(context, files, policy, calibrate)
    }

    /** Null means "use the CPU"; the reason is already recorded in [policy]. */
    private suspend fun tryGpu(context: Context, files: ModelFiles.Found, policy: BackendPolicy, calibrate: Boolean): SicoExecutor? {
        val before = policy.gpuHealth
        policy.beginGpuAttempt()
        val model = SicoExecutor(context, SicoTuning.VULKAN_DEFAULT)
        try {
            model.load(files) { set(State.Loading(it)) }
            set(State.Tuning)
            // Loading is not proof: only a finished run the engine attributes to the GPU counts.
            val check = model.verify()
            if (!check.onGpu) {
                policy.gpuFailed("the engine ran on ${check.device ?: "an unknown device"}, not the GPU")
                discard(context, model)
                return null
            }
            policy.gpuVerified()
            if (calibrate && policy.needsCalibration(Backend.VULKAN)) {
                val limit = policy.gpuCalibrationLimit()
                policy.recordCalibration(Backend.VULKAN, model.calibrate(limit), limit)
                val next = policy.choose(DeviceMonitor(context).availableBytes())
                if (next.backend != Backend.VULKAN) {
                    Log.i(TAG, "Leaving the GPU: ${next.reason}")
                    discard(context, model)
                    return null
                }
            }
            backend = Backend.VULKAN
            return model
        } catch (e: CancellationException) {
            // Switched to Online mid-load: that says nothing about the GPU.
            if (policy.gpuHealth == BackendPolicy.GpuHealth.TRYING) restore(policy, before)
            withContext(NonCancellable) { discard(context, model) }
            throw e
        } catch (e: Throwable) {
            policy.gpuFailed("load failed: ${e.message ?: e.javaClass.simpleName}")
            discard(context, model)
            return null
        }
    }

    private fun restore(policy: BackendPolicy, before: BackendPolicy.GpuHealth) = when (before) {
        BackendPolicy.GpuHealth.OK -> policy.gpuVerified()
        else -> policy.resetGpuAttempt()
    }

    private suspend fun loadCpu(context: Context, files: ModelFiles.Found, policy: BackendPolicy, calibrate: Boolean): SicoExecutor {
        val free = DeviceMonitor(context).availableBytes()
        if (free < files.size.bytes * CPU_RAM_FACTOR)
            throw IllegalStateException("Not enough free memory for the on-device model (${free / 1_048_576} MB free)")
        val model = SicoExecutor(context, SicoTuning.CPU_DEFAULT)
        try {
            model.load(files) { set(State.Loading(it)) }
            set(State.Tuning)
            model.verify() // also warms the CPU path
            if (calibrate && policy.needsCalibration(Backend.CPU))
                policy.recordCalibration(Backend.CPU, model.calibrate(BackendPolicy.CPU_CALIBRATION_MS), BackendPolicy.CPU_CALIBRATION_MS)
            backend = Backend.CPU
            return model
        } catch (e: Throwable) {
            withContext(NonCancellable) { model.close() }
            throw e
        }
    }

    /** Close the model and stop the worker, so GPU memory and any bad driver state go with it. */
    private suspend fun discard(context: Context, model: SicoExecutor) {
        withContext(NonCancellable) { model.close() }
        stopWorker(context)
        delay(300)
    }

    /** GPU failed mid-task: unload, reload on the CPU (no calibration, a task is waiting) and hand it back. */
    private suspend fun fallBackToCpu(context: Context, files: ModelFiles.Found): SicoExecutor {
        val old = synchronized(this) { loading.also { loading = null } }
        gate.withLock {
            val model = old?.takeIf { it.isCompleted && it.getCompletionExceptionOrNull() == null }?.getCompleted()
            model?.let { discard(context, it) } ?: stopWorker(context)
            backend = null
        }
        return start(context, files, calibrate = false).await()
    }

    /** Online is chosen: drop the model from memory and stop the worker. Safe to call repeatedly. */
    fun release(context: Context) {
        val app = context.applicationContext
        val pending = synchronized(this) { loading.also { loading = null } }
        if (pending == null && !workerRunning(app)) return
        set(State.Off)
        backend = null
        scope.launch {
            pending?.cancelAndJoin()
            gate.withLock {
                val model = pending?.takeIf { it.isCompleted && it.getCompletionExceptionOrNull() == null }?.getCompleted()
                withContext(NonCancellable) { model?.close() }
                stopWorker(app)
            }
            Log.i(TAG, "Sico released")
        }
    }

    /** The executor the agent loop sees. */
    private class Resilient(
        private val context: Context,
        private val files: ModelFiles.Found,
        private val report: (String) -> Unit,
    ) : Executor {
        private val monitor = DeviceMonitor(context)
        private val power = context.getSystemService(PowerManager::class.java)!!

        override suspend fun predict(task: String, history: List<String>, screenshot: File): Prediction {
            coolDown()
            val model = current()
            return try {
                model.predict(task, history, screenshot).also { log(model, it) }
            } catch (e: ActionParser.Invalid) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (model.tuning.backend != Backend.VULKAN) throw e
                BackendPolicy(context, files.size).gpuFailed("inference failed: ${e.message ?: e.javaClass.simpleName}")
                Log.w(TAG, "GPU step failed, retrying on the CPU", e)
                report("Switching the on-device model to the CPU…")
                val cpu = withContext(Dispatchers.IO) { fallBackToCpu(context, files) }
                cpu.predict(task, history, screenshot).also { log(cpu, it) }
            }
        }

        private suspend fun current(): SicoExecutor = synchronized(LocalModel) { loading }?.await()
            ?: start(context, files).await()

        /**
         * Inference is the hottest thing this app does. At SEVERE it waits for the phone to cool,
         * at CRITICAL or after [MAX_COOL_MS] it stops the task rather than push the phone further.
         */
        private suspend fun coolDown() {
            var waited = 0L
            while (true) {
                val status = power.currentThermalStatus
                if (status < PowerManager.THERMAL_STATUS_SEVERE) {
                    // MODERATE: a short breather between steps lowers the duty cycle.
                    if (status == PowerManager.THERMAL_STATUS_MODERATE) delay(MODERATE_PAUSE_MS)
                    return
                }
                if (status >= PowerManager.THERMAL_STATUS_CRITICAL || waited >= MAX_COOL_MS)
                    throw IllegalStateException("The phone is too hot. Stopped to let it cool down.")
                Log.w(TAG, "Thermal status $status, pausing: ${monitor.snapshot()}")
                report("The phone is warm. Cooling down…")
                delay(COOL_POLL_MS)
                waited += COOL_POLL_MS
            }
        }

        private fun log(model: SicoExecutor, p: Prediction) {
            Log.i(TAG, "perf backend=${model.tuning.backend} engine=${p.device} step=${p.ms}ms | ${monitor.snapshot()}")
            if (model.tuning.backend == Backend.VULKAN && p.device != null && !p.device.equals("gpu", true))
                Log.w(TAG, "Vulkan model reported a ${p.device} run")
        }
    }

    private fun workers(context: Context) = context.getSystemService(ActivityManager::class.java)
        ?.runningAppProcesses.orEmpty().filter { it.processName == context.packageName + WORKER }

    private fun workerRunning(context: Context) = workers(context).isNotEmpty()

    private fun stopWorker(context: Context) = workers(context).forEach { Process.killProcess(it.pid) }

    /** Free RAM needed for a CPU load, as a multiple of the files' size (weights are mmapped). */
    private const val CPU_RAM_FACTOR = 1.3
    private const val MODERATE_PAUSE_MS = 3_000L
    private const val COOL_POLL_MS = 5_000L
    private const val MAX_COOL_MS = 60_000L
}
