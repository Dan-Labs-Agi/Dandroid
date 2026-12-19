package com.dandroid.agent

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import com.dandroid.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps Sico in memory only while Offline is chosen. Online frees it: the model is unloaded
 * and the QVAC worker process is stopped, so its ~1.6 GB goes back to the phone. The files stay on disk.
 */
object LocalModel {
    private const val TAG = "DandroidAgent"
    private const val WORKER = ":qvac_worker"

    sealed interface State {
        data object Off : State
        data class Loading(val percent: Int) : State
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

    /** Waits for the model, starting the load if needed. */
    suspend fun ready(context: Context, files: ModelFiles.Found): SicoExecutor =
        start(context.applicationContext, files).await()

    @Synchronized
    private fun start(context: Context, files: ModelFiles.Found): Deferred<SicoExecutor> {
        loading?.let { if (!it.isCompleted || it.getCompletionExceptionOrNull() == null) return it }
        set(State.Loading(0))
        return scope.async {
            gate.withLock {
                val model = SicoExecutor(context)
                try {
                    model.load(files) { set(State.Loading(it)) }
                    set(State.Ready)
                    model
                } catch (e: Throwable) {
                    withContext(NonCancellable) { model.close() }
                    if (e !is CancellationException) {
                        Log.e(TAG, "Sico failed to load", e)
                        set(State.Failed(e.message ?: e.javaClass.simpleName))
                    }
                    throw e
                }
            }
        }.also { loading = it }
    }

    /** Online is chosen: drop the model from memory and stop the worker. Safe to call repeatedly. */
    fun release(context: Context) {
        val app = context.applicationContext
        val pending = synchronized(this) { loading.also { loading = null } }
        if (pending == null && !workerRunning(app)) return
        set(State.Off)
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

    private fun workers(context: Context) = context.getSystemService(ActivityManager::class.java)
        ?.runningAppProcesses.orEmpty().filter { it.processName == context.packageName + WORKER }

    private fun workerRunning(context: Context) = workers(context).isNotEmpty()

    private fun stopWorker(context: Context) = workers(context).forEach { Process.killProcess(it.pid) }
}
