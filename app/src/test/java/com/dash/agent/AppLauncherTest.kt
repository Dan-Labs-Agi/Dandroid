package com.dash.agent

import com.dash.agent.AppLauncher.App
import com.dash.control.GeminiProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AppLauncherTest {
    private val apps = listOf(App("Spotify", "music"), App("WhatsApp", "wa"), App("WhatsApp Business", "wab"),
        App("Google Maps", "maps"), App("Google Meet", "meet"), App("Chrome", "chrome"), App("Chrome", "chrome"))
    private fun match(name: String) = AppLauncher.match(name, apps).map { it.pkg }

    @Test fun exactNameWinsOverLongerNames() = assertEquals(listOf("wa"), match("whats app"))
    @Test fun partOfANameFindsTheApp() = assertEquals(listOf("maps"), match("Maps"))
    @Test fun duplicateIconsAreOneApp() = assertEquals(listOf("chrome"), match("chrome"))
    @Test fun ambiguousNameIsNotGuessed() = assertEquals(listOf("maps", "meet"), match("google"))
    @Test fun unknownOrEmptyNameFindsNothing() {
        assertEquals(emptyList<String>(), match("netflix"))
        assertEquals(emptyList<String>(), match(" - "))
    }

    @Test fun modelCallOpensByNameAndRejectsBlank() {
        val act = GeminiProtocol.request("open_app", JSONObject("""{"name":" Spotify ","note":"Opening Spotify"}"""))
        assertEquals(Action.OpenApp("Spotify"), (act as GeminiProtocol.Request.Act).action)
        assertThrows(ActionParser.Invalid::class.java) { GeminiProtocol.request("open_app", JSONObject("""{"name":" "}""")) }
    }
}
