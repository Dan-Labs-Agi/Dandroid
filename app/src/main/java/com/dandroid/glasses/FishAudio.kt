package com.dandroid.glasses

import com.dandroid.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Fish Audio for the glasses voice: speech-to-text for what the wearer says, and
 * text-to-speech for the short feedback lines. Both calls block; run them off the main thread.
 * The key comes from the gitignored .env and is built into debug APKs only.
 */
internal object FishAudio {
    private const val API = "https://api.fish.audio/v1"
    const val RATE = 16_000
    private val key get() = BuildConfig.FISHAUDIO_API_KEY
    val available get() = key.isNotBlank()

    private val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS).build()

    /** Speaks [text]; returns 16 kHz mono samples for the glasses speaker. */
    fun speak(text: String): ShortArray {
        val body = JSONObject().put("text", text).put("format", "wav").put("sample_rate", RATE).toString()
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("$API/tts").header("Authorization", "Bearer $key").header("model", "s1")
            .post(body).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Fish TTS ${response.code}" }
            return readWav16k(checkNotNull(response.body).bytes())
        }
    }

    /** Transcribes 16 kHz mono speech; returns the text, possibly empty. */
    fun transcribe(pcm: ShortArray): String {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("language", "en")
            .addFormDataPart("ignore_timestamps", "true")
            .addFormDataPart("audio", "speech.wav", wav(pcm).toRequestBody("audio/wav".toMediaType()))
            .build()
        val request = Request.Builder().url("$API/asr").header("Authorization", "Bearer $key").post(body).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Fish ASR ${response.code}" }
            return JSONObject(checkNotNull(response.body).string()).optString("text").trim()
        }
    }

    private fun wav(pcm: ShortArray): ByteArray {
        val data = pcm.size * 2
        val out = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        out.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2)
            .putShort(2).putShort(16)
        out.put("data".toByteArray()).putInt(data)
        for (s in pcm) out.putShort(s)
        return out.array()
    }

    /** Reads a 16-bit PCM WAV (streamed WAVs may carry an unknown length) as 16 kHz mono. */
    fun readWav16k(bytes: ByteArray): ShortArray {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 12 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE")
        var pos = 12
        var rate = 0
        var channels = 0
        var bits = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val size = buffer.getInt(pos + 4)
            val body = pos + 8
            if (id == "fmt ") {
                channels = buffer.getShort(body + 2).toInt()
                rate = buffer.getInt(body + 4)
                bits = buffer.getShort(body + 14).toInt()
            } else if (id == "data") {
                require(bits == 16 && channels in 1..2 && rate > 0)
                val length = if (size < 0 || size > bytes.size - body) bytes.size - body else size
                val frames = length / (2 * channels)
                val mono = ShortArray(frames) { i ->
                    var sum = 0
                    for (c in 0 until channels) sum += buffer.getShort(body + (i * channels + c) * 2)
                    (sum / channels).toShort()
                }
                return resample(mono, rate)
            }
            if (size < 0) break
            pos = body + size + (size and 1)
        }
        error("No audio data")
    }

    private fun resample(input: ShortArray, rate: Int): ShortArray {
        if (rate == RATE || input.isEmpty()) return input
        val out = ShortArray((input.size.toLong() * RATE / rate).toInt())
        val step = rate / RATE.toDouble()
        for (i in out.indices) {
            val at = i * step
            val j = at.toInt()
            val k = minOf(j + 1, input.size - 1)
            val f = at - j
            out[i] = (input[j] * (1 - f) + input[k] * f).toInt().toShort()
        }
        return out
    }
}
