package com.dash

import com.dash.agent.safety.ScreenInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GauntletResultTest {
    @Test fun nodesOfAPrivateScreenAreNotDumped() = runBlocking {
        val plain = ScreenInfo("fixture.calculator", listOf("12+34"))
        suspend fun allowed(read: ScreenInfo, dumped: ScreenInfo, lastFill: Long? = null) =
            GauntletNodes.allowed(read, dumped, 10_000, lastFill)
        assertTrue(allowed(plain, plain))
        val private = listOf(plain.copy(secretVisible = true), plain.copy(locked = true), plain.copy(readable = false),
            plain.copy(texts = listOf("Enter your UPI PIN")))
        for (screen in private) {
            assertFalse(allowed(screen, plain))
            // Only the refreshed or hidden nodes show it.
            assertFalse(allowed(plain, screen))
        }
        assertFalse("Another window came up", allowed(plain.copy(pkg = "fixture.other"), plain))
        assertFalse("Just after a vault fill", allowed(plain, plain, lastFill = 9_000))
    }

    private val log = listOf(
        "12-25 10:00:00.000 gauntlet: submit old",
        "12-25 10:00:01.000 custom task: model reported completion",
        "12-25 23:59:59.500 gauntlet: submit t1",
        "12-25 23:59:59.600 custom session: ready, voice=false",
        "12-26 00:00:00.100 custom task: model 450 ms",
        "12-26 00:00:00.500 custom task: action delivered, act 300 ms",
        "12-26 00:00:01.000 custom task: settle 200 ms",
        "12-26 00:00:01.700 custom task: model 600 ms (reused, server 106 ms)",
        "12-26 00:00:01.900 custom task: action refused (send), act 20 ms",
        "12-26 00:00:02.500 custom task: action delivered, act 310 ms",
        "12-26 00:00:03.000 custom task: model did not complete",
    )

    @Test fun readsOnlyTheNamedRunAcrossMidnight() {
        val result = GauntletResult.parse(log, "gauntlet: submit t1")
        assertFalse(result.getBoolean("success"))
        assertEquals("did_not_complete", result.getString("end"))
        assertEquals(1000L, result.getLong("first_action_ms"))
        assertEquals("[2000]", result.getJSONArray("action_gaps_ms").toString())
        assertEquals("[450,600]", result.getJSONArray("model_ms").toString())
        assertEquals("[\"send\"]", result.getJSONArray("refusals").toString())
        assertEquals(106L, result.getJSONArray("events").getJSONObject(4).getLong("server_ms"))
        assertEquals(3500L, result.getLong("total_ms"))
        assertEquals(8, result.getJSONArray("events").length())
    }

    @Test fun successComesOnlyFromTheCompletionLine() {
        assertTrue(GauntletResult.parse(log, "gauntlet: submit old").getBoolean("success"))
        val missing = GauntletResult.parse(log, "gauntlet: submit none")
        assertFalse(missing.getBoolean("success"))
        assertEquals("no_result", missing.getString("end"))
        assertTrue(missing.isNull("first_action_ms"))
    }

    @Test fun eachDifferentScreenIsKeptOnceWithItsTimeUpToTheLimit() {
        val file = java.io.File.createTempFile("screens", ".txt").apply { delete(); deleteOnExit() }
        var clock = 0L
        val screens = GauntletScreens(file, max = 150) { clock++ }
        screens.add("fixture.one", listOf("Display", "Brightness"))
        screens.add("fixture.one", listOf("Display", "Brightness")) // the same screen again
        screens.add("fixture.two", listOf("Sound"))
        screens.add("fixture.one", listOf("Display", "Brightness")) // seen again later: a new line
        val lines = file.readLines().map { org.json.JSONObject(it) }
        assertEquals(listOf("fixture.one", "fixture.two", "fixture.one"), lines.map { it.getString("app") })
        assertEquals(listOf(0L, 1L, 2L), lines.map { it.getLong("ms") })
        assertEquals("""["Display","Brightness"]""", lines[0].getJSONArray("texts").toString())
        // Past the limit nothing more is written.
        screens.add("fixture.three", listOf("x"))
        assertEquals(3, file.readLines().size)
    }
}
