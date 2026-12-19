package com.dandroid.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Where llama.cpp runs Sico. Only these two; OpenCL and others are never requested. */
enum class Backend { VULKAN, CPU }

/**
 * Engine settings for QVAC's llama.cpp backend. Null leaves QVAC's default.
 * See docs/sico-gpu.md for the measurements behind the defaults.
 */
data class SicoTuning(
    val backend: Backend = Backend.VULKAN,
    /** Layers on the GPU. Null lets QVAC fit as many as memory allows (all of them for Sico on 6 GB phones). */
    val gpuLayers: Int? = null,
    /** Run the vision projector (image encoder) on the GPU too. Only meaningful with [Backend.VULKAN]. */
    val projectorOnGpu: Boolean = true,
    val flashAttention: Boolean? = null,
    /** KV cache element type, e.g. "q8_0". Null keeps f16. */
    val kvCacheType: String? = null,
    val threads: Int? = null,
    val threadsBatch: Int? = null,
    val cpuMask: String? = null,
    val batchSize: Int? = null,
    val ubatchSize: Int? = null,
    val imageMaxTokens: Int? = null,
    val contextTokens: Int = 4096,
    /**
     * Reuse the longest prompt prefix already in the KV cache (the system prompt and task), so a step
     * only processes what changed. Measured by the `cacheTokens` stat.
     */
    val sharePrefix: Boolean = false,
    /** "mmap" keeps weights in the page cache, which Android can reclaim; the QVAC default. */
    val loadMode: String? = null,
    /** 0 error … 3 debug. 2 makes llama.cpp log device and offload details for verification. */
    val verbosity: Int? = null,
) {
    /** The modelConfig QVAC receives. Vulkan is named explicitly so QVAC never picks OpenCL on its own. */
    fun config(projectorPath: String): JsonObject = buildJsonObject {
        put("ctxSize", contextTokens)
        put("projectionModelSrc", projectorPath)
        when (backend) {
            Backend.VULKAN -> {
                put("device", "gpu")
                putJsonArray("backend") { add("vulkan") }
                gpuLayers?.let { put("gpuLayers", it) }
                put("mmprojUseGpu", projectorOnGpu)
            }
            // device=cpu alone. Adding gpuLayers=0 / mmprojUseGpu=false here aborted llama.cpp's graph
            // reserve for qwen35 (ggml_reshape_2d) on the test phone, taking the worker down.
            Backend.CPU -> put("device", "cpu")
        }
        flashAttention?.let { put("flashAttention", it) }
        kvCacheType?.let { put("cacheTypeK", it); put("cacheTypeV", it) }
        threads?.let { put("threads", it) }
        threadsBatch?.let { put("threadsBatch", it) }
        cpuMask?.let { put("cpuMask", it); put("cpuMaskBatch", it) }
        batchSize?.let { put("batchSize", it) }
        ubatchSize?.let { put("ubatchSize", it) }
        imageMaxTokens?.let { put("imageMaxTokens", it) }
        loadMode?.let { put("loadMode", it) }
        if (sharePrefix) put("cacheShareAcrossKeys", true)
        verbosity?.let { put("verbosity", it) }
    }

    override fun toString() = buildString {
        append(backend.name.lowercase())
        if (backend == Backend.VULKAN) append(" layers=${gpuLayers ?: "auto"} mmproj=${if (projectorOnGpu) "gpu" else "cpu"}")
        flashAttention?.let { append(" fa=$it") }
        kvCacheType?.let { append(" kv=$it") }
        if (threads != null || threadsBatch != null) append(" threads=$threads/$threadsBatch")
        cpuMask?.let { append(" mask=$it") }
        if (batchSize != null || ubatchSize != null) append(" batch=$batchSize/$ubatchSize")
        imageMaxTokens?.let { append(" img=$it") }
        append(" ctx=$contextTokens")
        if (sharePrefix) append(" prefix")
    }

    companion object {
        /** Production defaults per backend; the benchmark (docs/sico-gpu.md) picks these. */
        val VULKAN_DEFAULT = SicoTuning(backend = Backend.VULKAN)
        val CPU_DEFAULT = SicoTuning(backend = Backend.CPU)
    }
}
