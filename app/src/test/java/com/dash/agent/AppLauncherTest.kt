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

    private val phone = ("Phone,PhonePe,Paytm,Google Pay,Google Meet,Flipkart,Zomato,Swiggy,Myntra,Meesho,Nykaa,Blinkit,Zepto,BigBasket," +
        "JioHotstar,JioMart,JioSaavn,Gaana,MakeMyTrip,Truecaller,Lenskart,Mobikwik,BHIM,Axis Mobile,WhatsApp,WhatsApp Business," +
        "Instagram,Facebook,Spotify,YouTube,Netflix,LinkedIn,Snapchat,Telegram,Discord,Chrome,Maps,Settings,Contacts,Messages," +
        "Clock,Calculator,Calendar,Camera,Files,Weather,Notes,Recorder,Drive,X").split(",").map { App(it, it) }
    /** What open() would launch on [phone]. */
    private fun opened(name: String) = AppLauncher.match(name, phone).ifEmpty { listOfNotNull(AppLauncher.soundsLike(name, phone)) }.map { it.label }

    @Test fun misheardNameOpensTheAppItSoundsLike() {
        // The first two are what the recogniser made of recorded clips; the rest are written by hand.
        mapOf("payte aim" to "Paytm", "Clipa card" to "Flipkart", "pay team" to "Paytm", "flip card" to "Flipkart", "so mato" to "Zomato",
            "swiggie" to "Swiggy", "min tra" to "Myntra", "misho" to "Meesho", "nika" to "Nykaa", "blink kit" to "Blinkit", "zip to" to "Zepto",
            "big basked" to "BigBasket", "geo hotstar" to "JioHotstar", "geo savan" to "JioSaavn", "ghana" to "Gaana",
            "make my drip" to "MakeMyTrip", "true collar" to "Truecaller", "lens card" to "Lenskart", "moby quick" to "Mobikwik",
            "bheem" to "BHIM", "phone pay" to "PhonePe", "google pe" to "Google Pay", "whats up" to "WhatsApp", "net flicks" to "Netflix",
            "spotty fi" to "Spotify").forEach { (heard, app) -> assertEquals(heard, listOf(app), opened(heard)) }
    }

    @Test fun ordinaryWordsAndOtherAppsOpenNothing() =
        listOf("the door", "bottom", "button", "tomato", "monitor", "click", "water", "things", "snapshot", "blanket", "discount", "credit card",
            "clip board", "shopping cart", "basket ball", "book my ticket", "instant coffee", "spot light", "the diagram", "form is", "my phone",
            "phones", "phone book", "phone call", "google play", "google fit", "ICICI iMobile", "PayPal", "Signal", "Teams")
            .forEach { assertEquals(it, emptyList<String>(), opened(it)) }

    @Test fun phoneIsOnlyEverTheDialer() {
        assertEquals(listOf("Phone"), opened("phone"))
        val noDialer = phone.filter { it.label != "Phone" }
        assertEquals(emptyList<App>(), AppLauncher.match("Phone", noDialer))
        assertEquals(null, AppLauncher.soundsLike("Phone", noDialer))
    }

    @Test fun twoAppsThatSoundAlikeAreNotGuessed() =
        assertEquals(null, AppLauncher.soundsLike("payte aim", listOf(App("Paytm", "a"), App("Pay Team", "b"))))

    @Test fun modelCallOpensByNameAndRejectsBlank() {
        val act = GeminiProtocol.request("open_app", JSONObject("""{"name":" Spotify ","note":"Opening Spotify"}"""))
        assertEquals(Action.OpenApp("Spotify"), (act as GeminiProtocol.Request.Act).action)
        assertThrows(ActionParser.Invalid::class.java) { GeminiProtocol.request("open_app", JSONObject("""{"name":" "}""")) }
    }
}
