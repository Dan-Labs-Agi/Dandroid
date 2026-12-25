package com.dash.control

import com.dash.agent.Action
import com.dash.agent.ActionParser
import com.dash.agent.Plan
import com.dash.agent.Press
import com.dash.agent.Stage
import com.dash.agent.safety.BrainContract
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Base64

internal const val GEMINI_LIVE_SESSION_MODEL = "gemini-live-1"

/** Gemini Live Interactions messages. No Android, network or session state, so it can be unit tested. */
internal object GeminiProtocol {
    /** The data channel takes 64 KiB messages, and base64 adds a third. */
    const val MAX_JPEG = 48_000

    /**
     * The screen after an action: its picture and buttons, or the [problem] that kept it back.
     * [done] is what a plan did on the way there.
     */
    class Shown(val jpeg: ByteArray? = null, val buttons: List<String> = emptyList(), val problem: String? = null,
                val done: List<String> = emptyList()) {
        fun after(done: List<String>) = Shown(jpeg, buttons, problem, done)
    }

    sealed interface Event {
        data class Call(val id: String, val name: String, val args: JSONObject) : Event
        data object Interrupted : Event
        /** The interaction is over on the server. */
        data class Ended(val failed: Boolean) : Event
        data class Problem(val code: String) : Event
        data object Other : Event
    }

    /** What a function call asks for. */
    sealed interface Request {
        /** [button] names what to touch, or is empty. */
        data class Act(val action: Action, val note: String, val button: String) : Request
        data class Run(val plan: Plan) : Request
        data class Finish(val success: Boolean, val summary: String) : Request
    }

    fun create(voice: Boolean): JSONObject = JSONObject()
        .put("model", GEMINI_LIVE_SESSION_MODEL)
        .put("store", false)
        .put("system_instruction", instructions(voice))
        .put("tools", tools(voice))
        .put("generation_config", JSONObject().put("thinking_level", "low")
            .put("speech_config", JSONArray().put(JSONObject().put("voice", "Fola").put("language", "en-US"))))

    fun instructions(voice: Boolean) = BrainContract.SYSTEM_GUARD + "\n\n" +
        "You operate an Android phone for its owner with the functions provided. You get a new picture of the " +
        "screen about once a second and after each action. " +
        "Coordinates run from 0 to 1000 across the picture: x from left to right, y from top to bottom. " +
        "Always aim for the center of what you want to touch, and give the button's name exactly as shown: the phone " +
        "then finds that button itself. Results list the buttons on the screen now, with their positions and whether " +
        "a switch is on. Use only the part in quotes as the name. An icon without a name in the list has none: leave the name empty. Call one function at a time, wait for its result, then " +
        "check the newest picture before the next one. Tap a text field before typing in it. If an action fails " +
        "twice, try another way. Never pay, transfer money, or enter a PIN, password or one-time code: ask the owner " +
        "to do that part. If a result says the screen is private, stop and ask the owner to continue by hand. " +
        "Always work with run_plan when a task takes more than one step. It is much faster, because the phone goes from " +
        "stage to stage by itself: each stage starts the moment its buttons appear, with one named cursor per button. " +
        "Plan ahead through screens you have not seen yet, using the names such an app normally shows. If a guess is " +
        "wrong the plan stops there and you see the screen. To search in an app: stage 1 open_app, stage 2 press " +
        "Search, stage 3 press the search box with type_text and press_enter. Then look at the results and choose. Keep anything that sends, posts, deletes, buys or calls out of plans, and " +
        "use tap for it. If a plan stops, read what was done and continue from there: never repeat a finished part. " +
        "Open apps with open_app, never by looking for their icon. " +
        if (voice) "The owner's speech is the task. Wait for a request before you act. Speak briefly: say what you are " +
            "about to do in a few words, and say when it is done. Call finish only when the owner says to stop."
        else "The typed message is the task. Do not ask questions. Call finish as soon as it is done or cannot be done."

    fun tools(voice: Boolean): JSONArray {
        val note = "note" to string("What this does, in a few words, naming the button or field")
        val button = "button" to string("The exact name of the button, icon or field, from the newest list or picture. Empty if it has none")
        val x = "x" to number("0 (left) to 1000 (right)")
        val y = "y" to number("0 (top) to 1000 (bottom)")
        return JSONArray()
            .put(function("tap", "Tap a button, or a point.", button, x, y, note))
            .put(function("open_app", "Open an app by its name. Use run_plan instead if you know what comes next.",
                "app" to string("The app's name, such as Spotify"), note))
            .put(function("run_plan", "Do several steps in one go: open apps, press named buttons with one cursor each, type and search.",
                "stages" to stages(), "note" to string("What the whole plan does, in a few words")))
            .put(function("double_tap", "Double-tap a button, or a point.", button, x, y, note))
            .put(function("long_press", "Touch and hold a button, or a point.", button, x, y, note))
            .put(function("swipe", "Drag from one point to another.",
                "from_x" to number("Start x"), "from_y" to number("Start y"),
                "to_x" to number("End x"), "to_y" to number("End y"), note))
            .put(function("scroll", "Show more content in one direction.",
                "direction" to string("Where the hidden content is").put("enum", JSONArray(listOf("up", "down", "left", "right"))), note))
            .put(function("type_text", "Type into the focused text field.", "text" to string("The exact text"), note))
            .put(function("press_enter", "Press Enter on the keyboard.", note))
            .put(function("go_back", "Go back.", note))
            .put(function("go_home", "Go to the home screen.", note))
            .put(function("wait", "Wait a second for the screen to change.", note))
            .put(function("finish", if (voice) "End the session. Only when the owner asks to stop." else "End the task.",
                "success" to JSONObject().put("type", "boolean").put("description", "Whether the task was completed"),
                "summary" to string("One short sentence for the owner")))
    }

