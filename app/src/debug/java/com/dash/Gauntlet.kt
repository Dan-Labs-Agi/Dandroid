package com.dash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.dash.agent.ScreenReader
import com.dash.agent.safety.CloudGate
import com.dash.agent.safety.ScreenInfo
import com.dash.agent.vault.VaultFill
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
 * `--es nodes n1` writes the front window's raw nodes to n1.nodes, as Android has them cached and then again
 * with each one refreshed. Send it during a session: outside one, Android does not keep the cache up to date.
 *
 * A voice session with a stand-in recogniser, for timing follow-up requests:
 * `--es voice 1` starts it, `--es id t2 --es say "open settings" [--ei final_ms 600]` speaks (the words
 * arrive as partial text, then as the final text [final_ms] later), `--es result t2` writes t2.json from
 * the step log so far.
 */
class GauntletReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (intent.hasExtra("stop")) { DashForeground.active?.end(); DashForeground.hear = null; DashForeground.onScreen = null; listening = null; return }
        if (intent.hasExtra("voice")) {
            if (CustomEndpointSettings.seedFromBuild(app)) LiveProvider.choose(app, LiveProvider.CUSTOM)
            if (DashForeground.active != null || DashWindows.instance == null) return
            CustomConversation.active.clear()
            DashForeground.hear = { partial, done -> listening = partial to done; StepLog(app).add("gauntlet: listening"); ({ listening = null }) }
            app.startForegroundService(Intent(app, DashForeground::class.java).setAction(DashForeground.CUSTOM_VOICE))
            return
        }
        // `--es listen X --es audio clip.pcm [--es hints "Spotify|Swiggy"] [--ei max 5] [--ez ondevice false]`:
        // Android's recogniser hears a 16 kHz mono 16-bit clip from no_backup/gauntlet/ in place of the
        // microphone, so recogniser settings can be compared on the same audio.
        intent.getStringExtra("listen")?.takeIf { ID.matches(it) }?.let { id ->
            val dir = File(app.noBackupFilesDir, "gauntlet")
            val clip = File(dir, intent.getStringExtra("audio")?.takeIf { ID.matches(it.substringBeforeLast('.')) } ?: return)
            val out = File(dir, "$id.heard")
            val began = android.os.SystemClock.elapsedRealtime()
            val heard = JSONObject().put("partials", 0)
            fun end(key: String, value: Any) =
                out.writeText(heard.put(key, value).put("ms", android.os.SystemClock.elapsedRealtime() - began).toString())
            runCatching {
                val onDevice = intent.getBooleanExtra("ondevice", true)
                val recognizer = if (onDevice) android.speech.SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
                    else android.speech.SpeechRecognizer.createSpeechRecognizer(app)
                recognizer.setRecognitionListener(object : android.speech.RecognitionListener {
                    override fun onResults(results: android.os.Bundle) {
                        end("results", JSONArray(results.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf<String>()))
                        recognizer.destroy()
                    }
                    override fun onError(error: Int) { end("error", error); recognizer.destroy() }
                    override fun onPartialResults(partial: android.os.Bundle) {
                        heard.put("partials", heard.getInt("partials") + 1)
                        partial.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                            ?.let { heard.put("last_partial", it) }
                        if (!heard.has("first_partial_ms")) heard.put("first_partial_ms", android.os.SystemClock.elapsedRealtime() - began)
                    }
                    override fun onReadyForSpeech(params: android.os.Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rms: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() { heard.put("end_of_speech_ms", android.os.SystemClock.elapsedRealtime() - began) }
                    override fun onEvent(type: Int, params: android.os.Bundle?) = Unit
                })
                val ask = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, intent.getStringExtra("language") ?: java.util.Locale.getDefault().toLanguageTag())
                    .putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(android.speech.RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    .putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, intent.getIntExtra("max", 1))
                    .putExtra(android.speech.RecognizerIntent.EXTRA_AUDIO_SOURCE,
                        android.os.ParcelFileDescriptor.open(clip, android.os.ParcelFileDescriptor.MODE_READ_ONLY))
                    .putExtra(android.speech.RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
                    .putExtra(android.speech.RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(android.speech.RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
                intent.getStringExtra("hints")?.let {
                    ask.putStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(it.split('|')))
                }
                recognizer.startListening(ask)
            }.onFailure { end("failed", it.javaClass.simpleName + ": " + it.message) }
            return
        }
        // `--es model terra|deepseek`: point the same harness at the reference model or back. Keys come from the build.
        // Experiment only: the length of a sequence tap's touch, until the app restarts.
        if (intent.getIntExtra("tap_ms", 0) > 0) com.dash.control.DashForeground.sequenceTapMs = intent.getIntExtra("tap_ms", 20).toLong()
        // `--es script <base64 of one model reply per line>`: the replies are given in order in the model's place, so a
        // whole request runs with no network and the same result every time. `--es script off` ends it. A reply may
        // name a control instead of numbering it: "ref":"@Plus" becomes the ref of the control called Plus on the
        // screen in that request, or -1 when there is none, which Dash refuses like any bad ref.
        intent.getStringExtra("script")?.let { text ->
            val replies = if (text == "off") null
                else String(android.util.Base64.decode(text, android.util.Base64.DEFAULT)).lines().filter { it.isNotBlank() }.iterator()
            DashForeground.script = replies?.let {
                { input ->
                    val reply = synchronized(it) { if (it.hasNext()) it.next() else throw com.dash.control.LiveError("The script has no more replies.") }
                    val controls = JSONObject(input).getJSONObject("untrusted_screen").getJSONArray("controls")
                    Regex("\"@([^\"]*)\"").replace(reply) { name ->
                        (0 until controls.length()).map(controls::getJSONObject)
                            .firstOrNull { c -> c.getString("label") == name.groupValues[1] }?.getInt("ref")?.toString() ?: "-1"
                    }
                }
            }
        }
        intent.getStringExtra("model")?.let { which ->
            val done = runCatching {
                when (which) {
                    "terra" -> CustomEndpointSettings.replace(app, "https://openrouter.ai/api/v1", "openai/gpt-6.1-terra", BuildConfig.OPENROUTER_API_KEY)
                    "deepseek" -> CustomEndpointSettings.replace(app, "https://api.fireworks.ai/inference/v1",
                        "accounts/fireworks/routers/deepseek-v4p1-flash-1214-ultrafast", BuildConfig.FIREWORKS_API_KEY)
                    else -> error("unknown model")
                }
            }
            File(app.noBackupFilesDir, "gauntlet").apply { mkdirs() }.resolve("model.set")
                .writeText(if (done.isSuccess) which else "failed: ${done.exceptionOrNull()?.javaClass?.simpleName}")
            return
        }
        intent.getStringExtra("screen")?.takeIf { ID.matches(it) }?.let { id ->
            val ax = DashWindows.instance ?: return
            File(app.noBackupFilesDir, "gauntlet/$id.screen").apply { parentFile!!.mkdirs() }
                .writeText(runCatching { com.dash.agent.ScreenReader.read(ax).texts.joinToString("\n") }.getOrDefault(""))
            return
        }
        intent.getStringExtra("nodes")?.takeIf { ID.matches(it) }?.let { id ->
            val out = File(app.noBackupFilesDir, "gauntlet/$id.nodes").apply { parentFile!!.mkdirs(); delete() }
            val ax = DashWindows.instance ?: return out.writeText("Dash Controls is off")
            scope.launch(Dispatchers.Default) {
                out.writeText(runCatching { GauntletNodes.dump(ax) }.getOrElse { "failed: ${it.javaClass.simpleName}" })
            }
            return
        }
        intent.getStringExtra("result")?.takeIf { ID.matches(it) }?.let { id ->
            DashForeground.onScreen = null
            val lines = runCatching { File(app.noBackupFilesDir, "steps.log").readLines() }.getOrDefault(emptyList())
            File(app.noBackupFilesDir, "gauntlet/$id.json").apply { parentFile!!.mkdirs() }
                .writeText(GauntletResult.parse(lines, "gauntlet: submit $id").put("id", id).toString(2))
            return
        }
        intent.getStringExtra("say")?.let { words ->
            val id = intent.getStringExtra("id")?.takeIf { ID.matches(it) } ?: return
            val (partial, done) = listening ?: return
            listening = null
            // StepLog starts a new file past 200 KB. Mid-run that would take this run's marker and lines with it.
            File(app.noBackupFilesDir, "steps.log").let { if (it.length() > 100_000) it.delete() }
            StepLog(app).add("gauntlet: submit $id")
            DashForeground.onScreen = GauntletScreens(File(app.noBackupFilesDir, "gauntlet/$id.screens").apply { parentFile!!.mkdirs(); delete() })::add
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
        if (log.length() > 100_000) log.delete()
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

/** The front window's raw nodes, for finding out why a text on the screen is missing from what Dash reads. */
internal object GauntletNodes {
    private const val MAX_NODES = 1500

    suspend fun dump(ax: DashWindows): String {
        val out = StringBuilder("session running: ${DashForeground.active != null}\n")
        for (refresh in listOf(false, true)) {
            out.append(if (refresh) "== refreshed\n" else "== normal\n")
            val root = ScreenReader.root(ax) ?: return REFUSED
            val texts = ArrayList<String>()
            var secret = false
            val pending = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            var seen = 0
            while (pending.isNotEmpty() && seen++ < MAX_NODES) {
                val node = pending.removeFirst()
                val line = JSONObject()
                if (refresh) line.put("refreshed", node.refresh())
                if (ScreenReader.secret(node)) secret = true
                fun text(key: String, value: CharSequence?) { value?.toString()?.let { line.put(key, it); texts += it } }
                line.put("class", node.className?.toString())
                text("text", node.text)
                text("desc", node.contentDescription)
                text("state", node.stateDescription)
                text("hint", node.hintText)
                line.put("id", node.viewIdResourceName).put("important", node.isImportantForAccessibility)
                    .put("visible", node.isVisibleToUser).put("selected", node.isSelected)
                    .put("editable", node.isEditable).put("clickable", node.isClickable || node.isLongClickable)
                    .put("bounds", Rect().also(node::getBoundsInScreen).toShortString())
                out.append(line).append('\n')
                for (i in 0 until node.childCount) node.getChild(i)?.let(pending::addLast)
            }
            val dumped = ScreenInfo(root.packageName?.toString(), texts, secretVisible = secret, readable = pending.isEmpty())
            if (!allowed(ScreenReader.read(ax), dumped, SystemClock.elapsedRealtime(), VaultFill.lastFillAt)) return REFUSED
        }
        return out.toString()
    }

    /**
     * The rule for sending a screen to the model, for both what the reader sees and what was [dumped]: that also
     * holds nodes the reader skips and text newer than the reader's.
     */
    suspend fun allowed(read: ScreenInfo, dumped: ScreenInfo, now: Long, lastFill: Long?) = read.pkg == dumped.pkg &&
        listOf(read, dumped).all { CloudGate.judge(now, lastFill) { it } == CloudGate.Sensitivity.NOT_SENSITIVE }

    private const val REFUSED = "refused: this screen is private or could not be read in full"
}

/** Turns the step-log lines of one run into numbers a script can compare. */
/**
 * Each different screen Dash read during one gauntlet request, a line of JSON each with its time, so a scorer can
 * judge every page Dash really saw. Debug builds only; the harness pulls the file and deletes it.
 */
class GauntletScreens(private val file: File, private val max: Long = 2_000_000, private val now: () -> Long = SystemClock::elapsedRealtime) {
    private var last: Pair<String, List<String>>? = null
    @Synchronized fun add(app: String, shown: List<String>) {
        if (last == app to shown || file.length() >= max) return
        last = app to shown
        // A file that cannot be written must not end the request being scored.
        runCatching { file.appendText(JSONObject().put("ms", now()).put("app", app).put("texts", JSONArray(shown)).toString() + "\n") }
    }
}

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
                if (text == "custom task: local rule, no model request") event.put("kind", "local")
                when {
                    text == "custom task: model reported completion" || text == "custom task: local rule reported completion" -> { success = true; end = "completed" }
                    text == "custom task: model did not complete" || text == "custom task: local rule did not complete" -> end = "did_not_complete"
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
