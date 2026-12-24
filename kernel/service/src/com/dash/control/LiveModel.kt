package com.dash.control

import android.content.Context
import com.dash.BuildConfig
import com.dash.ChatLogin
import com.dash.agent.Action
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
    /** The current screen, or null while it must not leave the phone. */
    suspend fun picture(): Picture?
    /** Runs one action after the safety checks, if the screen still matches [Picture.window]. */
    suspend fun act(action: Action, note: String, window: Long): ActResult
}

internal class Picture(val jpeg: ByteArray, val window: Long)

/** [problem] is null when the action ran. Otherwise it tells the model why not. */
internal data class ActResult(val problem: String?)

/** A failure whose message is safe to show the user. */
internal class LiveError(message: String, val denied: Boolean = false) : Exception(message)

/** The models a user can choose. The choice also decides what counts as signed in. */
enum class LiveProvider(val label: String, val company: String) {
    OPENAI("ChatGPT", "OpenAI") {
        override fun signedIn(context: Context) = ChatLogin(context).signedIn
        override fun signOut(context: Context) = ChatLogin(context).signOut()
        internal override fun open(host: LiveHost): LiveModel = SkydiveModel(host)
    },
    GEMINI("Gemini Live", "Google") {
        override fun signedIn(context: Context) = GeminiVoice.hasKey(context)
        override fun signOut(context: Context) = GeminiVoice.setKey(context, null)
        internal override fun open(host: LiveHost): LiveModel =
            GeminiLive(host) { GeminiVoice.apiKey(host.context) }
        override val inEnv get() = GeminiVoice.isBundled
    },
    /** The same Gemini model through OpenRouter. Its key only comes from a debug build's .env. */
    OPENROUTER("Gemini Live (OpenRouter)", "OpenRouter and Google") {
        override fun signedIn(context: Context) = inEnv
        override fun signOut(context: Context) = Unit
        internal override fun open(host: LiveHost): LiveModel = OpenRouterLive(host, BuildConfig.OPENROUTER_API_KEY)
        override val inEnv get() = BuildConfig.OPENROUTER_API_KEY.isNotEmpty()
    };

    /** A debug build carries this model's key from .env, so there is nothing to sign in to. */
    open val inEnv get() = false

    abstract fun signedIn(context: Context): Boolean
    abstract fun signOut(context: Context)
    internal abstract fun open(host: LiveHost): LiveModel

    companion object {
        private const val CHOICE = "provider"
        private fun prefs(context: Context) = context.getSharedPreferences("live", Context.MODE_PRIVATE)

        fun current(context: Context): LiveProvider = pick(prefs(context).getString(CHOICE, null)) { it.inEnv }
        fun choose(context: Context, provider: LiveProvider) =
            prefs(context).edit().putString(CHOICE, provider.name).apply()
        fun ready(context: Context) = current(context).signedIn(context)

        /**
         * The user's choice, else whichever key is in .env, else ChatGPT. Google comes before
         * OpenRouter: it is one hop shorter, uses WebRTC and has a free tier.
         */
        internal fun pick(saved: String?, inEnv: (LiveProvider) -> Boolean): LiveProvider =
            entries.firstOrNull { it.name == saved && (it != OPENROUTER || inEnv(it)) }
                ?: listOf(GEMINI, OPENROUTER).firstOrNull(inEnv) ?: OPENAI
    }
}
