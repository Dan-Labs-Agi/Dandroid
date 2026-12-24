package com.dandroid.agent

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Append-only record of one benchmark run, written on the phone so the numbers come from the run
 * itself and not from a summary written afterwards.
 *
 * One JSON object per line in filesDir/bench/<run>.jsonl:
 *   {"kind":"step","task":"...","step":3,"ms":1200,"prompt_tokens":900,"completion_tokens":40,
 *    "action":"Click(900,110)","summary":"...","hit":true,"repeat":false}
 *   {"kind":"task","task":"...","outcome":"Done","steps":4,"ms":8100,"tree":"..."}
 *
 * `hit` is false when a click or drag landed on coordinates with no accessibility node under them,
 * which is the hallucinated-element check. `repeat` is true when the action equals the previous one,
 * which is the loop check. Both are computed on the phone from the real tree.
 */
object Bench {
    private const val DIR = "bench"
    private var lastAction: String? = null

    /**
     * Prepares the file for a run. Never truncates: each task starts its own service instance with
     * the same run id, so wiping here would delete the previous task's lines. The runner removes the
     * file once, before the first task.
     */
    fun start(context: Context, run: String) {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val file = File(dir, "$run.jsonl")
        if (!file.exists()) file.createNewFile()
        lastAction = null
    }

    fun file(context: Context, run: String) = File(File(context.filesDir, DIR), "$run.jsonl")

    @Synchronized
    fun step(
        context: Context,
        run: String,
        task: String,
        step: Int,
        ms: Long,
        promptTokens: Int,
        completionTokens: Int,
        action: String,
        summary: String,
        hit: Boolean,
    ) {
        val repeat = action == lastAction
        lastAction = action
        val line = JSONObject()
            .put("kind", "step")
            .put("task", task)
            .put("step", step)
            .put("ms", ms)
            .put("prompt_tokens", promptTokens)
            .put("completion_tokens", completionTokens)
            .put("action", action)
            .put("summary", summary.take(200))
            .put("hit", hit)
            .put("repeat", repeat)
        append(context, run, line)
    }

    @Synchronized
    fun task(context: Context, run: String, task: String, outcome: String, steps: Int, ms: Long, tree: String) {
        val line = JSONObject()
            .put("kind", "task")
            .put("task", task)
            .put("outcome", outcome)
            .put("steps", steps)
            .put("ms", ms)
            .put("tree", tree.take(4000))
        append(context, run, line)
        lastAction = null
    }

    private fun append(context: Context, run: String, line: JSONObject) {
        runCatching {
            val dir = File(context.filesDir, DIR).apply { mkdirs() }
            File(dir, "$run.jsonl").appendText(line.toString() + "\n")
        }
    }
}
