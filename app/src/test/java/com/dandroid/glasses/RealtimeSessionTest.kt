package com.dandroid.glasses

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class RealtimeSessionTest {
    private val sent = mutableListOf<String>()
    private val models = mutableListOf<String>()
    private val speech = mutableListOf<Boolean>()
    private val playback = mutableListOf<ShortArray>()
    private val errors = mutableListOf<String>()
    private val proposals = mutableListOf<String>()
    private var interrupts = 0
    private var backlogMs = 0
    private var now = 1_000L
    private val session = RealtimeSession(object : VoiceSocket.Listener {
        override fun onReady(model: String) { models += model }
        override fun onSpeech(active: Boolean) { speech += active }
        override fun onPlayback(samples: ShortArray): Int {
            playback += samples
            return backlogMs
        }
        override fun onInterrupt() { interrupts++ }
        override fun onTask(text: String) { proposals += text }
        override fun onVoiceError(message: String) { errors += message }
    }, { sent += it }, { now })

    private fun events(type: String) = sent.map { JSONObject(it) }.filter { it.getString("type") == type }

    private fun handshake() {
        val pcm = """{"format":{"type":"audio/pcm","rate":24000}}"""
        val settings = """{"type":"realtime","model":"$REALTIME_MODEL","audio":{"input":$pcm,"output":$pcm}}"""
        session.receive("""{"type":"session.created","session":$settings}""")
        assertFalse(session.ready)
        assertTrue(models.isEmpty())
        session.append(pcm16(123, 20))
        assertTrue(events("input_audio_buffer.append").isEmpty())
        val update = events("session.update").single().getJSONObject("session")
        assertEquals("realtime", update.getString("type"))
        for (direction in listOf("input", "output")) {
            val format = update.getJSONObject("audio").getJSONObject(direction).getJSONObject("format")
            assertEquals("audio/pcm", format.getString("type"))
            assertEquals(24_000, format.getInt("rate"))
        }
        val vad = update.getJSONObject("audio").getJSONObject("input").getJSONObject("turn_detection")
        assertTrue(vad.getBoolean("interrupt_response"))
        assertTrue(vad.getBoolean("create_response"))
        session.receive("""{"type":"session.updated","session":$settings}""")
        assertTrue(session.ready)
        assertEquals(listOf(REALTIME_MODEL), models)
    }

    private fun response(turn: Int) {
        session.receive("""{"type":"response.created","response":{"id":"resp_Audio$turn","status":"in_progress"}}""")
    }

    private fun delta(turn: Int, audio: String) {
        session.receive("""{"type":"response.output_audio.delta","response_id":"resp_Audio$turn",
            "item_id":"item_Reply$turn","output_index":0,"content_index":0,"delta":"$audio"}""")
    }

    private fun pcm16(sample: Int, ms: Int) = ByteArray(ms * 24 * 2) {
        if (it % 2 == 0) sample.toByte() else (sample shr 8).toByte()
    }

    @Test fun bleMicKeepsSendingPcm24WhileRealtimeAudioPlaysAt16k() {
        handshake()
        val frames = VoiceFrames().apply { ready() }
        val mic = GlassesMic { samples, count ->
            assertTrue(frames.append(samples, count))
            session.append(frames.take(24_000))
        }
        // Step index 0: high nibble 1 adds one to the predictor, then zero codes hold it.
        val packet = ByteArray(165).apply {
            this[0] = 42
            this[2] = 0x33
            this[3] = 0x12
            this[5] = 0x10
        }
        assertTrue(mic.receive(packet))
        response(1)
        delta(1, Base64.getEncoder().encodeToString(pcm16(-0x1234, 20)))
        val played = playback.single()
        assertEquals(320, played.size)
        assertArrayEquals(Resampler24to16().process(ShortArray(480) { -0x1234 }), played)

        now += 20
        packet[0] = 43
        packet[2] = 0x34
        assertTrue(mic.receive(packet))
        val appends = events("input_audio_buffer.append")
        assertEquals(2, appends.size)
        assertArrayEquals(pcm16(0x1234, 20), Base64.getDecoder().decode(appends[0].getString("audio")))
        // The interpolator carries the previous frame's final sample across the boundary.
        val next = pcm16(0x1235, 20).apply { this[0] = 0x34 }
        assertArrayEquals(next, Base64.getDecoder().decode(appends[1].getString("audio")))
        assertTrue(errors.isEmpty())
    }

    private fun startBackloggedReply() {
        handshake()
        response(1)
        backlogMs = 60
        delta(1, Base64.getEncoder().encodeToString(pcm16(4000, 100)))
        assertEquals(1_600, playback.single().size)
    }

    private fun assertInterrupted(heardMs: Int) {
        assertEquals(1, interrupts)
        val truncate = events("conversation.item.truncate").single()
        assertEquals("item_Reply1", truncate.getString("item_id"))
        assertEquals(0, truncate.getInt("content_index"))
        assertEquals(heardMs, truncate.getInt("audio_end_ms"))
        delta(1, Base64.getEncoder().encodeToString(pcm16(4000, 20)))
        assertEquals(1, playback.size)
        assertTrue(errors.isEmpty())
    }

    private fun speechStarted() {
        session.receive("""{"type":"input_audio_buffer.speech_started","item_id":"item_Speech2","audio_start_ms":100}""")
        assertEquals(listOf(true), speech)
    }

    private fun assertFreshTurn() {
        session.receive("""{"type":"input_audio_buffer.speech_stopped","item_id":"item_Speech2","audio_end_ms":900}""")
        assertEquals(listOf(true, false), speech)
        backlogMs = 0
        response(2)
        delta(1, Base64.getEncoder().encodeToString(pcm16(4000, 20)))
        delta(2, Base64.getEncoder().encodeToString(pcm16(0, 20)))
        assertEquals(2, playback.size)
        assertArrayEquals(ShortArray(320), playback.last())
        assertTrue(errors.isEmpty())
    }

    @Test fun speechStartTruncatesUnheardAudioAndFreshResponsePlaysAfterSpeechStops() {
        startBackloggedReply()
        speechStarted()
        assertInterrupted(heardMs = 40)
        assertTrue(events("response.cancel").isEmpty()) // Server VAD already cancels the reply.
        assertFreshTurn()
    }

    @Test fun manualInterruptCancelsActiveResponseAndDropsLateAudio() {
        startBackloggedReply()
        now += 20
        session.interrupt()
        assertEquals("resp_Audio1", events("response.cancel").single().getString("response_id"))
        assertInterrupted(heardMs = 60)
        speechStarted()
        assertFreshTurn()
    }

    private fun assertInvalidAudio(encoded: String) {
        handshake()
        response(1)
        delta(1, encoded)
        assertTrue(playback.isEmpty())
        assertTrue(errors.single().isNotBlank())
    }

    @Test fun completedResponseStillTruncatesUnheardGlassesPlayback() {
        startBackloggedReply()
        session.receive("""{"type":"response.done","response":{"id":"resp_Audio1","status":"completed","output":[]}}""")
        session.backlog(25)
        now += 5
        session.interrupt()
        assertInterrupted(80)
        assertTrue(events("response.cancel").isEmpty())
    }

    @Test fun interruptedPendingToolReplyCannotSpeakOverTheNextQuestion() {
        handshake()
        speechStarted()
        session.receive("""{"type":"input_audio_buffer.speech_stopped"}""")
        response(1)
        session.receive("""{"type":"response.done","response":{"id":"resp_Audio1","status":"completed",
            "output":[{"type":"function_call","status":"completed","call_id":"call_1","name":"propose_phone_task",
            "arguments":"{\"text\":\"Open Maps\"}"}]}}""")
        assertEquals(listOf("Open Maps"), proposals)
        assertEquals(1, events("response.create").size)
        session.receive("""{"type":"input_audio_buffer.speech_started"}""")
        session.receive("""{"type":"input_audio_buffer.speech_stopped"}""")
        response(2)
        delta(2, Base64.getEncoder().encodeToString(pcm16(900, 20)))
        assertTrue(playback.isEmpty())
        assertEquals("resp_Audio2", events("response.cancel").single().getString("response_id"))
        response(3)
        delta(3, Base64.getEncoder().encodeToString(pcm16(800, 20)))
        assertEquals(320, playback.single().size)
        assertTrue(errors.isEmpty())
    }

    @Test fun mismatchedPcmFormatNeverReleasesBufferedMicAudio() {
        session.receive("""{"type":"session.created","session":{"type":"realtime"}}""")
        session.receive("""{"type":"session.updated","session":{"type":"realtime","audio":{
            "input":{"format":{"type":"audio/pcm","rate":16000}},"output":{"format":{"type":"audio/pcm","rate":24000}}}}}""")
        session.append(pcm16(400, 20))
        assertFalse(session.ready)
        assertTrue(events("input_audio_buffer.append").isEmpty())
        assertEquals(1, errors.size)
    }

    @Test fun serverErrorsDoNotEchoPrivateInputOrReleaseMoreAudio() {
        handshake()
        session.receive("""{"type":"error","error":{"code":"invalid_api_key","message":"private test value"}}""")
        assertFalse(errors.single().contains("private test value"))
        session.append(pcm16(200, 20))
        assertTrue(events("input_audio_buffer.append").isEmpty())
    }
    @Test fun malformedBase64ReportsAnErrorWithoutPlayback() = assertInvalidAudio("%%%%")

    @Test fun incompletePcm16SampleReportsAnErrorWithoutPlayback() = assertInvalidAudio("AQ==")
}
