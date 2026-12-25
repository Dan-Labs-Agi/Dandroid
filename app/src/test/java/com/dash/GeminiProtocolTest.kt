package com.dash.control

import com.dash.agent.Action
import com.dash.agent.ActionParser
import com.dash.control.GeminiProtocol.Event
import com.dash.control.GeminiProtocol.Request
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.VideoFrame
import java.nio.ByteBuffer

class GeminiProtocolTest {
    private fun act(name: String, args: String) =
        (GeminiProtocol.request(name, JSONObject(args)) as Request.Act).action
    private fun refused(name: String, args: String) {
        assertThrows(ActionParser.Invalid::class.java) { GeminiProtocol.request(name, JSONObject(args)) }
    }

    @Test fun everyDeclaredFunctionIsUnderstood() {
        val sample = mapOf("x" to 500, "y" to 250, "from_x" to 1, "from_y" to 2, "to_x" to 3, "to_y" to 4,
            "stages" to org.json.JSONArray("""[{"presses":[{"cursor":"A","button":"Milk","set":"on"}]}]"""),
            "direction" to "down", "text" to "hi", "button" to "Post", "app" to "Maps", "note" to "Open", "success" to true, "summary" to "Done")
        for (voice in listOf(true, false)) {
            val tools = GeminiProtocol.create(voice).getJSONArray("tools")
            assertEquals(13, tools.length())
            for (i in 0 until tools.length()) {
                val tool = tools.getJSONObject(i)
                assertEquals("function", tool.getString("type"))
                val schema = tool.getJSONObject("parameters")
                val args = JSONObject()
                for (key in schema.getJSONObject("properties").keys()) args.put(key, sample.getValue(key))
                assertEquals(args.length(), schema.getJSONArray("required").length())
                GeminiProtocol.request(tool.getString("name"), args) // must not throw
            }
        }
    }

    @Test fun createFollowsTheLiveInteractionsShape() {
        val body = GeminiProtocol.create(voice = true)
        assertEquals("gemini-live-1", body.getString("model"))
        assertFalse(body.getBoolean("store"))
        assertFalse("A live interaction is created by leaving input out", body.has("input"))
        assertTrue("UNTRUSTED" in body.getString("system_instruction"))
        assertEquals(1, body.getJSONObject("generation_config").getJSONArray("speech_config").length())
    }

    @Test fun coordinatesStayInOrder() {
        assertEquals(Action.Click(10, 900), act("tap", """{"x":10,"y":900,"note":"Open"}"""))
        assertEquals(Action.Drag(1, 2, 3, 4), act("swipe", """{"from_x":1,"from_y":2,"to_x":3,"to_y":4}"""))
    }

    @Test fun scrollNamesTheSideToReveal() {
        assertEquals(Action.Scroll(Action.Direction.DOWN), act("scroll", """{"direction":"down"}"""))
        assertEquals(Action.Scroll(Action.Direction.LEFT), act("scroll", """{"direction":"right"}"""))
        assertEquals(Action.Scroll(Action.Direction.RIGHT), act("scroll", """{"direction":"left"}"""))
    }

    @Test fun badCallsAreRefusedNotGuessed() {
        refused("tap", "{}")
        refused("tap", """{"x":10}""")
        refused("tap", """{"x":1001,"y":5}""")
        refused("tap", """{"x":-1,"y":5}""")
        refused("scroll", "{}")
        refused("scroll", """{"direction":"sideways"}""")
        refused("type_text", """{"text":""}""")
        refused("run_shell", """{"command":"ls"}""")
    }

