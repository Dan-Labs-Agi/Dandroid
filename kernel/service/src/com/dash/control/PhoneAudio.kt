package com.dash.control

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * The phone's microphone and speaker as 16-bit mono PCM, for models without a WebRTC audio track.
 * Uses Android's call mode, whose echo canceller keeps the model from hearing itself.
 */
internal class PhoneAudio(context: Context, private val rate: Int,
    private val heard: (ByteArray, Int) -> Unit, private val failed: () -> Unit) : AutoCloseable {
    private val manager = context.getSystemService(AudioManager::class.java)!!
    private val replies = LinkedBlockingQueue<ByteArray>()
    /** Bumped to drop the rest of a reply, including the chunk being written. */
    @Volatile private var reply = 0
    @Volatile private var closed = false

    fun start() {
        thread(name = "Dash-mic") { guarded(::listen) }
        thread(name = "Dash-speaker") { guarded(::speak) }
    }

    private fun guarded(run: () -> Unit) {
        try { run() }
        catch (_: InterruptedException) {}
        catch (e: Exception) {
            Log.w("Dash", "Phone audio failed: ${e.javaClass.simpleName}")
            if (!closed) failed()
        }
    }

    fun play(pcm: ByteArray) { if (!closed) replies.offer(pcm) }

    /** The owner started talking: stop speaking at once. */
    fun hush() {
        reply++
        replies.clear()
    }

    // MainActivity asks for the microphone before a voice session starts.
    @SuppressLint("MissingPermission")
    private fun listen() {
        route()
        val chunk = ByteArray(rate / 25 * 2) // 40 ms
        val size = maxOf(AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), chunk.size * 4)
        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, size)
        try {
            check(mic.state == AudioRecord.STATE_INITIALIZED)
            mic.startRecording()
            while (!closed) {
                val count = mic.read(chunk, 0, chunk.size)
                check(count >= 0)
                if (count > 0 && !closed) heard(chunk, count)
            }
        } finally {
            mic.release()
            manager.clearCommunicationDevice()
            manager.mode = AudioManager.MODE_NORMAL
        }
    }

    /** A headset if there is one, otherwise the loudspeaker rather than the earpiece. */
    private fun route() {
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        val devices = manager.availableCommunicationDevices
        val choice = listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            .firstNotNullOfOrNull { type -> devices.firstOrNull { it.type == type } }
        if (choice != null) manager.setCommunicationDevice(choice)
    }

    private fun speak() {
        val format = AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val step = rate / 25 * 2
        val speaker = AudioTrack.Builder().setAudioFormat(format)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT), step * 4)).build()
        try {
            speaker.play()
            var playing = reply
            while (!closed) {
                val pcm = replies.take()
                if (playing != reply) playing = reply
                var at = 0
                // Short writes, so an interruption or Stop is heard within a moment.
                while (at < pcm.size && !closed && playing == reply) {
                    val count = speaker.write(pcm, at, minOf(step, pcm.size - at))
                    check(count >= 0)
                    if (count == 0) break
                    at += count
                }
                if (playing != reply) {
                    speaker.pause()
                    speaker.flush()
                    speaker.play()
                }
            }
        } finally { speaker.release() }
    }

    override fun close() {
        closed = true
        replies.clear()
        replies.offer(ByteArray(0)) // wakes the speaker thread
    }
}
