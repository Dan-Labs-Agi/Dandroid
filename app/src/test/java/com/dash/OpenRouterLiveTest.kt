package com.dash.control

import com.dash.control.OpenRouterProtocol.Event
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OpenRouterLiveTest {
    @Test fun configureUsesTheRealtimeSchema() {
        val body = JSONObject(OpenRouterProtocol.configure(voice = true))
        assertEquals("session.update", body.getString("type"))
        val session = body.getJSONObject("session")
        assertEquals("realtime", session.getString("type"))
        assertEquals("audio", session.getJSONArray("output_modalities").getString(0))
        assertEquals(24_000, session.getJSONObject("audio").getJSONObject("input").getJSONObject("format").getInt("rate"))
        assertEquals(11, session.getJSONArray("tools").length())
        assertEquals("auto", session.getString("tool_choice"))
    }

    @Test fun parsesCallsWithEncodedArguments() {
        val event = OpenRouterProtocol.parse(
            """{"type":"response.function_call_arguments.done","call_id":"c1","name":"tap","arguments":"{\"x\":3,\"y\":4}"}""")
        val call = (event as Event.Call).call
        assertEquals("c1", call.id)
        assertEquals(4, call.args.getInt("y"))
    }

    @Test fun parsesAudioInterruptionsAndKeepalives() {
        val audio = OpenRouterProtocol.parse("""{"type":"response.output_audio.delta","delta":"AQID"}""") as Event.Audio
        assertArrayEquals(byteArrayOf(1, 2, 3), audio.pcm)
        assertEquals(Event.Problem("invalid_audio"), OpenRouterProtocol.parse("""{"type":"response.output_audio.delta","delta":"*"}"""))
        assertEquals(Event.Interrupted, OpenRouterProtocol.parse("""{"type":"input_audio_buffer.speech_started"}"""))
        assertEquals(Event.Other, OpenRouterProtocol.parse("""{"type":"openrouter.keepalive"}"""))
        assertThrows(JSONException::class.java) { OpenRouterProtocol.parse("{}") }
    }

    @Test fun errorsKeepOnlyTheirCode() {
        assertEquals(Event.Problem("unsupported_option"),
            OpenRouterProtocol.parse("""{"type":"error","error":{"code":"unsupported_option","message":"secret"}}"""))
        assertEquals(Event.Problem("unknown"), OpenRouterProtocol.parse("""{"type":"error","error":{"code":"a secret"}}"""))
        assertNull(OpenRouterProtocol.closeProblem(1000, "client_closed"))
        assertTrue("credit" in OpenRouterProtocol.closeProblem(1008, "budget_exhausted")!!)
        assertFalse("secret" in OpenRouterProtocol.closeProblem(1011, "a secret reason")!!)
    }

    @Test fun resultsAnswerTheirCall() {
        val call = GeminiProtocol.Event.Call("c9", "tap", JSONObject())
        val item = JSONObject(OpenRouterProtocol.result(call, "No")).getJSONObject("item")
        assertEquals("function_call_output", item.getString("type"))
        assertEquals("c9", item.getString("call_id"))
        assertEquals("No", JSONObject(item.getString("output")).getString("error"))
    }

    @Test fun aTaskCarriesTheScreenUnlessItIsPrivate() {
        fun content(jpeg: ByteArray?) = JSONObject(OpenRouterProtocol.message("Open Maps", jpeg)).getJSONObject("item").getJSONArray("content")
        val seen = content(byteArrayOf(1, 2, 3))
        assertEquals("data:image/jpeg;base64,AQID", seen.getJSONObject(0).getString("image_url"))
        assertEquals("Open Maps", seen.getJSONObject(1).getString("text"))
        assertEquals("input_text", content(null).getJSONObject(0).getString("type"))
    }

    @Test fun aRepeatedTapIsHeldBackOnce() {
        val taps = RepeatTaps()
        fun call(name: String, x: Int = 0, y: Int = 0) = taps.holdBack(GeminiProtocol.Event.Call("c", name, JSONObject().put("x", x).put("y", y)))
        assertFalse(call("tap", 800, 400))
        assertFalse(call("wait"))
        assertTrue("A repeat is questioned, even after waiting", call("tap", 810, 395))
        assertFalse("Insisting works", call("tap", 800, 400))
        assertFalse("and the spot stays open", call("tap", 800, 400))
        assertFalse(call("tap", 800, 600))
        assertTrue(call("tap", 800, 600))
        assertFalse(call("go_back"))
        assertFalse("Another action starts over", call("tap", 800, 600))
        taps.forget()
        assertFalse("A tap that failed may be retried", call("tap", 800, 600))
    }

    @Test fun audioSendsOnlyWhatWasRead() {
        assertEquals("AQI=", JSONObject(OpenRouterProtocol.audio(byteArrayOf(1, 2, 3, 4), 2)).getString("audio"))
    }
}
