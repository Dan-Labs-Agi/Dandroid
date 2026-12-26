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

    /** From his words, as both recognizers wrote them, to what is drawn and where. */
    @Test fun aRequestToDrawOnTheScreenIsRoutedAndPlacedOrHonestlyRefused() {
        val said = Said(Said.Began.NAME).apply { text = "Hey Dani, scribble on my face."; other = "Hey, Danny, scribble on my face" }
        val (words, _, sure) = said.meaning()
        assertEquals("scribble on my face" to true, words.trimEnd('.') to sure)
        val memory = Memory(java.io.File.createTempFile("dash", ".json").apply { delete(); deleteOnExit() })
        val decision = kotlinx.coroutines.runBlocking {
            Orchestrator.decide(words, emptyList(), memory, true) { _, _ -> """{"kind":"mark","say":"scribble on my face"}""" }
        }
        assertEquals(Orchestrator.Kind.MARK to "scribble on my face", decision?.kind to decision?.say)

        val reply = JSONObject("""{"found":true,"box":[340,290,530,430],"paths":[{"d":"M5 5 L95 95","color":"#FF4451","width":3}]}""")
        assertEquals(listOf(.34f, .29f, .53f, .43f), DrawingShapes.place(reply)?.toList())
        assertEquals(1, DrawingShapes.parse(reply).size)
        for (bad in listOf("""{"found":false}""", """{"box":[340,290,530,430]}""", """{"found":true}""", """{"found":true,"box":[340,290,530]}""",
            """{"found":true,"box":[530,290,340,430]}""", """{"found":true,"box":[0,0,1080,2400]}""", """{"found":true,"box":["a",0,9,9]}""",
            """{"found":true,"box":[100,100,101,101]}""")) assertEquals(bad, null, DrawingShapes.place(JSONObject(bad)))
    }

    /** A picture is only ever line geometry: nothing in it can load, link or run anything. */
    @Test fun scriptsLinksAndOversizedPicturesDrawNothing() {
        for (d in listOf("<svg onload=alert(1)>", "<script>alert(1)</script>", "url(https://example.com/a.svg#p)", "javascript:alert(1)",
            "M0 0 L9 9 <image href='file:///sdcard/a.png'/>", "M0 0 L9 9&#x3c;script", "M0 0 L" + "5 5 ".repeat(5_000), "M0 0 LNaN 5"))
            assertEquals(d.take(40), emptyList<DrawingShapes.Shape>(), parse(path(d)))
        assertEquals(emptyList<DrawingShapes.Shape>(), parse(JSONObject().put("href", "https://example.com/a.svg"),
            JSONObject().put("d", JSONObject().put("url", "file:///sdcard/a.png")), JSONObject.NULL))
        // A link where the colour goes is no colour, and the line keeps its own.
        assertEquals(listOf(blue), parse(path("M0 0H9").put("color", "url(https://example.com/a)")).map { it.color })
    }

    @Test fun aSmallTargetIsLookedAtAgainAndPlacedOnTheWholePicture() {
        // A small face low on a 576 by 1280 picture.
        val face = floatArrayOf(.363f, .618f, .448f, .670f)
        val square = DrawingShapes.closer(face, 576, 1280)!!
        assertEquals(listOf(134, 724, 199), square.toList())
        val whole = DrawingShapes.whole(floatArrayOf(.25f, .5f, .75f, 1f), square, 576, 1280)
        for ((index, pixels) in listOf(183.75f, 823.5f, 283.25f, 923f).withIndex())
            assertEquals(pixels, whole[index] * if (index % 2 == 0) 576 else 1280, .01f)
        // In a corner the square stays inside the picture; a target that fills the screen needs no closer look.
        assertEquals(listOf(480, 1184, 96), DrawingShapes.closer(floatArrayOf(.98f, .99f, 1f, 1f), 576, 1280)!!.toList())
        assertEquals(null, DrawingShapes.closer(floatArrayOf(.05f, .22f, .95f, .28f), 576, 1280))
    }
}
