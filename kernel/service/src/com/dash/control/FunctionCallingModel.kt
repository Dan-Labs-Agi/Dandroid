package com.dash.control

import android.os.SystemClock
import android.util.Log
import com.dash.agent.Action
import com.dash.agent.ActionParser
import com.dash.agent.Elements
import com.dash.agent.PlanResult
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A general voice and vision model that uses the phone through function calls. This runs the loop:
 * send the screen about once a second, run each call after the phone's own checks, and answer it
 * once a picture shows the result. Subclasses only carry the messages.
 */
internal abstract class FunctionCallingModel(protected val host: LiveHost, private val name: String) : LiveModel {
    private companion object {
        /** Gemini samples one frame a second and silently drops faster ones. */
        const val PICTURE_MS = 1_050L
        /**
         * Time for a new picture to be sampled before the model answers from the old one. Short, because
         * the result already lists the buttons on the new screen.
         */
        const val SEEN_MS = 400L
        const val TRIES = 4
        const val RETRY_MS = 250L
        /** This many actions in a row without a picture means it isn't a passing problem. */
        const val MAX_MISSES = 3
        const val STALLED_MS = 6_000L
        /** Once it is working, the model answers a result in two or three seconds. */
        const val STALLED_AFTER_RESULT_MS = 4_000L
        const val MAX_NUDGES = 3
        const val NUDGE = "This is the screen now. Continue the task, or call finish if it is done."
        const val REPEATED = "Not repeated: your last tap here already worked. Check the newest picture. If the task is done, " +
            "go on or call finish. If it really needs another tap, call tap again."
        const val PRIVATE = "The screen is private, so you can't see or use it. Ask the owner to continue by hand."
        const val LATE = "The new picture isn't ready yet. Call wait to get it. The screen is not private."
        const val UNREADABLE = "The phone can't read this screen. Go back, or ask the owner to continue by hand."
        const val UNSEEN = "You had not seen this screen yet. Check the newest picture and try again."
    }

