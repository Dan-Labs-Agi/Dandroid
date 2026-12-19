package com.dandroid.glasses

import android.content.Context
import android.content.SharedPreferences
import com.dandroid.ChatLogin
import com.dandroid.MainActivity
import com.dandroid.agent.voice.OpenAiVoice
import okhttp3.Request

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
    val keyAvailable: Boolean get() = OpenAiVoice.hasKey(context)

    // Serialize consent, shared key replacement and request creation across all instances.
    val hasKey: Boolean get() = synchronized(OpenAiVoice) {
        signedIn && account.getBoolean(CONSENT, false) && keyAvailable
    }

    fun enable() = synchronized(OpenAiVoice) {
        check(signedIn && keyAvailable)
        saveConsent(account, true)
    }

    fun clear() = synchronized(OpenAiVoice) { saveConsent(account, false) }

    fun request(): Request = OpenAiVoice.realtimeRequest(context)
}
