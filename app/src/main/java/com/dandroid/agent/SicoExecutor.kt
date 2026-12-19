package com.dandroid.agent

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.tether.qvac.sdk.*
import io.tether.qvac.sdk.barekit.AndroidServiceTransport
import io.tether.qvac.sdk.generated.schema.ModelFitProbeModelStats
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Runs Sico-GUI on the phone through QVAC. Load once, [verify], then call [predict] per step. */
class SicoExecutor(private val context: Context, val tuning: SicoTuning = SicoTuning()) : Executor {
    companion object {
        private const val TAG = "DandroidAgent"
        private const val ENGINE = "llamacpp-completion"
        // A summary plus one tool call is well under this; generation also stops at </tool_call>.
        private const val MAX_TOKENS = 160L
        private const val WARMUP_TOKENS = 8L
    }

    /** What the engine reports after a real run — the proof of where Sico executes. */
    data class Verification(
        /** llama.cpp's own report for the run: "gpu" or "cpu". */
        val device: String?,
        /** Device pools the load placed weights on, e.g. "Vulkan0=612MB, CPU=88MB". */
        val placement: String,
        /** Layers the load offloaded to the GPU, when the fit probe reports it. */
        val gpuLayers: Long?,
        val tokensPerSecond: Double?,
        val ms: Long,
    ) {
        val onGpu get() = device.equals("gpu", ignoreCase = true)
    }

    private var client: QvacClient? = null
    private var modelId: String? = null
    var loadMs = 0L
        private set

    val loaded get() = modelId != null

    suspend fun load(files: ModelFiles.Found, progress: (Int) -> Unit = {}) {
        if (loaded) return
        val started = SystemClock.elapsedRealtime()
        val qvac = client ?: QvacClient(AndroidServiceTransport.connect(context)).also { client = it }
        val config = tuning.config(files.projector.absolutePath)
        qvac.models.loadWithProgress(files.model.absolutePath, ENGINE, "sico-gui", modelConfig = config).collect { event ->
            when (event) {
                is QvacProgressEvent.Progress -> progress(event.value.percentage.toInt())
                is QvacProgressEvent.Result -> {
                    val response = event.value
                    if (!response.success || response.modelId == null)
                        throw IllegalStateException("Sico failed to load: ${response.error}")
                    modelId = response.modelId
                }
            }
        }
        loadMs = SystemClock.elapsedRealtime() - started
        Log.i(TAG, "Sico ${files.size.label} loaded in $loadMs ms ($tuning)")
    }

    /**
     * One short text-only run that is allowed to finish, so the engine reports which device did the
     * work. Also compiles the Vulkan pipelines, so the first real step doesn't pay for that.
     */
    suspend fun verify(): Verification {
        val qvac = checkNotNull(client) { "Sico is not loaded" }
        val id = checkNotNull(modelId) { "Sico is not loaded" }
        val started = SystemClock.elapsedRealtime()
        val run = qvac.completion.run(id, listOf(QvacMessage.user("Reply with OK.")), options = QvacCompletionOptions(
            generation = QvacGenerationOptions(temperature = 0.0, predict = WARMUP_TOKENS, reasoningBudget = 0),
        ))
        val final = run.final.await()
        val ms = SystemClock.elapsedRealtime() - started
        val probe = runCatching { qvac.models.loadedInfo(id).info.fitProbe }.getOrNull()
        val placement = probe?.pools?.joinToString { "${it.id}=${(it.usedBytes / 1_048_576).toLong()}MB" }.orEmpty()
        val layers = probe?.models?.firstNotNullOfOrNull {
            (it.stats as? ModelFitProbeModelStats.ModelFitProbeLlamaStats)?.value?.gpuLayers
        }
        val stats = final.stats
        Log.i(TAG, "Sico verify: device=${stats?.backendDevice} placement=[$placement] gpuLayers=$layers " +
            "tps=${stats?.tokensPerSecond} in $ms ms; raw=${stats?.raw}")
        return Verification(stats?.backendDevice, placement, layers, stats?.tokensPerSecond, ms)
    }

