package com.dash.control

import android.content.Context
import com.dash.BuildConfig
import com.dash.ChatLogin
import com.dash.CustomEndpointSettings
import com.dash.GoogleAccount
import com.dash.agent.Action
import com.dash.agent.Element
import com.dash.agent.voice.GeminiVoice
import org.json.JSONObject
import org.webrtc.DataChannel

/**
 * One real-time model that can run a phone session over WebRTC. [DashPeer] owns the connection,
 * microphone and screen capture; everything a provider does its own way lives behind this.
 *
 * To add a model: implement this, then add one entry to [LiveProvider].
 */
internal interface LiveModel : AutoCloseable {
    /** False when the model brings its own connection and voice; [connect] then opens it. */
    val usesWebRtc: Boolean get() = true
    /** True sends the screen as an H.264 track. False means the model asks for [LiveHost.picture]s. */
    val streamsScreen: Boolean
    /** True plays the model's audio track in voice sessions. */
    val speaks: Boolean
    /** True when the model answers on a data channel it opens itself, with the same label as ours. */
    val opensChannel: Boolean get() = false
    /** True ends the session on a binary data channel message. */
    val textOnly: Boolean
    val channelLabel: String
    fun channelInit(): DataChannel.Init

    /** Trades our SDP offer for the model's answer, off the main thread. */
    suspend fun connect(offer: String): String
    /** The data channel is open. The model calls [LiveHost.activate] when it is ready for input. */
    fun opened() {}
    /** Screen capture, and the microphone in voice sessions, are running. */
    fun started() {}
    fun receive(message: String)
    /** An encoded video frame was sent. Only when [streamsScreen]. */
    fun frame(info: JSONObject) {}
    /** The user touched the screen, or the window in front changed. */
    fun interrupt() {}
    /** A last message to send before the connection closes. */
    fun goodbye(): String? = null
}

/** What a model may use of the phone. */
internal interface LiveHost {
    val context: Context
    /** The typed task, or empty for a voice session. */
    val task: String
    val handshakeMs: Int
    fun send(message: String)
    fun activate()
    fun finish(reason: String?, denied: Boolean = false, server: String? = null)
    /** Skydive's own commands, in picture pixels. */
    fun dispatch(method: String, params: JSONObject, done: (Boolean) -> Unit)
    /** The current screen, if it may leave the phone. */
    suspend fun picture(): Look
    /** Waits until the last action has stopped opening and closing windows. */
    suspend fun settle()
    /**
     * Runs one action after the safety checks, if the screen still matches [seen], the last picture the
     * model got. [button] is the name of what it wants to touch, or empty.
     */
    suspend fun act(action: Action, note: String, button: String, seen: Picture?): ActResult
}

/** One try at a picture of the screen. */
internal sealed interface Look {
    data class Shown(val picture: Picture) : Look
    /** The screen holds something that must not leave the phone. */
    data object Private : Look
    /** No picture this time, for a reason that usually passes. [why] is for the step log. */
    data class Missed(val why: String) : Look
}

/** [elements] are the buttons on it. [window] is the state of the phone it shows. */
internal class Picture(val jpeg: ByteArray, val window: Long, val elements: List<Element> = emptyList())

/** Why an action was refused, without anything from the screen, so it can be logged. */
internal enum class Refusal { CHANGED, GONE, PRIVATE, SEND, SAFETY, UNASKED, NO_APP, OTHER,
    /** Another window came over the touch as it was made. The request it belonged to ends. */
    TAKEN }

/** [problem] is null when the action ran. Otherwise it tells the model why not. */
internal data class ActResult(val problem: String?, val refusal: Refusal? = if (problem == null) null else Refusal.OTHER,
                              /** It deletes, calls or the like, because the owner asked for that. Such a run is never learned as a route. */
                              val approved: Boolean = false)

/** A failure whose message is safe to show the user. [denied]: access was refused, so trying again cannot help. */
internal class LiveError(message: String, val denied: Boolean = false, val reason: String? = null, val hint: String = "") : Exception(message)

/** The models a user can choose. The choice also decides what counts as signed in. */
enum class LiveProvider(val label: String, val company: String) {
    OPENAI("ChatGPT", "OpenAI") {
        override fun signedIn(context: Context) = ChatLogin(context).signedIn
        override fun signOut(context: Context) = ChatLogin(context).signOut()
        internal override fun open(host: LiveHost): LiveModel = SkydiveModel(host)
    },
    GEMINI("Gemini Live", "Google") {
        override fun hasKey(context: Context) = GeminiVoice.hasKey(context)
        override fun signedIn(context: Context) = hasKey(context) && GoogleAccount.signedIn(context)
        override fun signOut(context: Context) {
            GoogleAccount.signOut(context)
            GeminiVoice.setKey(context, null)
        }
        internal override fun open(host: LiveHost): LiveModel =
            GeminiLive(host) { GeminiVoice.apiKey(host.context) }
    },
    /** The same Gemini model through OpenRouter. Its key only comes from a debug build's .env. */
    OPENROUTER("Gemini Live (OpenRouter)", "OpenRouter and Google") {
        override fun hasKey(context: Context) = BuildConfig.OPENROUTER_API_KEY.isNotEmpty()
        override fun signedIn(context: Context) = hasKey(context) && GoogleAccount.signedIn(context)
        override fun signOut(context: Context) = GoogleAccount.signOut(context)
        internal override fun open(host: LiveHost): LiveModel = OpenRouterLive(host, BuildConfig.OPENROUTER_API_KEY)
    },
    CUSTOM("Custom model", "the configured endpoint") {
        override fun hasKey(context: Context) = CustomEndpointSettings.isConfigured(context)
        override fun signedIn(context: Context) = hasKey(context)
        override fun signOut(context: Context) {
            Routes(context).clear()
            CustomEndpointSettings.clear(context)
            CustomConversation.active.clear()
        }
        internal override fun open(host: LiveHost): LiveModel = error("Custom tasks do not use a live connection")
    };

    /** Whether the provider has its required endpoint or key. ChatGPT uses the account instead. */
    open fun hasKey(context: Context) = true

    abstract fun signedIn(context: Context): Boolean
    abstract fun signOut(context: Context)
    internal abstract fun open(host: LiveHost): LiveModel

    companion object {
        private const val CHOICE = "provider"
        private fun prefs(context: Context) = context.getSharedPreferences("live", Context.MODE_PRIVATE)

        fun current(context: Context): LiveProvider = pick(prefs(context).getString(CHOICE, null)) { it.hasKey(context) }
        fun choose(context: Context, provider: LiveProvider) =
            prefs(context).edit().putString(CHOICE, provider.name).apply()
        fun ready(context: Context) = current(context).signedIn(context)

        /**
         * The user's choice, else Gemini with whichever key there is, else ChatGPT. Google comes before
         * OpenRouter: it is one hop shorter, uses WebRTC and has a free tier.
         */
        internal fun pick(saved: String?, hasKey: (LiveProvider) -> Boolean): LiveProvider {
            val chosen = entries.firstOrNull { it.name == saved }
            if (chosen == OPENAI || chosen != null && hasKey(chosen)) return chosen
            return listOf(GEMINI, OPENROUTER).firstOrNull(hasKey) ?: OPENAI
        }
    }
}
