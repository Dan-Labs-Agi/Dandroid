package com.dash.control

import android.os.SystemClock
import android.util.Log
import com.dash.agent.Action
import com.dash.agent.ActionParser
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
        const val SETTLE_MS = 500L
        /** Time for a new picture to be sampled before the model answers from the old one. */
        const val SEEN_MS = 1_000L
        const val STALLED_MS = 6_000L
        const val MAX_NUDGES = 3
        const val NUDGE = "This is the screen now. Continue the task, or call finish if it is done."
        const val REPEATED = "Not repeated: your last tap here already worked. Check the newest picture. If the task is done, " +
            "go on or call finish. If it really needs another tap, call tap again."
        const val PRIVATE = "The screen is private or can't be read, so you can't see or use it. Ask the owner to continue by hand."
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
    /** The window in the last picture the model got, or null when the current screen was withheld. */
    @Volatile private var window: Long? = null
    @Volatile protected var closed = false
        private set

    protected abstract fun sendPicture(jpeg: ByteArray)
    /** [jpeg] is the current screen, or null while it is private. */
    protected abstract fun sendTask(text: String, jpeg: ByteArray?)
    /** [jpeg] is the screen after the action, or null if there is none to show. */
    protected abstract fun sendResult(call: GeminiProtocol.Event.Call, problem: String?, jpeg: ByteArray?)

    override fun started() {
        scope.launch {
            look()
            // A task sent with the first picture runs before the model has seen it, and it acts blind.
            if (host.task.isNotEmpty()) {
                sendTask(host.task, look())
                waitingSince = SystemClock.elapsedRealtime()
            }
            while (true) {
                delay(PICTURE_MS)
                val jpeg = look()
                if (host.task.isNotEmpty()) nudge(jpeg)
            }
        }
        scope.launch {
            for (call in calls) {
                waitingSince = null
                nudges = 0
                perform(call)
                waitingSince = SystemClock.elapsedRealtime()
            }
        }
    }

    /** Sometimes the model ends its turn without finishing. Nobody is talking to it in a typed task, so ask. */
    private fun nudge(jpeg: ByteArray?) {
        val since = waitingSince ?: return
        if (SystemClock.elapsedRealtime() - since < STALLED_MS) return
        if (nudges++ == MAX_NUDGES) return host.finish("$name stopped responding")
        waitingSince = SystemClock.elapsedRealtime()
        sendTask(NUDGE, jpeg)
    }

    protected fun called(call: GeminiProtocol.Event.Call) { calls.trySend(call) }

    /** The owner spoke over the reply: drop what was queued, not the touch already under way. */
    protected fun interrupted() {
        while (true) {
            val queued = calls.tryReceive().getOrNull() ?: break
            sendResult(queued, "The owner interrupted. Listen before you act.", null)
        }
    }

    private suspend fun look(): ByteArray? = looking.withLock {
        delay(lookedAt + PICTURE_MS - SystemClock.elapsedRealtime())
        val picture = host.picture()
        window = picture?.window
        if (picture != null) {
            sendPicture(picture.jpeg)
            lookedAt = SystemClock.elapsedRealtime()
        }
        picture?.jpeg
    }

    private suspend fun perform(call: GeminiProtocol.Event.Call) {
        val request = try { GeminiProtocol.request(call.name, call.args) }
            catch (e: ActionParser.Invalid) { return sendResult(call, e.message ?: "Invalid call", null) }
        when (request) {
            is GeminiProtocol.Request.Finish -> {
                sendResult(call, null, null)
                host.finish(if (request.success || host.task.isEmpty()) null
                    else request.summary.ifBlank { "$name couldn’t finish the task" })
            }
            is GeminiProtocol.Request.Act -> {
                val seen = window
                // Leaving a private screen is fine; touching what the model can't see is not.
                val leaving = request.action == Action.Home || request.action == Action.Back || request.action == Action.Wait
                val problem = when {
                    seen == null && !leaving -> PRIVATE
                    taps.holdBack(call) -> REPEATED
                    else -> host.act(request.action, request.note, seen ?: -1).problem.also { if (it != null) taps.forget() }
                }
                Log.i("Dash", "$name ${call.name}: ${if (problem == null) "done" else "refused"}")
                // Answer only once the picture shows what the action did.
                delay(SETTLE_MS)
                val jpeg = look()
                if (jpeg != null) delay(SEEN_MS)
                sendResult(call, problem, jpeg)
            }
        }
    }

    override fun close() {
        closed = true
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
    private var insisted = false

    fun holdBack(call: GeminiProtocol.Event.Call): Boolean {
        if (call.name == "wait") return false
        if (call.name != "tap") {
            forget()
            return false
        }
        val x = call.args.getInt("x")
        val y = call.args.getInt("y")
        val same = last?.let { (oldX, oldY) -> kotlin.math.abs(x - oldX) <= NEAR && kotlin.math.abs(y - oldY) <= NEAR } == true
        if (same && !insisted) {
            insisted = true
            return true
        }
        if (!same) {
            last = x to y
            insisted = false
        }
        return false
    }

    fun forget() {
        last = null
        insisted = false
    }
}