    @Test fun parsesSingleAndBatchedEvents() {
        val call = """{"event_type":"function_call","call_id":"c1","name":"tap","arguments":{"x":1,"y":2}}"""
        val one = GeminiProtocol.parse(call).single() as Event.Call
        assertEquals("c1", one.id)
        assertEquals(2, one.args.getInt("y"))
        assertEquals(2, GeminiProtocol.parse("""{"events":[$call,{"event_type":"output.interrupted"}]}""").size)
        assertEquals(Event.Interrupted, GeminiProtocol.parse("""[$call,{"event_type":"output.interrupted"}]""")[1])
        val text = GeminiProtocol.parse("""{"event_type":"function_call","call_id":"c","name":"tap","arguments":"{\"x\":7}"}""")
        assertEquals(7, (text.single() as Event.Call).args.getInt("x"))
        for (bad in listOf("hello", "{}", """{"event_type":"function_call"}"""))
            assertThrows(JSONException::class.java) { GeminiProtocol.parse(bad) }
    }

    @Test fun onlyFinalStatusesEndTheSession() {
        fun status(value: String) =
            GeminiProtocol.parse("""{"event_type":"interaction.status_update","status":"$value"}""").single()
        for (going in listOf("in_progress", "requires_action", "idle")) assertEquals(Event.Other, status(going))
        assertEquals(Event.Ended(false), status("completed"))
        assertEquals(Event.Ended(true), status("failed"))
        assertEquals(Event.Other, GeminiProtocol.parse("""{"event_type":"interaction.requires_reconnection"}""").single())
    }

    @Test fun errorTextNeverLeavesTheParser() {
        val event = GeminiProtocol.parse("""{"event_type":"error","error":{"code":"my secret text","message":"secret"}}""").single()
        assertEquals(Event.Problem("unknown"), event)
        val shown = GeminiProtocol.httpProblem(400, """{"error":{"message":"secret","details":[{"reason":"API_KEY_INVALID"}]}}""")
        assertEquals("Gemini rejected the API key", shown)
        assertFalse("secret" in GeminiProtocol.httpProblem(500, "secret"))
        assertTrue("limit" in GeminiProtocol.httpProblem(429, ""))
    }

    @Test fun resultsMatchTheirCall() {
        val call = Event.Call("c9", "tap", JSONObject())
        val ok = JSONObject(GeminiProtocol.result(call, null))
        assertEquals("function_result", ok.getString("event_type"))
        assertEquals("c9", ok.getString("call_id"))
        assertEquals("tap", ok.getString("name"))
        assertFalse(ok.getBoolean("is_error"))
        val refused = JSONObject(GeminiProtocol.result(call, "No"))
        assertTrue(refused.getBoolean("is_error"))
        assertEquals("No", refused.getJSONObject("result").getString("error"))
    }

    @Test fun resultsListTheButtonsAndWhyAPictureIsMissing() {
        val call = Event.Call("c9", "tap", JSONObject())
        val shown = JSONObject(GeminiProtocol.result(call, null, GeminiProtocol.Shown(buttons = listOf("Post at 900,60"))))
        assertEquals("Post at 900,60", shown.getJSONObject("result").getJSONArray("buttons").getString(0))
        val late = JSONObject(GeminiProtocol.result(call, null, GeminiProtocol.Shown(problem = "Late")))
        assertFalse("A missing picture is not a failed action", late.getBoolean("is_error"))
        assertEquals("Late", late.getJSONObject("result").getString("screen"))
        assertEquals("Open Maps", GeminiProtocol.withButtons("Open Maps", GeminiProtocol.Shown()))
    }