    /**
     * Times prompt processing of Sico's real system prompt plus a typical task, the bulk of every
     * step's cost. Returns the elapsed ms, or null when it took longer than [limitMs] (the run is
     * cancelled, so a slow GPU costs at most [limitMs]).
     */
    suspend fun calibrate(limitMs: Long): Long? {
        val qvac = checkNotNull(client) { "Sico is not loaded" }
        val id = checkNotNull(modelId) { "Sico is not loaded" }
        val started = SystemClock.elapsedRealtime()
        val run = qvac.completion.run(id, listOf(
            QvacMessage.system(SicoPrompt.SYSTEM),
            QvacMessage.user(SicoPrompt.user("Open the Settings app and turn on Wi-Fi", listOf("Opened the app drawer"))),
        ), options = QvacCompletionOptions(
            generation = QvacGenerationOptions(temperature = 0.0, predict = 1L, reasoningBudget = 0),
        ))
        val final = withTimeoutOrNull(limitMs) { run.final.await() }
        if (final == null) {
            runCatching { run.cancel() }
            Log.i(TAG, "Sico calibrate (${tuning.backend}): over $limitMs ms, cancelled")
            return null
        }
        val ms = SystemClock.elapsedRealtime() - started
        Log.i(TAG, "Sico calibrate (${tuning.backend}): $ms ms, prompt=${final.stats?.promptTokens?.toLong()} " +
            "device=${final.stats?.backendDevice}")
        return ms
    }

    override suspend fun predict(task: String, history: List<String>, screenshot: File): Prediction {
        val qvac = checkNotNull(client) { "Sico is not loaded" }
        val id = checkNotNull(modelId) { "Sico is not loaded" }
        val started = SystemClock.elapsedRealtime()
        val messages = listOf(
            QvacMessage.system(SicoPrompt.SYSTEM),
            QvacMessage.user(listOf(
                QvacContentPart.Text(SicoPrompt.user(task, history)),
                QvacContentPart.Media(screenshot.absolutePath),
            )),
        )
        val run = qvac.completion.run(id, messages, options = QvacCompletionOptions(
            generation = QvacGenerationOptions(temperature = 0.0, predict = MAX_TOKENS, reasoningBudget = 0),
        ))
        // Act as soon as the tool call closes instead of waiting for the end of generation.
        val text = StringBuilder()
        var firstToken = 0L
        try {
            run.tokens.takeWhile { token ->
                if (firstToken == 0L) firstToken = SystemClock.elapsedRealtime() - started
                text.append(token)
                "</tool_call>" !in text
            }.collect()
        } finally {
            if ("</tool_call>" in text) runCatching { run.cancel() }
        }
        val closed = "</tool_call>" in text
        // A cancelled run still hands back its partial result, usually with stats; don't wait long for it.
        val final = withTimeoutOrNull(if (closed) 300L else 5_000L) {
            try { run.final.await() } catch (e: QvacCompletionCancelledException) { e.partial }
        }
        val raw = if (closed) text.toString() else final?.rawFullText ?: text.toString()
        val ms = SystemClock.elapsedRealtime() - started
        val device = final?.stats?.backendDevice
        val stats = final?.stats
        Log.i(TAG, "Sico step in $ms ms (first token $firstToken ms, device=$device, prompt=${stats?.promptTokens?.toLong()} " +
            "cached=${stats?.cacheTokens?.toLong()} tps=${stats?.tokensPerSecond}): " +
            raw.substringAfterLast("</think>").trim().take(300))
        return Prediction(ActionParser.parse(raw), ActionParser.summary(raw), raw, ms, device)
    }

    suspend fun close() {
        val qvac = client ?: return
        client = null
        modelId?.let { runCatching { qvac.models.unload(it) } }
        modelId = null
        runCatching { qvac.close() }
    }
}
