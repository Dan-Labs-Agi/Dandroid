package com.dash.agent.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secrets the agent can use but never see. Values are AES-256-GCM encrypted with a key
 * held in the Android Keystore that only works for [UNLOCK_SECONDS] after the user passes a
 * biometric or screen-lock check ([VaultUnlock]); the Keystore itself enforces that window.
 *
 * Uses the platform Keystore (AOSP, open source) instead of Tink: the auth time window comes for
 * free and there is no new dependency. Labels are stored in plain text so models may see them;
 * values never leave this class except to [VaultFill].
 */
object Vault {
    const val UNLOCK_SECONDS = 300
    private const val KEY = "dandroid_vault_v1"
    private const val PREFS = "vault" // excluded from backup by res/xml/backup.xml (all prefs)
    private const val INDEX = "index"

    enum class Kind { LOGIN, WIFI, NOTE }
    data class Entry(val id: String, val label: String, val kind: Kind, val apps: List<String>)

    class Locked : Exception("Unlock the vault first")

    /** Payment secrets are refused outright, because Dash never pays: the user types those themselves. */
    fun rejectReason(label: String): String? {
        val words = label.lowercase()
        val banned = listOf("upi", "cvv", "cvc", "atm", "mpin", "card", "otp", "bank pin", "debit", "credit")
        return banned.firstOrNull { it in words }?.let { "Payment secrets ($it) can't be stored: you enter those yourself." }
    }

    fun entries(context: Context): List<Entry> {
        val raw = prefs(context).getString(INDEX, null) ?: return emptyList()
        val array = JSONArray(raw)
        return (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            val apps = o.getJSONArray("apps")
            Entry(o.getString("id"), o.getString("label"), Kind.valueOf(o.getString("kind")),
                (0 until apps.length()).map(apps::getString))
        }
    }

    /** False when the Keystore key needs a fresh unlock (or does not exist yet). */
    fun isUnlocked(context: Context): Boolean = try {
        Cipher.getInstance(TRANSFORM).init(Cipher.ENCRYPT_MODE, key())
        true
    } catch (e: Exception) { false } // not authenticated, no screen lock, or key invalidated

    /** Encrypts and stores [value], then zeroes it. Throws [Locked] outside the unlock window. */
    fun save(context: Context, label: String, kind: Kind, apps: List<String>, value: CharArray): Entry {
        try {
            rejectReason(label)?.let { throw IllegalArgumentException(it) }
            require(value.isNotEmpty()) { "The secret is empty" }
            require(apps.isNotEmpty()) { "Name at least one app that may receive it" }
            val cipher = Cipher.getInstance(TRANSFORM)
            try { cipher.init(Cipher.ENCRYPT_MODE, key()) } catch (e: UserNotAuthenticatedException) { throw Locked() }
            val plain = encode(value)
            val sealed = try { cipher.doFinal(plain) } finally { plain.fill(0) }
            val entry = Entry(uniqueId(context, Placeholders.idFor(label)), label.trim(), kind, apps)
            val blob = cipher.iv + sealed
            val list = entries(context) + entry
            prefs(context).edit()
                .putString(value(entry.id), Base64.encodeToString(blob, Base64.NO_WRAP))
                .putString(INDEX, encodeIndex(list)).apply()
            return entry
        } finally { value.fill('\u0000') }
    }

    fun delete(context: Context, id: String) {
        prefs(context).edit().remove(value(id)).putString(INDEX, encodeIndex(entries(context).filter { it.id != id })).apply()
    }

    /**
     * The secret for [id], for [VaultFill] only. The caller must zero the array. Null when the
     * entry is missing; throws [Locked] outside the unlock window.
     */
    internal fun reveal(context: Context, id: String): CharArray? {
        val blob = prefs(context).getString(value(id), null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        val cipher = Cipher.getInstance(TRANSFORM)
        try {
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, IV_BYTES))
        } catch (e: UserNotAuthenticatedException) { throw Locked() }
        val plain = cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
        try {
            val chars = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plain))
            return CharArray(chars.remaining()).also { chars.get(it); chars.array().fill('\u0000') }
        } finally { plain.fill(0) }
    }

    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun value(id: String) = "v_$id"

    private fun uniqueId(context: Context, base: String): String {
        val taken = entries(context).map { it.id }.toSet()
        if (base !in taken) return base
        return (2..99).map { "${base.take(29)}_$it" }.first { it !in taken }
    }

    private fun encodeIndex(list: List<Entry>) = JSONArray(list.map {
        JSONObject().put("id", it.id).put("label", it.label).put("kind", it.kind.name).put("apps", JSONArray(it.apps))
    }).toString()

    private fun encode(value: CharArray): ByteArray {
        val buffer = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value))
        return ByteArray(buffer.remaining()).also { buffer.get(it); if (buffer.hasArray()) buffer.array().fill(0) }
    }

    /**
     * Created on first use. Needs a secure lock screen; throws IllegalStateException otherwise
     * (the UI tells the user to set one).
     */
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(UNLOCK_SECONDS,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
            .build())
        return generator.generateKey()
    }
}
