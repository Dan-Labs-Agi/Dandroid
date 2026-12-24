package com.dash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dash.control.CustomConversation
import com.dash.control.CustomTask
import com.dash.control.DashForeground
import com.dash.control.DashWindows
import com.dash.control.LiveProvider
import com.dash.control.StepLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Debug builds only: starts one typed task from adb, the way "Type instead" does, and writes what
 * happened to `no_backup/gauntlet/<id>.json`. Only the adb shell can send it (the manifest asks for
 * DUMP). The task still runs in [DashForeground], so every action passes through its checks.
 *
 *     adb -s emulator-5554 shell am broadcast -n com.dandroid.debug/com.dash.GauntletReceiver \
 *         --es id t1 --es task "open settings"
 *     adb -s emulator-5554 shell run-as com.dandroid.debug cat no_backup/gauntlet/t1.json
 *
 * `--es stop 1` ends a running session, as the Stop button does.
 *
 * A voice session with a stand-in recogniser, for timing follow-up requests:
 * `--es voice 1` starts it, `--es id t2 --es say "open settings" [--ei final_ms 600]` speaks (the words
 * arrive as partial text, then as the final text [final_ms] later), `--es result t2` writes t2.json from
 * the step log so far.
 */
class GauntletReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (intent.hasExtra("stop")) { DashForeground.active?.end(); DashForeground.hear = null; listening = null; return }
        if (intent.hasExtra("voice")) {
            if (CustomEndpointSettings.seedFromBuild(app)) LiveProvider.choose(app, LiveProvider.CUSTOM)
            if (DashForeground.active != null || DashWindows.instance == null) return
            CustomConversation.active.clear()
            DashForeground.hear = { partial, done -> listening = partial to done; StepLog(app).add("gauntlet: listening"); ({ listening = null }) }
            app.startForegroundService(Intent(app, DashForeground::class.java).setAction(DashForeground.CUSTOM_VOICE))
            return
        }
        intent.getStringExtra("result")?.takeIf { ID.matches(it) }?.let { id ->
            val lines = runCatching { File(app.noBackupFilesDir, "steps.log").readLines() }.getOrDefault(emptyList())
            File(app.noBackupFilesDir, "gauntlet/$id.json").apply { parentFile!!.mkdirs() }
                .writeText(GauntletResult.parse(lines, "gauntlet: submit $id").put("id", id).toString(2))
            return
        }
        intent.getStringExtra("say")?.let { words ->
            val id = intent.getStringExtra("id")?.takeIf { ID.matches(it) } ?: return
            val (partial, done) = listening ?: return
            listening = null
            StepLog(app).add("gauntlet: submit $id")
            partial(words)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ done(words, null) }, intent.getIntExtra("final_ms", 600).toLong())
            return
        }
        val id = intent.getStringExtra("id")?.takeIf { ID.matches(it) } ?: return
        val task = intent.getStringExtra("task").orEmpty()
        val file = File(app.noBackupFilesDir, "gauntlet/$id.json").apply { parentFile!!.mkdirs() }
        fun write(result: JSONObject) = file.writeText(result.put("id", id).put("task", task).toString(2))
        // The same one-time setup MainActivity does on its first launch.
        if (CustomEndpointSettings.seedFromBuild(app)) LiveProvider.choose(app, LiveProvider.CUSTOM)
        // The same conditions MainActivity.runCustomTask checks before it starts the service.
        val rejected = when {
            DashForeground.active != null -> "busy"
            task.isBlank() || task.length > 1_000 || !CustomTask.allowed(task) -> "task_not_allowed"
            DashWindows.instance == null -> "controls_not_bound"
            LiveProvider.current(app) != LiveProvider.CUSTOM -> "custom_model_not_selected"
            else -> null
        }
        if (rejected != null) return write(JSONObject().put("state", "rejected").put("rejected", rejected))
        // Each run starts without the earlier runs' conversation.
        CustomConversation.active.clear()
        val log = File(app.noBackupFilesDir, "steps.log")
        val marker = "gauntlet: submit $id"
        StepLog(app).add(marker)
        write(JSONObject().put("state", "running"))
        var reason: String? = null
        var message: String? = null
        val earlier = DashForeground.onTaskEnded
        DashForeground.onTaskEnded = { ended, why, label -> reason = why; message = why ?: label; earlier?.invoke(ended, why, label) }
        try {
            app.startForegroundService(Intent(app, DashForeground::class.java)
                .setAction(DashForeground.CUSTOM_TASK).putExtra("task", task))
        } catch (e: RuntimeException) {
            DashForeground.onTaskEnded = earlier
            return write(JSONObject().put("state", "rejected").put("rejected", "start_failed: ${e.javaClass.simpleName}"))
        }
        scope.launch {
            val started = withTimeoutOrNull(10_000) { DashForeground.session.first { it != null } } != null
            if (started) DashForeground.session.first { it == null }
            DashForeground.onTaskEnded = earlier
            val lines = withContext(Dispatchers.IO) { runCatching { log.readLines() }.getOrDefault(emptyList()) }
            val result = GauntletResult.parse(lines, marker).put("state", "done").put("started", started)
            // Why the session ended as Dash reported it; null when the task ended normally.
            result.put("end_reason", reason ?: JSONObject.NULL).put("message", message ?: JSONObject.NULL)
            withContext(Dispatchers.IO) { write(result) }
        }
    }

    private companion object {
        val scope = CoroutineScope(Dispatchers.Main)
        val ID = Regex("[A-Za-z0-9_-]{1,40}")
        /** The open microphone of a stand-in voice session: where partial and final words go. */
        var listening: Pair<(String) -> Unit, (String?, com.dash.agent.voice.SpeechFailure?) -> Unit>? = null
    }
}

