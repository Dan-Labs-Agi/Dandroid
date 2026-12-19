package com.dandroid.agent

import android.content.Context
import java.io.File

/**
 * Sico-GUI weights live in the app's private files directory (readable by QVAC's worker process).
 * During development, scripts/push-model.sh copies them there over adb.
 *
 * Only Sico-GUI-0.8B is supported: Q4_K_M weights with a Q8_0 vision projector, sized to fit a
 * mid-range Mali GPU with room to spare.
 */
object ModelFiles {
    enum class Size(
        val label: String,
        /** Directory under files/models. */
        val dir: String,
        val model: String,
        val projector: String,
        /** Weights + projector, for the memory check before a load. */
        val bytes: Long,
    ) {
        SICO_0_8B("Sico-GUI-0.8B", "sico-0.8b", "Sico-GUI-0.8B-Q4_K_M.gguf", "mmproj-Q8_0.gguf", 505_121_216L + 115_923_680L),
    }

    val ORDER = listOf(Size.SICO_0_8B)

    data class Found(val size: Size, val model: File, val projector: File)

    fun directory(context: Context) = File(context.filesDir, "models")

    fun find(context: Context, size: Size): Found? {
        val dir = File(directory(context), size.dir)
        val model = File(dir, size.model)
        val projector = File(dir, size.projector)
        return if (model.isFile && model.length() > 0 && projector.isFile && projector.length() > 0)
            Found(size, model, projector) else null
    }

    fun find(context: Context): Found? = ORDER.firstNotNullOfOrNull { find(context, it) }
}
