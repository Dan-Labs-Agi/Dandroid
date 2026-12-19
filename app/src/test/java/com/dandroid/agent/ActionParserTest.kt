package com.dandroid.agent

import org.junit.Assert.*
import org.junit.Test

class ActionParserTest {
    private fun call(json: String) = "<think>reasoning</think>\n<summary>Open it.</summary>\n<tool_call>$json</tool_call>"

    @Test fun parsesEveryAction() {
        assertEquals(Action.Click(500, 411), ActionParser.parse(call("""{"action_type":"click","coordinate":[500,411]}""")))
        assertEquals(Action.LongPress(1, 2), ActionParser.parse(call("""{"action_type":"long_press","coordinate":[1,2]}""")))
        assertEquals(Action.DoubleTap(3, 4), ActionParser.parse(call("""{"action_type":"double_tap","coordinate":[3,4]}""")))
        assertEquals(Action.Drag(200, 300, 800, 700), ActionParser.parse(call(
            """{"action_type":"drag","start_coordinate":[200,300],"end_coordinate":[800,700]}""")))
        assertEquals(Action.InputText("Héllo"), ActionParser.parse(call("""{"action_type":"input_text","text":"Héllo"}""")))
        assertEquals(Action.Scroll(Action.Direction.DOWN), ActionParser.parse(call("""{"action_type":"scroll","direction":"down"}""")))
        assertEquals(Action.Back, ActionParser.parse(call("""{"action_type":"navigate_back"}""")))
        assertEquals(Action.Home, ActionParser.parse(call("""{"action_type":"navigate_home"}""")))
        assertEquals(Action.Enter, ActionParser.parse(call("""{"action_type":"keyboard_enter"}""")))
        assertEquals(Action.Wait, ActionParser.parse(call("""{"action_type":"wait"}""")))
        assertEquals(Action.Answer("25"), ActionParser.parse(call("""{"action_type":"answer","text":"25"}""")))
        assertEquals(Action.Status(true), ActionParser.parse(call("""{"action_type":"status","goal_status":"complete"}""")))
        assertEquals(Action.Status(false), ActionParser.parse(call("""{"action_type":"status","goal_status":"infeasible"}""")))
    }

    @Test fun readsSummaryAfterThinking() {
        assertEquals("Open it.", ActionParser.summary(call("""{"action_type":"wait"}""")))
        assertEquals("", ActionParser.summary("""<tool_call>{"action_type":"wait"}</tool_call>"""))
    }

    @Test fun ignoresToolCallsInsideThinking() {
        val raw = """<think><tool_call>{"action_type":"navigate_home"}</tool_call></think><tool_call>{"action_type":"wait"}</tool_call>"""
        assertEquals(Action.Wait, ActionParser.parse(raw))
    }

    @Test fun rejectsMalformedOutput() {
        for (bad in listOf(
            "no call at all",
            call("not json"),
            call("""{"action_type":"teleport"}"""),
            call("""{"action_type":"click","coordinate":[1001,5]}"""),
            call("""{"action_type":"click","coordinate":[5]}"""),
            call("""{"action_type":"input_text","text":""}"""),
            call("""{"action_type":"scroll","direction":"sideways"}"""),
            call("""{"action_type":"status","goal_status":"maybe"}"""),
            call("""{"action_type":"wait"}""") + "<tool_call>{\"action_type\":\"wait\"}</tool_call>",
        )) {
            try { ActionParser.parse(bad); fail("Accepted: $bad") } catch (_: ActionParser.Invalid) {}
        }
    }
}
