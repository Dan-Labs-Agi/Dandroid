package com.dash.agent.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.dash.BuildConfig
import com.dash.glasses.VoiceSettings
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Gemini API key for phone sessions and the glasses voice (Gemini Live). Stored encrypted with
 * the Android Keystore, like the OpenAI key. When it is saved, glasses voice uses Gemini instead of OpenAI.
 */
object GeminiVoice {
    private const val LIVE_URL =
        "https://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    private const val ALIAS = "dandroid_gemini_v1"
    private val apiKey = Regex("[A-Za-z0-9._-]{30,128}")

    /** Key built into debug APKs from .env; a key saved in More options overrides it. */
    private val bundled get() = BuildConfig.GEMINI_API_KEY.takeIf { apiKey.matches(it) }

    val isBundled get() = bundled != null
    fun hasKey(context: Context) = prefs(context).contains("key") || bundled != null

    fun setKey(context: Context, key: String?) = synchronized(OpenAiVoice) {
        val replacement = key?.let {
            require(apiKey.matches(it))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret()) }
            Base64.encodeToString(cipher.iv + cipher.doFinal(it.toByteArray()), Base64.NO_WRAP)
        }
        val prefs = prefs(context)
        val previous = prefs.getString("key", null)
        // Never let consent given for one billing key carry over to another.
        VoiceSettings(context).clear()
        if (!prefs.edit().putString("key", replacement).commit()) {
            prefs.edit().putString("key", previous).apply()
            error("Could not update the Gemini API key")
        }
    }

    /** Called on IO. The key travels only to Google's Live endpoint. */
    internal fun liveRequest(context: Context): Request = synchronized(OpenAiVoice) {
        check(VoiceSettings(context).hasKey)
        val key = checkNotNull(key(context))
        check(apiKey.matches(key))
        // OkHttp wants http(s) when building; it upgrades to wss for the WebSocket.
        val url = LIVE_URL.toHttpUrl().newBuilder().addQueryParameter("key", key).build()
        Request.Builder().url(url).build()
    }

    /** Called on IO, for phone sessions. The key travels only to Google. */
    internal fun apiKey(context: Context): String = synchronized(OpenAiVoice) {
        checkNotNull(key(context)).also { check(apiKey.matches(it)) }
    }

    private fun key(context: Context): String? {
        val blob = prefs(context).getString("key", null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return bundled
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, blob, 0, 12))
        return String(cipher.doFinal(blob, 12, blob.size - 12))
    }

    private fun prefs(context: Context) = context.getSharedPreferences("gemini", Context.MODE_PRIVATE)

    private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }
}