    private fun stages(): JSONObject {
        fun list(description: String, max: Int, item: JSONObject) = JSONObject().put("type", "array")
            .put("description", description).put("minItems", 1).put("maxItems", max).put("items", item)
        fun fields(vararg all: Pair<String, JSONObject>) =
            JSONObject().apply { all.forEach { (key, schema) -> put(key, schema) } }
        val press = JSONObject().put("type", "object").put("required", JSONArray(listOf("cursor", "button"))).put("properties", fields(
            "cursor" to string("Short name shown on this cursor, such as Milk"),
            "button" to string("The exact name of the button"),
            "x" to number("0 (left) to 1000 (right). Needed when several buttons have this name"),
            "y" to number("0 (top) to 1000 (bottom)"),
            "set" to string("For a switch or checkbox: what it should end up as").put("enum", JSONArray(listOf("on", "off")))))
        return list("Stages run in order. Each waits for the one before it", Plan.MAX_STAGES, JSONObject().put("type", "object")
            .put("properties", fields(
                "open_app" to string("First open this app, by name"),
                "presses" to list("Then press these buttons together", Plan.MAX_CURSORS, press),
                "type_text" to string("Then type exactly this into the focused field"),
                "press_enter" to JSONObject().put("type", "boolean").put("description", "Then press Enter. Only works in search fields"),
                "expect" to string("Text that shows this stage worked, if you know it"))))
    }

    private fun string(description: String) = JSONObject().put("type", "string").put("description", description)
    private fun number(description: String) = JSONObject().put("type", "integer").put("description", description)
    private fun function(name: String, description: String, vararg fields: Pair<String, JSONObject>) = JSONObject()
        .put("type", "function").put("name", name).put("description", description)
        .put("parameters", JSONObject().put("type", "object")
            .put("properties", JSONObject().apply { fields.forEach { (key, schema) -> put(key, schema) } })
            .put("required", JSONArray(fields.map { it.first })))

    fun text(value: String): String = JSONObject().put("event_type", "input")
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", value))).toString()

    fun picture(jpeg: ByteArray): String = JSONObject().put("event_type", "input.video.append")
        .put("mime_type", "image/jpeg").put("data", Base64.getEncoder().encodeToString(jpeg)).toString()

    /** What a function call returns. The buttons matter most: the picture can arrive after the model moves on. */
    fun outcome(problem: String?, screen: Shown): JSONObject =
        (if (problem == null) JSONObject().put("ok", true) else JSONObject().put("error", problem)).apply {
            screen.problem?.let { put("screen", it) }
            if (screen.done.isNotEmpty()) put("done", JSONArray(screen.done))
            if (screen.buttons.isNotEmpty()) put("buttons", JSONArray(screen.buttons))
        }

    /** A typed message has no other place for the buttons. */
    fun withButtons(text: String, screen: Shown) =
        if (screen.buttons.isEmpty()) text else "$text\n\nButtons on the screen now:\n" + screen.buttons.joinToString("\n")

    fun result(call: Event.Call, problem: String?, screen: Shown = Shown()): String = JSONObject().put("event_type", "function_result")
        .put("call_id", call.id).put("name", call.name).put("is_error", problem != null)
        .put("result", outcome(problem, screen)).toString()

    fun complete(): String = JSONObject().put("event_type", "interaction.complete").toString()

    /** One message may carry one event or a batch. Throws [JSONException] when it is neither. */
    fun parse(message: String): List<Event> {
        val batch = if (message.trimStart().startsWith("[")) JSONArray(message) else {
            val body = JSONObject(message)
            if (body.has("event_type")) JSONArray().put(body) else body.getJSONArray("events")
        }
        return (0 until batch.length()).map { event(batch.getJSONObject(it)) }
    }

    private fun event(body: JSONObject): Event = when (body.getString("event_type")) {
        "function_call" -> Event.Call(body.getString("call_id"), body.getString("name"),
            when (val args = body.opt("arguments")) {
                is JSONObject -> args
                is String -> JSONObject(args.ifBlank { "{}" })
                else -> JSONObject()
            })
        "output.interrupted" -> Event.Interrupted
        "interaction.completed" -> Event.Ended(failed = false)
        "interaction.cancelled" -> Event.Ended(failed = true)
        "interaction.status_update" -> when (body.optString("status")) {
            "completed" -> Event.Ended(failed = false)
            "failed", "cancelled" -> Event.Ended(failed = true)
            else -> Event.Other
        }
        "error" -> Event.Problem(code(body.optJSONObject("error") ?: body))
        else -> Event.Other
    }

