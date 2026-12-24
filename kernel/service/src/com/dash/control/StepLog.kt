package com.dash.control

import android.content.Context
import com.dash.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What each step did, for finding out why a session went wrong: some phones drop an app's own log
 * lines. Debug builds only. It stays in the app's private storage and never holds typed text or
 * the model's words, only button names. Read it with
 * `adb shell run-as com.dandroid.debug cat no_backup/steps.log`.
 */
internal class StepLog(context: Context) {
    private companion object { const val MAX_BYTES = 200_000L }
    private val file = if (BuildConfig.DEBUG) File(context.noBackupFilesDir, "steps.log") else null
    private val clock = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized fun add(line: String) {
        val file = file ?: return
        runCatching {
            if (file.length() > MAX_BYTES) file.delete()
            file.appendText("${clock.format(Date())} ${line.replace('\n', ' ')}\n")
        }
    }
}
