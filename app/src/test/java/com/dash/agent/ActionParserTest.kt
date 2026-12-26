package com.dash.agent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ActionParserTest {
    private fun action(json: String) = ActionParser.action(JSONObject(json))

    @Test fun parsesEveryAction() {
        assertEquals(Action.Click(500, 411), action("""{"action_type":"click","coordinate":[500,411]}"""))
        assertEquals(Action.LongPress(1, 2), action("""{"action_type":"long_press","coordinate":[1,2]}"""))
        assertEquals(Action.DoubleTap(3, 4), action("""{"action_type":"double_tap","coordinate":[3,4]}"""))
        assertEquals(Action.Drag(200, 300, 800, 700), action(
            """{"action_type":"drag","start_coordinate":[200,300],"end_coordinate":[800,700]}"""))
        assertEquals(Action.InputText("Héllo"), action("""{"action_type":"input_text","text":"Héllo"}"""))
        assertEquals(Action.Scroll(Action.Direction.DOWN), action("""{"action_type":"scroll","direction":"down"}"""))
        assertEquals(Action.Back, action("""{"action_type":"navigate_back"}"""))
        assertEquals(Action.Home, action("""{"action_type":"navigate_home"}"""))
        assertEquals(Action.Enter, action("""{"action_type":"keyboard_enter"}"""))
        assertEquals(Action.Wait, action("""{"action_type":"wait"}"""))
        assertEquals(Action.Answer("25"), action("""{"action_type":"answer","text":"25"}"""))
        assertEquals(Action.Status(true), action("""{"action_type":"status","goal_status":"complete"}"""))
        assertEquals(Action.Status(false), action("""{"action_type":"status","goal_status":"infeasible"}"""))
    }

    @Test fun rejectsMalformedActions() {
        for (bad in listOf(
            """{"action_type":"teleport"}""",
            """{"action_type":"click","coordinate":[1001,5]}""",
            """{"action_type":"click","coordinate":[5]}""",
            """{"action_type":"input_text","text":""}""",
            """{"action_type":"scroll","direction":"sideways"}""",
            """{"action_type":"status","goal_status":"maybe"}""",
        )) {
            try { action(bad); fail("Accepted: $bad") } catch (_: ActionParser.Invalid) {}
        }
    }
}
