package com.dandroid.agent

import android.content.Context
import java.io.File

/**
 * Sico-GUI weights live in the app's private files directory (readable by QVAC's worker process).
 * During development, scripts/push-model.sh copies them there over adb.
 */
object ModelFiles {
    const val MODEL = "Sico-GUI-2B-Q4_K_M.gguf"
    const val PROJECTOR = "mmproj-Q8_0.gguf"

    data class Found(val model: File, val projector: File)

    fun directory(context: Context) = File(context.filesDir, "models")

    fun find(context: Context): Found? {
        val dir = directory(context)
        val model = File(dir, MODEL)
        val projector = File(dir, PROJECTOR)
        return if (model.isFile && model.length() > 0 && projector.isFile && projector.length() > 0)
            Found(model, projector) else null
    }
}
