package com.dash.agent

import com.dash.agent.safety.Place
import com.dash.agent.safety.ScreenInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PlanRunnerTest {
    /** A shopping app. [after] changes the screen when a button is pressed. */
    private class Phone(vararg first: Element, val after: Phone.(Element) -> Unit = { e -> toggle(e) }) : PlanPhone {
        var screen = first.toList()
        var pkg = "com.shop"
        var window = 7L
        var extra = listOf<String>()
        val pressed = ArrayList<String>()
        val pointed = ArrayList<List<String>>()
        var stopAfter = Int.MAX_VALUE
        var refuse = false
        override val stopped get() = pressed.size >= stopAfter
        override suspend fun read(): PlanScreen {
            if (loading != null && --readings <= 0) loading!!.also { loading = null }()
            return PlanScreen(ScreenInfo(pkg, screen.map { it.label } + extra), screen, window, field)
        }
        override suspend fun point(cursors: List<Pair<String, Pair<Int, Int>>>) { pointed += cursors.map { it.first } }
        override suspend fun press(cursor: String, element: Element): Boolean {
            assertTrue("Only pressed what is on the screen now", screen.any { it === element })
            if (refuse) return false
            pressed += element.label
            after(element)
            return true
        }
        val apps = mapOf("Spotify" to "com.spotify", "PhonePe" to "com.phonepe.app")
        var field = false
        var searches = true
        val typed = ArrayList<String>()
        /** What the screen becomes a few readings after something happens, like a real app loading. */
        var loading: (Phone.() -> Unit)? = null
        var readings = 0
        fun soon(change: Phone.() -> Unit) { loading = change; readings = 3 }
        override suspend fun app(name: String) = apps[name]
        override suspend fun open(pkg: String): Boolean { this.pkg = pkg; screen = emptyList(); window++; pressed += "open"; after(OPEN); return true }
        override suspend fun type(text: String) = field.also { if (it) typed += text }
        override suspend fun search() = (field && searches).also { if (it) { pressed += "enter"; after(ENTER) } }
        fun toggle(e: Element) { screen = screen.map { if (it === e && it.on != null) it.copy(on = !it.on) else it } }
    }

    private companion object {
        val OPEN = Element("open", 0, 0, 0, 0)
        val ENTER = Element("enter", 0, 0, 0, 0)
    }

    /** Spotify, more or less: the tab and the search box have names that can't be known exactly. */
    private fun spotify(tab: String = "Search, Tab 2 of 4", hint: String = "What do you want to listen to?") = Phone(milk) { e ->
        when (e.label) {
            "open" -> soon { screen = listOf(box("Home, Tab 1 of 4", 900, null), box(tab, 950, null)) }
            tab -> soon { window++; screen = listOf(box(hint, 100, null).copy(place = Place.FIELD)) }
            hint -> soon { window++; field = true }
            "enter" -> soon { window++; field = false; screen = listOf(box("Kesariya", 200, null)) }
        }
    }
    private val searching = arrayOf(Stage(open = "Spotify"), stage("Search"),
        Stage(listOf(press("Search box")), type = "Kesariya", enter = true, expect = "Kesariya"))

    @Test fun onePlanOpensAnAppAndSearches() {
        val phone = spotify()
        val result = run(phone, *searching, note = "Search for a song on Spotify")
        assertNull(result.problem)
        assertEquals(listOf("open", "Search, Tab 2 of 4", "What do you want to listen to?", "enter"), phone.pressed)
        assertEquals(listOf("Kesariya"), phone.typed)
        assertFalse("What was typed stays out of the log", result.done.any { "Kesariya" in it })
    }

    @Test fun aFieldThatIsReadyNeedsNoPress() {
        val phone = Phone(milk) { e ->
            if (e.label == "open") soon { screen = listOf(box("Find", 50, null)) }
            if (e.label == "Find") soon { window++; field = true; screen = listOf(box("Recent", 300, null)) }
        }
        assertNull(run(phone, Stage(open = "Spotify"), stage("Find"), Stage(listOf(press("Search box")), type = "Kesariya")).problem)
        assertEquals(listOf("open", "Find"), phone.pressed)
        assertEquals(listOf("Kesariya"), phone.typed)
    }

    @Test fun theSameNameOnTheNextScreenIsNotPressedOnTheOldOne() {
        var screens = 0
        val phone = Phone(box("Search", 900, null)) { if (it.label == "Search") soon { screens++; window++; screen = listOf(box("Search", 100, null)) } }
        assertNull(run(phone, stage("Search"), stage("Search")).problem)
        assertEquals(1, screens)
        assertEquals(2, phone.pressed.size)
    }

    @Test fun aWrongGuessStopsThereAndSaysSo() {
        val phone = spotify(tab = "Explore")
        val result = run(phone, *searching)
        assertTrue(result.problem, "stage 2 of 3" in result.problem!! && "Search" in result.problem!!)
        assertEquals(listOf("opened Spotify"), result.done)
        assertEquals(listOf("open"), phone.pressed)
    }

    @Test fun plansNeverOpenPaymentAppsOrSend() {
        val pay = Phone(milk)
        assertNotNull(run(pay, Stage(open = "PhonePe")).problem)
        assertNotNull(run(pay, Stage(open = "Zomato")).problem)
        assertTrue(pay.pressed.isEmpty())
        val chat = Phone(milk).apply { field = true; searches = false }
        assertTrue("Enter in a chat could send", "Enter" in run(chat, Stage(type = "Hello", enter = true)).problem!!)
        assertTrue(chat.pressed.isEmpty())
        val secret = Phone(milk).apply { field = true }
        for (text in listOf("my pin is 4821", "{{vault:wifi}}")) assertNotNull(text, run(secret, Stage(type = text)).problem)
        assertNotNull("No field", run(Phone(milk), Stage(type = "Hello")).problem)
        assertTrue(secret.typed.isEmpty())
    }

    private fun box(name: String, y: Int, on: Boolean? = false) = Element(name, 50, y, 950, y + 40, on = on)
    private val milk = box("Milk", 100)
    private val eggs = box("Eggs", 200)
    private val next = box("Next", 900, null)
    private fun press(name: String, on: Boolean? = null, at: Pair<Int, Int>? = null) = Press(name, name, at, on)
    private fun stage(vararg names: String, expect: String = "") = Stage(names.map { press(it) }, expect)
    private fun run(phone: Phone, vararg stages: Stage, note: String = "Fill the basket") = runBlocking {
        PlanRunner(phone, waitMs = 80, openMs = 150, changeMs = 40, exactMs = 30, pollMs = 3).run(Plan(stages.toList(), note), 7)
    }

    @Test fun cursorsMoveTogetherAndStagesRunInOrder() {
        val phone = Phone(milk, eggs, next) { if (it.label == "Next") { window++; screen = listOf(box("Done", 500, null)) } else toggle(it) }
        val result = run(phone, stage("Milk", "Eggs"), stage("Next", expect = "Done"), stage("Done"))
        assertNull(result.problem)
        assertEquals(listOf("Milk", "Eggs", "Next", "Done"), phone.pressed)
        assertEquals(listOf(listOf("Milk", "Eggs"), listOf("Next"), listOf("Done")), phone.pointed)
    }

    @Test fun aListThatMovesItsRowsStillGetsTheRightPresses() {
        // Ticking a row removes it, and the rest move up into its place.
        val phone = Phone(milk, eggs, box("Bread", 300)) { e ->
            screen = screen.filter { it !== e }.mapIndexed { i, row -> box(row.label, 100 + 100 * i) }
        }
        assertNull(run(phone, stage("Milk", "Eggs", "Bread")).problem)
        assertEquals(listOf("Milk", "Eggs", "Bread"), phone.pressed)
    }

    @Test fun nothingIsPressedUnlessTheWholeStageCanBe() {
        for (bad in listOf("Missing", "Pay now", "Send", "Milk")) {
            val phone = Phone(milk, eggs, box("Pay now", 300, null), box("Send", 400, null))
            val result = run(phone, stage("Milk", bad))
            assertNotNull(bad, result.problem)
            assertEquals(bad, emptyList<String>(), phone.pressed)
        }
        val phone = Phone(milk, eggs)
        assertNotNull("The model saw another screen", runBlocking { PlanRunner(phone).run(Plan(listOf(stage("Milk")), ""), 6) }.problem)
        assertTrue(phone.pressed.isEmpty())
    }

    @Test fun anUnexpectedScreenStopsTheRest() {
        val dialog = Phone(milk, eggs) { window++ }
        val result = run(dialog, stage("Milk", "Eggs"))
        assertTrue("screen changed" in result.problem!!)
        assertEquals("What was done is reported", listOf("Milk: pressed"), result.done)

        val other = Phone(milk, next) { if (it.label == "Next") pkg = "com.other" else toggle(it) }
        assertTrue("Another app" in run(other, stage("Next"), stage("Milk")).problem!!)
        assertEquals(listOf("Next"), other.pressed)

        val secret = Phone(milk, next) { extra = listOf("Your OTP is 482193") }
        assertTrue("private" in run(secret, stage("Next"), stage("Milk")).problem!!)
        assertEquals(listOf("Next"), secret.pressed)
    }

    @Test fun aStageMustWorkBeforeTheNextStarts() {
        val stuck = Phone(milk, next) {}
        assertTrue("did not turn on" in run(stuck, stage("Milk"), stage("Next")).problem!!)
        assertEquals(listOf("Milk"), stuck.pressed)
        val missing = Phone(milk, next)
        assertTrue("expected" in run(missing, stage("Milk", expect = "Basket"), stage("Next")).problem!!)
        assertEquals(listOf("Milk"), missing.pressed)
        assertNotNull(run(Phone(milk).apply { refuse = true }, stage("Milk")).problem)
    }

    @Test fun switchesAlreadyRightAreLeftAlone() {
        val phone = Phone(box("Milk", 100, on = true), eggs)
        val result = run(phone, Stage(listOf(press("Milk", on = true), press("Eggs", on = true))))
        assertNull(result.problem)
        assertEquals(listOf("Eggs"), phone.pressed)
        assertEquals("Milk: already on", result.done.first())
    }

    @Test fun theOwnerCanStopItMidway() {
        val phone = Phone(milk, eggs).apply { stopAfter = 1 }
        assertTrue("owner" in run(phone, stage("Milk", "Eggs")).problem!!)
        assertEquals(listOf("Milk"), phone.pressed)
    }

    @Test fun buttonsWithTheSameNameNeedAPosition() {
        val phone = Phone(box("Like", 100, null), box("Like", 500, null))
        assertTrue("2 buttons" in run(phone, stage("Like")).problem!!)
        assertNull(run(phone, Stage(listOf(press("Like", at = 500 to 510)))).problem)
        val row = Phone(box("Milk", 100, null), Element("Milk", 60, 110, 100, 130, on = false))
        assertNull("A checkbox in a row of the same name is one button", run(row, stage("Milk")).problem)
        val shifting = Phone(milk, box("Like", 300, null), box("Like", 600, null)) {
            screen = listOf(box("Like", 200, null), box("Like", 500, null))
        }
        assertTrue("moved" in run(shifting, Stage(listOf(press("Milk"), press("Like", at = 500 to 320)))).problem!!)
        assertEquals(listOf("Milk"), shifting.pressed)
        // Positions the model gave are for the screen it saw, not for a later one.
        val later = Phone(next) { window++; screen = listOf(box("Like", 100, null), box("Like", 500, null)) }
        assertNotNull(run(later, stage("Next"), Stage(listOf(press("Like", at = 500 to 510)))).problem)
        assertEquals(listOf("Next"), later.pressed)
    }
}
