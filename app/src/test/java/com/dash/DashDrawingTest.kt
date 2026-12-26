package com.dash.control

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class DashDrawingTest {
    private val blue = 0xff4fc3f7.toInt()

    private fun parse(vararg paths: Any) =
        DrawingShapes.parse(JSONObject().put("paths", JSONArray(paths.toList())))

    private fun path(d: String) = JSONObject().put("d", d)

    @Test fun goodPathsParseAndBadOnesAreSkippedOrClamped() {
        val good = path("M10,50L90-5").put("color", "#ff0080").put("width", 3).put("fill", true)
        val arc = path("m5 5a5 5 0 1010 0z").put("color", "red").put("width", 500)
        val thin = path("M1e1 .5.5 9").put("width", -4)
        val bad = listOf("", "L10 10", "10 10", "M10 10", "M1 1 L5", "M1 1 X5 5", "M1 1 L5 5; DROP", "M1 1 L1e99 5",
            "M1 1 A0 5 0 0 1 9 9", "M1 1 L" + "5 5 ".repeat(500)).map(::path)

        assertEquals(listOf(
            DrawingShapes.Shape("M 10 50L 90 -5", 0xffff0080.toInt(), 3f, true),
            DrawingShapes.Shape("m 5 5a 5 5 0 1 0 10 0z", blue, 10f, false),
            DrawingShapes.Shape("M 1e1 .5 .5 9", blue, .5f, false),
        ), parse(good, "not a path", *bad.toTypedArray(), arc, thin))

        assertEquals(60, parse(*Array(100) { path("M0 0H9") }).size)
        assertEquals(emptyList<DrawingShapes.Shape>(), DrawingShapes.parse(JSONObject().put("paths", "M0 0H9")))
    }
}
