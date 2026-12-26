package com.dash.agent.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.dash.glasses.REALTIME_MODEL
import com.dash.glasses.VoiceSettings
import okhttp3.Request
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * OpenAI API key (not the ChatGPT sign-in) for the glasses voice. Stored encrypted with the
 * Android Keystore; prefs are excluded from backup.
 */
object OpenAiVoice {
    private val apiKey = Regex("sk-[A-Za-z0-9_-]{20,}")

    fun hasKey(context: Context) = prefs(context).contains("key")

    @Synchronized
    fun setKey(context: Context, key: String?) {
        val replacement = key?.let {
            require(apiKey.matches(it))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret()) }
            Base64.encodeToString(cipher.iv + cipher.doFinal(it.toByteArray()), Base64.NO_WRAP)
        }
        val prefs = prefs(context)
        val previous = prefs.getString("key", null)
        // Never let consent for one billing key carry over to another.
        VoiceSettings(context).clear()
        if (!prefs.edit().putString("key", replacement).commit()) {
            prefs.edit().putString("key", previous).apply()
            error("Could not update the OpenAI API key")
        }
    }

    /** Called on IO. No caller-supplied destination or access to the decrypted key. */
    @Synchronized
    internal fun realtimeRequest(context: Context): Request {
        check(VoiceSettings(context).hasKey)
        val key = checkNotNull(key(context))
        check(apiKey.matches(key))
        return Request.Builder()
            .url("wss://api.openai.com/v1/realtime?model=$REALTIME_MODEL")
            .header("Authorization", "Bearer $key")
            .build()
    }

    @Synchronized
    private fun key(context: Context): String? {
        val blob = prefs(context).getString("key", null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, blob, 0, 12))
        return String(cipher.doFinal(blob, 12, blob.size - 12))
    }

    private fun prefs(context: Context) = context.getSharedPreferences("openai", Context.MODE_PRIVATE)

    private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("dandroid_openai_v1", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("dandroid_openai_v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }
}
