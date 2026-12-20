package com.dandroid.glasses

import android.content.Context
import android.content.SharedPreferences
import com.dandroid.ChatLogin
import com.dandroid.MainActivity
import com.dandroid.agent.voice.GeminiVoice
import com.dandroid.agent.voice.OpenAiVoice
import okhttp3.Request

/** Which cloud runs glasses voice. A saved Gemini key wins over an OpenAI key. */
enum class VoiceProvider(val label: String) { GEMINI("Gemini"), OPENAI("OpenAI") }

internal class VoiceSettings(private val context: Context) {
    companion object {
        private const val CONSENT = "glassesVoice"

        internal fun saveConsent(prefs: SharedPreferences, enabled: Boolean) {
            val previous = prefs.getBoolean(CONSENT, false)
            if (previous == enabled) return
            fun change(value: Boolean) = prefs.edit().apply {
                if (value) putBoolean(CONSENT, true) else remove(CONSENT)
            }
            if (change(enabled).commit()) return
            // SharedPreferences updates memory even when the disk write fails.
            change(previous).apply()
            error("Could not save glasses voice consent")
        }
    }

    // ChatLogin clears this store on sign-out. MainActivity revokes consent before switching.
    private val account = context.getSharedPreferences("account", Context.MODE_PRIVATE)
    private val login = ChatLogin(context)
    val signedIn: Boolean get() = !MainActivity.signing && login.signedIn
    val provider: VoiceProvider get() = if (GeminiVoice.hasKey(context)) VoiceProvider.GEMINI else VoiceProvider.OPENAI
    val keyAvailable: Boolean get() = GeminiVoice.hasKey(context) || OpenAiVoice.hasKey(context)

    // Serialize consent, shared key replacement and request creation across all instances.
    val hasKey: Boolean get() = synchronized(OpenAiVoice) {
        signedIn && account.getBoolean(CONSENT, false) && keyAvailable
    }

    fun enable() = synchronized(OpenAiVoice) {
        check(signedIn && keyAvailable)
        saveConsent(account, true)
    }

    fun clear() = synchronized(OpenAiVoice) { saveConsent(account, false) }

    fun request(provider: VoiceProvider): Request = when (provider) {
        VoiceProvider.GEMINI -> GeminiVoice.liveRequest(context)
        VoiceProvider.OPENAI -> OpenAiVoice.realtimeRequest(context)
    }
}
