package com.dandroid.glasses

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.dandroid.ChatLogin
import java.net.URI
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// The pairing code only authenticates to the user's voice gateway. Never send it
// as a URL parameter, or hand the gateway Dandroid's ChatGPT sign-in credentials.
internal class VoicePairing private constructor(val url: String, val token: String) {
    companion object {
        private val code = Regex("[A-Za-z0-9_-]{32,128}")
        private const val USB = "ws://127.0.0.1:8791/voice"

        fun parse(value: String): VoicePairing {
            val token = value.substringAfterLast('#')
            require(code.matches(token) && !token.startsWith("sk-"))
            if ('#' !in value) return VoicePairing(USB, token)
            val url = value.substringBeforeLast('#')
            val uri = try { URI(url) } catch (_: java.net.URISyntaxException) {
                throw IllegalArgumentException("Invalid voice host")
            }
            require(uri.scheme == "wss" && !uri.host.isNullOrEmpty() && uri.rawPath == "/voice" &&
                uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                (uri.port == -1 || uri.port in 1..65535))
            return VoicePairing(url, token)
        }
    }
}

internal class VoiceSettings(context: Context) {
    companion object {
        internal fun saveEncrypted(prefs: SharedPreferences, value: String) {
            val previous = prefs.getString("pairing", null)
            if (prefs.edit().putString("pairing", value).commit()) return
            // commit() updates memory even if the disk write fails. A null string removes the key.
            prefs.edit().putString("pairing", previous).apply()
            error("Could not save voice pairing")
        }
    }

    private val prefs = context.getSharedPreferences("glasses-voice", Context.MODE_PRIVATE)
    private val login = ChatLogin(context)
    private val alias = "dandroid.voice.pairing"
    val signedIn get() = login.signedIn
    val hasKey: Boolean get() = prefs.contains("pairing")

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun clear() {
        if (!hasKey) return
        val removed = prefs.edit().remove("pairing").commit()
        // Revoke the key even if the encrypted value couldn't be removed from disk.
        store().deleteEntry(alias)
        check(removed)
    }

    fun save(code: String) {
        check(signedIn)
        VoicePairing.parse(code)
        val secret = store().getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        val sealed = cipher.iv + cipher.doFinal(code.toByteArray())
        saveEncrypted(prefs, Base64.getEncoder().encodeToString(sealed))
    }

    fun load(): VoicePairing {
        check(signedIn)
        val sealed = Base64.getDecoder().decode(checkNotNull(prefs.getString("pairing", null)))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, store().getKey(alias, null) as SecretKey, GCMParameterSpec(128, sealed, 0, 12))
        return VoicePairing.parse(cipher.doFinal(sealed, 12, sealed.size - 12).decodeToString())
    }
}
