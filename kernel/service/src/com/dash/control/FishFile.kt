package com.dash.control

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Fish Audio's transcription of one finished utterance: a second opinion beside [SarvamStream]. Measured on
 * the same noisy clips, it is the better one at English and the worse one at Hindi and Kannada.
 */
internal class FishFile(private val key: String, private val keyterms: () -> List<String>) {
    private val http = OkHttpClient.Builder().callTimeout(4, TimeUnit.SECONDS).build()

    /** [done] gets the words, or "" when there are none or the request failed. On any thread. */
    fun transcribe(wav: ByteArray, done: (String) -> Unit) {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("audio", "said.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("ignore_timestamps", "true")
        keyterms().filter { it.length <= 50 && it.count(' '::equals) < 8 }.take(60).forEach { form.addFormDataPart("keyterms", it) }
        http.newCall(Request.Builder().url("https://api.fish.audio/v1/asr").header("Authorization", "Bearer $key")
            .header("model", "transcribe-2-pro").post(form.build()).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = done("")
            override fun onResponse(call: Call, response: Response) = done(runCatching {
                response.use { if (it.isSuccessful) JSONObject(it.body!!.string()).getString("text") else "" }
            }.getOrDefault("").replace(TAG, "").trim())
        })
    }

    companion object {
        /** Speaker and sound tags, as in "<|speaker:0|>" and "[background music]". */
        private val TAG = Regex("<\\|[^|]*\\|>|\\[[^]]*]")

        /** 16 kHz mono 16-bit PCM as a WAV file. */
        fun wav(chunks: List<ByteArray>): ByteArray {
            val size = chunks.sumOf { it.size }
            return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
                putInt(16_000).putInt(32_000).putShort(2).putShort(16).put("data".toByteArray()).putInt(size)
                chunks.forEach(::put)
            }.array()
        }
    }
}
