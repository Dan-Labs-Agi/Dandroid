package com.dash.control

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * What Dash learned on this phone: for a request that finished, the actions that got it there. One small
 * file in the app's private storage, which Android keeps apart for each user and never backs up. Nothing
 * here is sent anywhere except as a hint inside the next request for the same thing, to the same model.
 * The file holds a hash of the request and not its words, no typed text, and no label from any screen:
 * a tapped label is kept as a hash ([mark]), and is shown again only while that same label is on the
 * screen in front. The name of an app that was opened is kept. A route is a hint from screen labels, so it is untrusted: it permits nothing.
 */
internal class Routes(private val file: File, private val owner: String = "",
                      private val now: () -> Long = System::currentTimeMillis) {
    /** [owner]: the endpoint and model the routes were learned with. Another one never sees them. */
    constructor(context: Context, owner: String = "") : this(File(context.noBackupFilesDir, "routes.json"), owner)

    /** The same words, from the same app, for the same model: nothing looser, so "turn on" never meets "turn off". */
    fun key(app: String, task: String): String {
        val said = task.lowercase().replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), " ").trim().replace(CustomTask.POLITE, "").trim()
        return hash("$owner\n$app\n$said")
    }

    /** What a route keeps of a tapped [label]: enough to know it again on a screen. Its words are not written, though someone holding the file could test a guess. */
    fun mark(key: String, label: String): String = hash("$key\n$label").take(16)

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /** The reviewer's untried proposal when there is one, else the route that ran. */
    fun hint(key: String): List<String>? = synchronized(LOCK) {
        runCatching {
            load().optJSONObject(key)?.let { it.optJSONArray("try") ?: it.getJSONArray("steps") }?.let { steps -> List(minOf(steps.length(), MAX_STEPS)) { steps.getString(it) } }
        }.getOrNull()
    }

    /**
     * How a run with this [key] ended. [steps] is what ran when it finished and may be kept, null when it
     * failed or was stopped. A stored route that was not matched or beaten gets a strike, and two remove it.
     * An untried proposal does not survive a run that failed or came out longer: it goes, the route it was
     * made from stays. A full disk or a damaged entry loses the memory, never the request: nothing is thrown.
     */
    fun record(key: String, steps: List<String>?) {
        synchronized(LOCK) {
            runCatching {
                val all = load()
                val old = all.optJSONObject(key)
                val fresh = steps?.let { JSONObject().put("steps", JSONArray(it)).put("fails", 0).put("used", now()) }
                if (fresh != null && (old == null || steps.size <= (old.optJSONArray("steps")?.length() ?: Int.MAX_VALUE))) all.put(key, fresh)
                else if (old == null) return
                else if (old.has("try")) { old.remove("try"); if (!old.has("steps")) all.remove(key) }
                else if (old.optInt("fails") == 0) old.put("fails", 1)
                else if (fresh != null) all.put(key, fresh) else all.remove(key)
                save(all)
            }
        }
    }

    /** A shorter route the reviewer proposed for [key]. Untried: it is a hint until a run confirms or drops it. */
    fun propose(key: String, steps: List<String>) {
        synchronized(LOCK) {
            runCatching {
                val all = load()
                // A newer run may have confirmed something as short already: a late proposal must not displace it.
                if ((all.optJSONObject(key)?.optJSONArray("steps")?.length() ?: Int.MAX_VALUE) <= steps.size) return
                all.put(key, (all.optJSONObject(key) ?: JSONObject().put("fails", 0)).put("try", JSONArray(steps)).put("used", now()))
                save(all)
            }
        }
    }

    private fun save(all: JSONObject) {
        while (all.length() > MAX_ROUTES) all.remove(all.keys().asSequence().minByOrNull { all.getJSONObject(it).getLong("used") })
        file.writeText(all.toString())
    }

    /** False when the file is still there. */
    fun clear(): Boolean = synchronized(LOCK) { file.delete() || !file.exists() }

    /** A missing or damaged file is an empty memory. Routes nobody used for 30 days are forgotten. */
    private fun load(): JSONObject = runCatching {
        JSONObject(file.readText()).also { all ->
            val old = all.keys().asSequence().filter { all.getJSONObject(it).optLong("used") < now() - KEEP_MS }.toList()
            old.forEach(all::remove)
            // Forgotten means gone from the phone, not only skipped.
            if (old.isNotEmpty()) file.writeText(all.toString())
        }
    }.getOrElse { JSONObject() }

    private companion object {
        /** Every Routes reads and writes the one file, so they share one lock. */
        val LOCK = Any()
        const val MAX_ROUTES = 100
        const val MAX_STEPS = 60
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
    }
}
