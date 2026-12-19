package com.dandroid.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.dandroid.agent.safety.CloudGate
import com.dandroid.glasses.REALTIME_MODEL
import com.dandroid.glasses.VoiceSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

/**
 * Speech in and out through OpenAI's audio API (user decision, plan2 §7). Audio of a spoken task
 * goes to OpenAI, so secrets must never be spoken: use the vault. Spoken replies pass
 * [CloudGate.allowText] first, so text that looks like a secret is shown, never sent for speech.
 *
 * Needs an OpenAI API key (not the ChatGPT sign-in), stored encrypted with the Android Keystore.
 */
object OpenAiVoice {
    private const val TAG = "DandroidVoice"
    // Model IDs from memory: check them against OpenAI's current model list before shipping.
    const val STT_MODEL = "gpt-4o-mini-transcribe"
    const val TTS_MODEL = "gpt-4o-mini-tts"
    const val TTS_VOICE = "alloy"
    private const val API = "https://api.openai.com/v1/audio"
    const val MAX_RECORD_MS = 15_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var player: MediaPlayer? = null

    // --- API key (encrypted at rest; prefs are excluded from backup) ---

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

    // --- recording ---

    /** Starts recording the microphone to an AAC file. Call [Recording.stop] to finish. */
    fun record(context: Context): Recording {
        val file = File(context.cacheDir, "voice.m4a").apply { delete() }
        val recorder = MediaRecorder(context).apply {
            setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioSamplingRate(16_000)
            setAudioEncodingBitRate(32_000)
            setMaxDuration(MAX_RECORD_MS)
            setOutputFile(file)
            prepare()
            start()
        }
        return Recording(recorder, file)
    }

    class Recording internal constructor(private val recorder: MediaRecorder, val file: File) {
        private var done = false
        /** Returns the audio file, or null if nothing usable was recorded. */
        fun stop(): File? {
            if (done) return null
            done = true
            val ok = runCatching { recorder.stop() }.isSuccess
            recorder.release()
            return file.takeIf { ok && it.length() > 0 }
        }
    }

    // --- speech to text ---

    /** Transcribes [audio] with OpenAI, then deletes it. Throws on network or API errors. */
    suspend fun transcribe(context: Context, audio: File): String = withContext(Dispatchers.IO) {
        val key = key(context) ?: error("No OpenAI API key")
        try {
            val boundary = "dandroid" + System.nanoTime()
            val connection = open("$API/transcriptions", key).apply {
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            connection.outputStream.buffered().use { out ->
                fun field(name: String, value: String) = out.write(
                    "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
                field("model", STT_MODEL)
                out.write(("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"voice.m4a\"\r\n" +
                    "Content-Type: audio/mp4\r\n\r\n").toByteArray())
                audio.inputStream().use { it.copyTo(out) }
                out.write("\r\n--$boundary--\r\n".toByteArray())
            }
            JSONObject(read(connection)).getString("text").trim()
        } finally { audio.delete() }
    }

    // --- text to speech ---

    /** Speaks [text] unless it could carry a secret. Fire and forget; failures are only logged. */
    fun speakIfSafe(context: Context, text: String) {
        if (!hasKey(context) || !CloudGate.allowText(text)) return
        val app = context.applicationContext
        scope.launch {
            try {
                val key = key(app) ?: return@launch
                val connection = open("$API/speech", key).apply { setRequestProperty("Content-Type", "application/json") }
                connection.outputStream.use {
                    it.write(JSONObject().put("model", TTS_MODEL).put("voice", TTS_VOICE).put("input", text.take(1000))
                        .put("response_format", "mp3").toString().toByteArray())
                }
                if (connection.responseCode !in 200..299) error(read(connection))
                val file = File(app.cacheDir, "reply.mp3")
                connection.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
                withContext(Dispatchers.Main) {
                    player?.release()
                    player = MediaPlayer().apply {
                        setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        setDataSource(file.absolutePath)
                        setOnCompletionListener { it.release(); if (player === it) player = null; file.delete() }
                        prepare()
                        start()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Speech failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun open(url: String, key: String) = (URL(url).openConnection() as HttpsURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        connectTimeout = 10_000
        readTimeout = 30_000
        setRequestProperty("Authorization", "Bearer $key")
    }

    private fun read(connection: HttpsURLConnection): String {
        val code = connection.responseCode
        val body = (if (code in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            // Never log the body of a failed request in full: it can echo the input.
            val message = runCatching { JSONObject(body).getJSONObject("error").getString("message") }.getOrNull()
            error("OpenAI $code${message?.let { ": ${it.take(160)}" } ?: ""}")
        }
        return body
    }
}
