package com.dandroid.agent

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.tether.qvac.sdk.*
import io.tether.qvac.sdk.barekit.AndroidServiceTransport
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * Engine settings for QVAC's llama.cpp backend. Null leaves QVAC's default.
 * Defaults are tuned for mid-range CPU-only phones (measured on a MediaTek mt6835, docs/benchmark.md).
 */
data class SicoTuning(
    /** "cpu" or "gpu". QVAC picks the GPU by default on most Android phones; Mali is usually slower. */
    val device: String? = "cpu",
    val threads: Int? = null,
    val threadsBatch: Int? = null,
    val cpuMask: String? = null,
    val imageMaxTokens: Int? = null,
    val contextTokens: Int = 4096,
) {
    override fun toString() = "device=$device threads=$threads/$threadsBatch mask=$cpuMask img=$imageMaxTokens ctx=$contextTokens"
}

/** Runs Sico-GUI on the phone through QVAC. Load once, then call [predict] per step. */
class SicoExecutor(private val context: Context, private val tuning: SicoTuning = SicoTuning()) : Executor {
    companion object {
        private const val TAG = "DandroidAgent"
        private const val ENGINE = "llamacpp-completion"
        // A summary plus one tool call is well under this; generation also stops at </tool_call>.
        private const val MAX_TOKENS = 160L
    }

    private var client: QvacClient? = null
    private var modelId: String? = null

    val loaded get() = modelId != null

    suspend fun load(files: ModelFiles.Found, progress: (Int) -> Unit = {}) {
        if (loaded) return
        val started = SystemClock.elapsedRealtime()
        val qvac = client ?: QvacClient(AndroidServiceTransport.connect(context)).also { client = it }
        val config = buildJsonObject {
            put("ctxSize", tuning.contextTokens)
            put("projectionModelSrc", files.projector.absolutePath)
            tuning.device?.let { put("device", it) }
            tuning.threads?.let { put("threads", it) }
            tuning.threadsBatch?.let { put("threadsBatch", it) }
            tuning.cpuMask?.let { put("cpuMask", it); put("cpuMaskBatch", it) }
            tuning.imageMaxTokens?.let { put("imageMaxTokens", it) }
        }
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
        Log.i(TAG, "Sico loaded in ${SystemClock.elapsedRealtime() - started} ms ($tuning)")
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
        try {
            run.tokens.takeWhile { token ->
                text.append(token)
                "</tool_call>" !in text
            }.collect()
        } finally {
            if ("</tool_call>" in text) runCatching { run.cancel() }
        }
        val raw = if ("</tool_call>" in text) text.toString() else runCatching { run.final.await().rawFullText }
            .getOrDefault(text.toString())
        val ms = SystemClock.elapsedRealtime() - started
        Log.i(TAG, "Sico step in $ms ms: ${raw.substringAfterLast("</think>").trim().take(300)}")
        return Prediction(ActionParser.parse(raw), ActionParser.summary(raw), raw, ms)
    }

    suspend fun close() {
        val qvac = client ?: return
        client = null
        modelId?.let { runCatching { qvac.models.unload(it) } }
        modelId = null
        runCatching { qvac.close() }
    }
}