    override val streamsScreen = false
    override val speaks = true
    override val textOnly = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
        Log.w("Dash", "$name session failed", e)
        host.finish("Something went wrong with $name")
    })
    private val calls = Channel<GeminiProtocol.Event.Call>(Channel.UNLIMITED)
    private val looking = Mutex()
    private var lookedAt = 0L
    private val taps = RepeatTaps()
    /** When the model was last given a turn, or null while its call is running. */
    @Volatile private var waitingSince: Long? = null
    @Volatile private var nudges = 0
    /** True once a call has been answered. */
    @Volatile private var working = false
    /** The last picture the model got, or null when the current screen was withheld. */
    @Volatile private var seen: Picture? = null
    @Volatile private var private = false
    /** True while a call runs. It takes its own pictures, and spare ones would delay them. */
    @Volatile private var acting = false
    private var misses = 0
    /** The owner spoke, so a plan under way stops before its next press. */
    @Volatile private var interrupted = false
    private val steps = StepLog(host.context)
    @Volatile protected var closed = false
        private set

    protected abstract fun sendPicture(jpeg: ByteArray)
    protected abstract fun sendTask(text: String, screen: GeminiProtocol.Shown)
    /** [screen] is what the action led to. */
    protected abstract fun sendResult(call: GeminiProtocol.Event.Call, problem: String?, screen: GeminiProtocol.Shown)

    override fun started() {
        steps.add("--- $name started, ${if (host.task.isEmpty()) "voice" else "typed"}")
        scope.launch {
            look()
            // A task sent with the first picture runs before the model has seen it, and it acts blind.
            if (host.task.isNotEmpty()) {
                sendTask(host.task, look())
                waitingSince = SystemClock.elapsedRealtime()
            }
            while (true) {
                delay(PICTURE_MS)
                if (acting) continue
                val screen = look(tries = 1)
                if (host.task.isNotEmpty()) nudge(screen)
            }
        }
        scope.launch {
            for (call in calls) {
                waitingSince = null
                nudges = 0
                acting = true
                interrupted = false
                try { perform(call) } finally { acting = false }
                working = true
                waitingSince = SystemClock.elapsedRealtime()
            }
        }
    }

    /** Sometimes the model ends its turn without finishing. Nobody is talking to it in a typed task, so ask. */
    private fun nudge(screen: GeminiProtocol.Shown) {
        val since = waitingSince ?: return
        if (SystemClock.elapsedRealtime() - since < (if (working) STALLED_AFTER_RESULT_MS else STALLED_MS)) return
        if (nudges++ == MAX_NUDGES) return host.finish("$name stopped responding")
        waitingSince = SystemClock.elapsedRealtime()
        steps.add("nudged")
        sendTask(NUDGE, screen)
    }

    protected fun called(call: GeminiProtocol.Event.Call) { calls.trySend(call) }

    /** The owner spoke over the reply: drop what was queued and the rest of a plan, not the touch already under way. */
    protected fun interrupted() {
        interrupted = true
        while (true) {
            val queued = calls.tryReceive().getOrNull() ?: break
            sendResult(queued, "The owner interrupted. Listen before you act.", GeminiProtocol.Shown())
        }
    }

    /** Sends the current screen. A picture that fails is tried again, since most causes pass in a moment. */
    private suspend fun look(tries: Int = TRIES): GeminiProtocol.Shown = looking.withLock {
        repeat(tries) { turn ->
            delay(lookedAt + PICTURE_MS - SystemClock.elapsedRealtime())
            when (val look = host.picture()) {
                is Look.Shown -> {
                    val picture = look.picture
                    sendPicture(picture.jpeg)
                    lookedAt = SystemClock.elapsedRealtime()
                    seen = picture
                    private = false
                    misses = 0
                    return GeminiProtocol.Shown(picture.jpeg, Elements.describe(picture.elements))
                }
                Look.Private -> {
                    if (!private) steps.add("screen is private")
                    seen = null
                    private = true
                    return GeminiProtocol.Shown(problem = PRIVATE)
                }
                is Look.Missed -> {
                    steps.add("no picture: ${look.why}")
                    if (turn < tries - 1) delay(RETRY_MS)
                }
            }
        }
        private = false
        GeminiProtocol.Shown(problem = if (misses >= MAX_MISSES) UNREADABLE else LATE)
    }

    private suspend fun perform(call: GeminiProtocol.Event.Call) {
        val request = try { GeminiProtocol.request(call.name, call.args) }
            catch (e: ActionParser.Invalid) { return sendResult(call, e.message ?: "Invalid call", GeminiProtocol.Shown()) }
        when (request) {
            is GeminiProtocol.Request.Finish -> {
                steps.add("finish success=${request.success}")
                sendResult(call, null, GeminiProtocol.Shown())
                host.finish(if (request.success || host.task.isEmpty()) null
                    else request.summary.ifBlank { "$name couldn’t finish the task" })
            }
            is GeminiProtocol.Request.Run -> {
                val began = SystemClock.elapsedRealtime()
                val picture = seen
                taps.forget()
                val result = if (picture == null && request.plan.stages.first().open.isEmpty()) PlanResult(if (private) PRIVATE else UNSEEN, emptyList())
                    else host.run(request.plan, picture) { interrupted }
                val ran = SystemClock.elapsedRealtime() - began
                host.settle()
                val screen = look()
                if (screen.jpeg == null) misses++ else delay(SEEN_MS)
                steps.add("run_plan, ${request.plan.stages.size} stages: ${result.problem ?: "done"} ($ran ms; ${result.done.joinToString()})")
                sendResult(call, result.problem, screen.after(result.done))
            }
            is GeminiProtocol.Request.Act -> {
                val began = SystemClock.elapsedRealtime()
                // Leaving a private screen is fine; touching what the model can't see is not.
                val leaving = request.action == Action.Home || request.action == Action.Back || request.action == Action.Wait
                val problem = when {
                    seen == null && !leaving -> if (private) PRIVATE else UNSEEN
                    taps.holdBack(call) -> REPEATED
                    else -> host.act(request.action, request.note, request.button, seen).problem
                        .also { if (it != null) taps.forget() }
                }
                val acted = SystemClock.elapsedRealtime()
                // Answer only once the picture shows what the action did.
                host.settle()
                val screen = look()
                if (screen.jpeg == null) misses++ else delay(SEEN_MS)
                steps.add("${call.name}${request.button.ifEmpty { null }?.let { " \"$it\"" } ?: ""}: ${problem ?: "done"} " +
                    "(${acted - began} ms, then ${SystemClock.elapsedRealtime() - acted} ms; " +
                    "${screen.buttons.size} buttons, picture ${(screen.jpeg?.size ?: 0) / 1000} KB)")
                sendResult(call, problem, screen)
            }
        }
    }

    override fun close() {
        closed = true
        steps.add("--- ended")
        scope.cancel()
    }
}

/**
 * Gemini often repeats a tap that already worked, which turns a switch back off. This holds back the
 * first repeat so the model looks again; if it insists, that spot can be tapped freely.
 */
internal class RepeatTaps {
    private companion object { const val NEAR = 30 }
    private var last: Pair<Int, Int>? = null
    private var button = ""
    private var insisted = false

    fun holdBack(call: GeminiProtocol.Event.Call): Boolean {
        if (call.name == "wait") return false
        if (call.name != "tap") {
            forget()
            return false
        }
        val x = call.args.getInt("x")
        val y = call.args.getInt("y")
        val name = call.args.optString("button").trim()
        val same = name == button && last?.let { (oldX, oldY) -> kotlin.math.abs(x - oldX) <= NEAR && kotlin.math.abs(y - oldY) <= NEAR } == true
        if (same && !insisted) {
            insisted = true
            return true
        }
        if (!same) {
            last = x to y
            button = name
            insisted = false
        }
        return false
    }

    fun forget() {
        last = null
        insisted = false
    }
}
