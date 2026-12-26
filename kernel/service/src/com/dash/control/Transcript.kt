package com.dash.control

import android.content.Context
import com.dash.BuildConfig
import com.dash.agent.Action
import com.dash.agent.safety.Place
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * What was heard, asked, answered and done, one JSON object a line, for finding out why a request went
 * wrong. Debug builds only: a release build passes no [dir] and nothing is written. It stays in the app's
 * private storage, and a write that fails never reaches the request. Read it with
 * `adb shell run-as com.dandroid.debug cat no_backup/session.jsonl`.
 */
internal class Transcript(private val dir: File?, private val secret: (String) -> Boolean = { false }) {
    /** [secret]: whether a text holds the endpoint key, which has no shape the other checks would know. */
    constructor(context: Context, secret: (String) -> Boolean) :
        this(if (BuildConfig.DEBUG) context.noBackupFilesDir else null, secret)

    /** Every string is free text and is checked here; numbers and flags are written as they are. */
    @Synchronized fun add(event: String, vararg fields: Pair<String, Any?>) {
        val dir = dir ?: return
        runCatching {
            val line = buildJsonObject {
                put("at", System.currentTimeMillis())
                put("event", event)
                for ((name, value) in fields) when (value) {
                    null -> Unit
                    is Number -> put(name, value)
                    is Boolean -> put(name, value)
                    else -> put(name, clean(value.toString()))
                }
            }
            val file = File(dir, "session.jsonl")
            if (file.length() > MAX_BYTES) file.renameTo(File(dir, "session.1.jsonl"))
            file.appendText("$line\n")
        }
    }

    /** A model's reply. What it asks Dash to type is kept only as a length. */
    fun reply(text: String) {
        if (dir == null) return
        add("reply", "text" to runCatching {
            TYPED.replace(text) { "\"text\":\"(${it.groupValues[1].length} chars)\"" }
        }.getOrNull())
    }

    /**
     * One action and how it went. [hidden]: a private or payment screen, of which nothing is kept. A field may be
     * named by what is in it, so neither typed text nor a field's name is written.
     */
    fun action(move: CustomDecision.Move, hidden: Boolean, outcome: String) {
        if (dir == null) return
        val typed = (move.action as? Action.InputText)?.text?.length
        val label = if (hidden || typed != null || move.target?.place == Place.FIELD) null
            else move.target?.label ?: move.name ?: (move.action as? Action.OpenApp)?.name
        add("action", "type" to move.action.javaClass.simpleName, "label" to label, "typed" to typed, "outcome" to outcome)
    }

    private fun clean(text: String): String =
        if (CustomTask.allowed(text) && !secret(text)) DIGITS.replace(text, "####") else "[withheld]"

    private companion object {
        const val MAX_BYTES = 2_000_000L
        /** A one-time code, a phone or account number, however it is spaced. */
        val DIGITS = Regex("\\p{Nd}(?:[ -]?\\p{Nd}){3,}")
        /** The typed text of a reply, also of one that was cut short. */
        val TYPED = Regex("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"?")
    }
}