    /** Error text can echo the request, so only a bare identifier is kept for logs and the user. */
    private fun code(error: JSONObject) =
        error.opt("code")?.toString()?.takeIf { Regex("[A-Za-z0-9_.-]{1,64}").matches(it) } ?: "unknown"

    /** Throws [ActionParser.Invalid] for anything off-schema; nothing is guessed. */
    fun request(name: String, args: JSONObject): Request {
        if (name == "finish") return Request.Finish(args.optBoolean("success", false), args.optString("summary").take(300))
        if (name == "run_plan") return Request.Run(plan(args))
        if (name == "open_app") {
            val app = args.optString("app").trim().take(60).ifEmpty { throw ActionParser.Invalid("Which app?") }
            return Request.Run(Plan(listOf(Stage(open = app)), args.optString("note").trim().take(120)))
        }
        val action = JSONObject()
        fun point(key: String, x: String, y: String) = action.put(key, JSONArray().put(args.opt(x)).put(args.opt(y)))
        when (name) {
            "tap" -> { action.put("action_type", "click"); point("coordinate", "x", "y") }
            "double_tap", "long_press" -> { action.put("action_type", name); point("coordinate", "x", "y") }
            "swipe" -> {
                action.put("action_type", "drag")
                point("start_coordinate", "from_x", "from_y")
                point("end_coordinate", "to_x", "to_y")
            }
            // Gemini names the side to reveal. Sideways, Action.Scroll names the way the finger moves.
            "scroll" -> action.put("action_type", "scroll").put("direction", when (val side = args.optString("direction", "missing")) {
                "left" -> "right"
                "right" -> "left"
                else -> side
            })
            "type_text" -> action.put("action_type", "input_text").put("text", args.optString("text"))
            "press_enter" -> action.put("action_type", "keyboard_enter")
            "go_back" -> action.put("action_type", "navigate_back")
            "go_home" -> action.put("action_type", "navigate_home")
            "wait" -> action.put("action_type", "wait")
            else -> throw ActionParser.Invalid("Unknown function")
        }
        return Request.Act(ActionParser.action(action), args.optString("note").trim().take(120),
            args.optString("button").trim().take(200))
    }

    private fun plan(args: JSONObject): Plan {
        fun wrong(why: String): Nothing = throw ActionParser.Invalid(why)
        fun items(from: JSONObject, key: String, max: Int): List<JSONObject> {
            val list = from.optJSONArray(key) ?: wrong("Missing $key")
            if (list.length() !in 1..max) wrong("Use 1 to $max $key")
            return (0 until list.length()).map { list.optJSONObject(it) ?: wrong("Invalid $key") }
        }
        return Plan(items(args, "stages", Plan.MAX_STAGES).map { stage ->
            val open = stage.optString("open_app").trim().take(60)
            val type = stage.optString("type_text").take(500)
            val enter = stage.optBoolean("press_enter", false)
            val alone = open.isNotEmpty() || type.isNotEmpty() || enter
            val empty = !stage.has("presses") || stage.optJSONArray("presses")?.length() == 0
            val presses = (if (alone && empty) emptyList() else items(stage, "presses", Plan.MAX_CURSORS)).mapIndexed { i, press ->
                val button = press.optString("button").trim().take(200).ifEmpty { wrong("Every press needs a button name") }
                val at = if (!press.has("x") && !press.has("y")) null else {
                    val x = press.opt("x") as? Int
                    val y = press.opt("y") as? Int
                    if (x == null || y == null || x !in 0..1000 || y !in 0..1000) wrong("Invalid position")
                    x to y
                }
                Press(press.optString("cursor").trim().take(16).ifEmpty { "${i + 1}" }, button, at, when (press.optString("set")) {
                    "" -> null
                    "on" -> true
                    "off" -> false
                    else -> wrong("set must be on or off")
                })
            }
            if (presses.map { it.cursor }.toSet().size != presses.size) wrong("Give each cursor in a stage its own name")
            Stage(presses, stage.optString("expect").trim().take(100), open, type, enter)
        }, args.optString("note").trim().take(120))
    }

    /** A user-facing reason for a failed HTTP call. The body is only searched, never shown. */
    fun httpProblem(status: Int, body: String): String = when {
        status == 401 || status == 403 || "API_KEY_INVALID" in body -> "Gemini rejected the API key"
        status == 429 -> "Gemini’s usage limit is reached. Try again later"
        status == 404 -> "This Gemini key can’t use $GEMINI_LIVE_SESSION_MODEL"
        else -> "Gemini couldn’t start a session (HTTP $status)"
    }
}