    @Test fun aPlanIsReadOrRefusedWhole() {
        fun plan(stages: String) = (GeminiProtocol.request("run_plan", JSONObject("""{"stages":$stages,"note":"Shop"}""")) as Request.Run).plan
        val two = plan("""[{"presses":[{"cursor":"Milk","button":"Milk","set":"on"},{"cursor":"Eggs","button":"Eggs","x":5,"y":900}]},
            {"presses":[{"button":"Next"}],"expect":"Basket"}]""")
        assertEquals(listOf(2, 1), two.stages.map { it.presses.size })
        assertEquals(true, two.stages[0].presses[0].on)
        assertEquals(5 to 900, two.stages[0].presses[1].at)
        assertEquals("1", two.stages[1].presses[0].cursor)
        assertEquals("Basket", two.stages[1].expect)
        val six = (1..6).joinToString { """{"cursor":"$it","button":"$it"}""" }
        for (bad in listOf("[]", """[{"presses":[]}]""", """[{"presses":[{"cursor":"A"}]}]""", """[{"presses":[$six]}]""",
            """[{"presses":[{"button":"A","x":5}]}]""", """[{"presses":[{"button":"A","x":5,"y":1001}]}]""",
            """[{"presses":[{"button":"A","set":"maybe"}]}]""", """[{"presses":[{"cursor":"A","button":"A"},{"cursor":"A","button":"B"}]}]"""))
            assertThrows(bad, ActionParser.Invalid::class.java) { plan(bad) }
        refused("run_plan", "{}")
        val song = plan("""[{"open_app":"Spotify"},{"presses":[{"button":"Search"}],"type_text":"Kesariya","press_enter":true}]""")
        assertEquals("Spotify", song.stages[0].open)
        assertTrue(song.stages[0].presses.isEmpty())
        assertEquals("Kesariya", song.stages[1].type)
        assertTrue(song.stages[1].enter)
        assertEquals("Maps", (GeminiProtocol.request("open_app", JSONObject("""{"app":" Maps "}""")) as Request.Run).plan.stages.single().open)
        refused("open_app", "{}")
    }

    @Test fun aTapKeepsTheNameOfItsButton() {
        assertEquals("Post", (GeminiProtocol.request("tap", JSONObject("""{"x":1,"y":2,"button":" Post "}""")) as Request.Act).button)
        assertEquals("", (GeminiProtocol.request("tap", JSONObject("""{"x":1,"y":2}""")) as Request.Act).button)
    }

    @Test fun theLargestPictureFitsOneChannelMessage() {
        assertTrue(GeminiProtocol.picture(ByteArray(GeminiProtocol.MAX_JPEG)).toByteArray().size < 65_536)
    }

    @Test fun nv21DropsRowPaddingAndSwapsChroma() {
        fun plane(vararg v: Int) = ByteBuffer.wrap(ByteArray(v.size) { v[it].toByte() })
        val image = object : VideoFrame.I420Buffer {
            override fun getWidth() = 2
            override fun getHeight() = 2
            override fun getDataY() = plane(1, 2, 99, 3, 4, 99)
            override fun getDataU() = plane(5, 99)
            override fun getDataV() = plane(6, 99)
            override fun getStrideY() = 3
            override fun getStrideU() = 2
            override fun getStrideV() = 2
            override fun toI420() = this
            override fun retain() {}
            override fun release() {}
            override fun cropAndScale(x: Int, y: Int, w: Int, h: Int, sw: Int, sh: Int) = this
        }
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 6, 5), DashPeer.nv21(image))
    }

    @Test fun theModelComesFromTheChoiceThenTheKeys() {
        fun pick(saved: String?, vararg env: LiveProvider) = LiveProvider.pick(saved) { it in env }
        assertEquals(LiveProvider.OPENAI, pick(null))
        assertEquals(LiveProvider.GEMINI, pick(null, LiveProvider.OPENROUTER, LiveProvider.GEMINI))
        assertEquals(LiveProvider.OPENROUTER, pick(null, LiveProvider.OPENROUTER))
        assertEquals(LiveProvider.OPENROUTER, pick("OPENROUTER", LiveProvider.OPENROUTER, LiveProvider.GEMINI))
        assertEquals(LiveProvider.OPENAI, pick("OPENAI", LiveProvider.GEMINI))
        assertEquals("A saved OpenRouter choice needs its key", LiveProvider.OPENAI, pick("OPENROUTER"))
        assertEquals("Either key can run Gemini", LiveProvider.OPENROUTER, pick("GEMINI", LiveProvider.OPENROUTER))
        assertEquals(LiveProvider.GEMINI, pick("REMOVED", LiveProvider.GEMINI))
    }
}