/** Turns the step-log lines of one run into numbers a script can compare. */
object GauntletResult {
    private val LINE = Regex("""^\d\d-\d\d (\d\d):(\d\d):(\d\d)\.(\d\d\d) (.*)$""")
    private val MODEL = Regex("""custom task: model (\d+) ms(?: \((.+?), server (\d+) ms\))?(?:, planned (\d+))?""")
    private val ACTION = Regex("""custom task: action (delivered|refused \((\w+)\)), act (\d+) ms""")
    private val SETTLE = Regex("""custom task: settle (\d+) ms""")
    private val SPEECH = Regex("""custom task: speech-final to first (model request|action delivered) (\d+) ms""")
    private const val DAY_MS = 86_400_000L

    /** [lines] is the whole step log; only what follows the last [marker] line counts. */
    fun parse(lines: List<String>, marker: String): JSONObject {
        val from = lines.indexOfLast { it.endsWith(" $marker") }
        val events = JSONArray()
        val modelMs = JSONArray()
        val refusals = JSONArray()
        val actionAt = ArrayList<Long>()
        var success = false
        var end: String? = null
        var last = 0L
        val speech = JSONObject()
        if (from >= 0) {
            val zero = clock(lines[from]) ?: 0L
            for (line in lines.drop(from + 1)) {
                val match = LINE.find(line) ?: continue
                val text = match.groupValues[5]
                if (text.startsWith("gauntlet: submit ")) break
                val at = ((clock(line)!! - zero) % DAY_MS + DAY_MS) % DAY_MS
                last = at
                val event = JSONObject().put("t_ms", at).put("line", text)
                MODEL.find(text)?.let {
                    event.put("kind", "model").put("ms", it.groupValues[1].toLong())
                    if (it.groupValues[3].isNotEmpty()) event.put("connection", it.groupValues[2]).put("server_ms", it.groupValues[3].toLong())
                    if (it.groupValues[4].isNotEmpty()) event.put("planned", it.groupValues[4].toInt())
                    modelMs.put(it.groupValues[1].toLong())
                }
                ACTION.find(text)?.let {
                    val refusal = it.groupValues[2]
                    event.put("kind", "action").put("ms", it.groupValues[3].toLong()).put("delivered", refusal.isEmpty())
                    if (refusal.isEmpty()) actionAt += at else { event.put("refusal", refusal); refusals.put(refusal) }
                }
                SPEECH.find(text)?.let { event.put("kind", "speech"); speech.put(it.groupValues[1].replace(' ', '_') + "_ms", it.groupValues[2].toLong()) }
                SETTLE.find(text)?.let { event.put("kind", "settle").put("ms", it.groupValues[1].toLong()) }
                when {
                    text == "custom task: model reported completion" -> { success = true; end = "completed" }
                    text == "custom task: model did not complete" -> end = "did_not_complete"
                    text == "custom task: timed out" -> end = "timed_out"
                    text == "custom task: stopped safely" -> end = "stopped_safely"
                    text.startsWith("custom session: stopped") -> end = end ?: "stopped"
                    !event.has("kind") && text.startsWith("custom task: ") -> end = end ?: "error: ${text.removePrefix("custom task: ")}"
                }
                events.put(event)
            }
        }
        return JSONObject()
            .put("success", success)
            .put("speech_final_to", speech)
            .put("end", end ?: "no_result")
            .put("first_action_ms", actionAt.firstOrNull() ?: JSONObject.NULL)
            .put("action_gaps_ms", JSONArray(actionAt.zipWithNext { a, b -> b - a }))
            .put("actions_delivered", actionAt.size)
            .put("model_ms", modelMs)
            .put("refusals", refusals)
            .put("total_ms", last)
            .put("events", events)
    }

    private fun clock(line: String): Long? = LINE.find(line)?.groupValues?.let {
        ((it[1].toLong() * 60 + it[2].toLong()) * 60 + it[3].toLong()) * 1000 + it[4].toLong()
    }
}
