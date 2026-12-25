package com.dash

import android.view.inputmethod.EditorInfo
import com.dash.agent.Action
import com.dash.agent.AppLauncher.App
import com.dash.agent.Element
import com.dash.agent.safety.Place
import com.dash.agent.ScreenReader
import com.dash.control.ActResult
import com.dash.control.CustomDecision
import com.dash.control.CustomScreen
import com.dash.control.CustomTask
import com.dash.control.LiveError
import com.dash.control.Refusal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomTaskTest {
    private val wrong = Element("Wi-Fi", 0, 0, 500, 100)
    private val wanted = Element("Bluetooth", 0, 100, 500, 300)
    private val first = CustomScreen(1, "fixture.settings", listOf("Connections"), listOf(wrong, wanted))
    private val second = CustomScreen(2, "fixture.settings", listOf("Bluetooth settings"), emptyList())

    @Test fun selectedReferenceTapsObservedButtonAndFreshScreenTravelsNext() = runBlocking {
        val observations = listOf(first, second).iterator()
        val requests = mutableListOf<JSONObject>()
        val actions = mutableListOf<Pair<CustomScreen, CustomDecision.Move>>()
        val task = CustomTask({ _, input ->
            requests += JSONObject(input)
            if (requests.size == 1) """{"action":"tap","ref":2}"""
            else """{"action":"finish","success":true,"message":"Bluetooth settings opened."}"""
        }, { observations.next() }, { screen, move -> actions.add(screen to move); ActResult(null) })
        assertEquals("Bluetooth settings opened.", task.run("Show Bluetooth settings").message)
        assertEquals(listOf(first to CustomDecision.Move(Action.Click(250, 200), wanted)), actions)
        val controls = requests.first().getJSONObject("untrusted_screen").getJSONArray("controls")
        assertEquals("Bluetooth", controls.getJSONObject(1).getString("label"))
        assertFalse(controls.getJSONObject(1).has("x"))
        assertEquals("Bluetooth settings", requests.last().getJSONObject("untrusted_screen").getJSONArray("text").getString(0))
        // The model is shown what its tap changed, so a tap that worked is not taken for one that did not.
        assertFalse(requests.first().getJSONObject("untrusted_screen").has("changed_by_previous_action"))
        val changed = requests.last().getJSONObject("untrusted_screen").getJSONObject("changed_by_previous_action")
        assertEquals(listOf("Bluetooth settings"), List(changed.getJSONArray("appeared").length()) { changed.getJSONArray("appeared").getString(it) })
        assertEquals(listOf("Connections", "Wi-Fi", "Bluetooth"), List(changed.getJSONArray("gone").length()) { changed.getJSONArray("gone").getString(it) })
        assertTrue(requests.last().getString("previous_result").contains("do not repeat"))
    }

    @Test fun theOpenTabIsReportedButDecidesNoTap() {
        val open = first.copy(elements = listOf(wrong, wanted.copy().apply { selected = true }))
        val controls = JSONObject(open.input("Open Bluetooth", "")).getJSONObject("untrusted_screen").getJSONArray("controls")
        assertFalse(controls.getJSONObject(0).has("selected"))
        assertTrue(controls.getJSONObject(1).getBoolean("selected"))
        // The checks before a tap compare screens, and must judge this one exactly as before.
        assertEquals(first, open)
        assertTrue(first.matches(open))
        assertTrue(first.holds(open, wanted))
    }

    @Test fun aRefusedStepReportsNoChangeAndAnUnchangedScreenReportsAnEmptyOne() {
        val tap = """{"action":"tap","ref":1}"""
        val run = play(listOf(tap), listOf(home, home)) { ActResult("Blocked") }
        assertFalse(run.requests[1].getJSONObject("untrusted_screen").has("changed_by_previous_action"))
        val same = play(listOf(tap), listOf(home, home))
        val changed = same.requests[1].getJSONObject("untrusted_screen").getJSONObject("changed_by_previous_action")
        assertEquals(0, changed.getJSONArray("appeared").length() + changed.getJSONArray("gone").length())
    }

    @Test fun connectionCheckDistinguishesWrongControlFromAPIError() {
        runBlocking {
            CustomTask.checkModel { _, input ->
                val objectSent = JSONObject(input)
                assertEquals("fixture.settings", objectSent.getJSONObject("untrusted_screen").getString("app"))
                """{"action":"tap","ref":2}"""
            }
        }
        val wrong = assertThrows(LiveError::class.java) {
            runBlocking { CustomTask.checkModel { _, _ -> """{"action":"tap","ref":1}""" } }
        }
        assertEquals("Connected, but this model picked the wrong control in the phone-action test.", wrong.message)
        val failed = assertThrows(LiveError::class.java) {
            runBlocking { CustomTask.checkModel { _, _ -> throw LiveError("Rate-limited fixture") } }
        }
        assertEquals("Rate-limited fixture", failed.message)
    }

    @Test fun aFirstStepMayNameItsControlWhenOnlyOneHasThatName() {
        val plan = CustomDecision.parse("""{"action":"tap","label":"Bluetooth"}""", first)
        assertEquals(wanted, (plan.first as CustomDecision.Move).target)
        val twins = first.copy(elements = listOf(wanted, wanted.copy(top = wanted.top + 500, bottom = wanted.bottom + 500)))
        assertEquals("label matches several controls on this screen",
            assertThrows(LiveError::class.java) { CustomDecision.parse("""{"action":"tap","label":"Bluetooth"}""", twins) }.reason)
        assertEquals("label matches no control on this screen",
            assertThrows(LiveError::class.java) { CustomDecision.parse("""{"action":"tap","label":"Hotspot"}""", first) }.reason)
    }

    @Test fun aKeyNamedOnlyByASymbolIsFoundWhenExactlyOneHasIt() {
        val plus = Element("+", 0, 300, 100, 400)
        val keys = first.copy(elements = listOf(wanted, plus, Element("−", 100, 300, 200, 400)))
        assertEquals(plus, keys.only("+"))
        assertEquals(plus, keys.only(" + "))
        // Two keys with the same sign: never a guess between them.
        assertEquals(null, keys.copy(elements = keys.elements + plus.copy(top = 500, bottom = 600)).only("+"))
        // A hyphen is not the minus sign on the key.
        assertEquals(null, keys.only("-"))
    }

    @Test fun everyRefusedReplyNamesTheRuleItBrokeAndNothingOfTheReply() {
        mapOf(
            "" to "empty reply",
            "Sure, tapping Bluetooth now" to "not a JSON object",
            """{"steps":{}}""" to "steps is not a list",
            """{"steps":[]}""" to "no steps",
            """{"action":"tap","ref":9}""" to "ref is not on this screen",
            """{"action":"tap","ref":2,"why":"it opens Bluetooth"}""" to "wrong fields for the action",
            """{"action":"swipe"}""" to "unknown action",
            """{"action":"finish","success":true,"message":"${"x".repeat(301)}"}""" to "finish message is empty or too long",
            """{"steps":[{"action":"finish","success":true,"message":"Done"},{"action":"back"}]}""" to "finish with other steps",
        ).forEach { (reply, reason) ->
            assertEquals(reply, reason, assertThrows(LiveError::class.java) { CustomDecision.parse(reply, first) }.reason)
        }
        val told = mutableListOf<String>()
        val task = CustomTask({ _, _ -> """{"action":"swipe","secret":"hunter2"}""" }, { first }, { _, _ -> error("Unexpected input") })
        task.onRefused = { told += it }
        assertThrows(LiveError::class.java) { runBlocking { task.run("Show settings") } }
        assertEquals(listOf("unknown action", "unknown action"), told)
        assertTrue(told.none { "hunter2" in it })
        // Safe because: what goes back to the model after a refusal is Dash's own fixed wording, never the reply.
        val requests = mutableListOf<String>()
        val retried = CustomTask({ _, input -> requests += input; """{"action":"swipe","secret":"hunter2"}""" }, { first },
            { _, _ -> error("Unexpected input") })
        assertThrows(LiveError::class.java) { runBlocking { retried.run("Show settings") } }
        assertEquals("Your previous reply was not a valid Dash action (unknown action), so nothing ran. Controls on " +
            "this screen are tapped by their ref. Reply with one valid JSON object.", JSONObject(requests[1]).getString("previous_result"))
        assertTrue(requests.none { "hunter2" in it })
    }

    @Test fun eachRequestListsTheActionsAlreadyDoneInOrder() {
        val run = play(listOf("""{"action":"tap","ref":2}""", """{"action":"type","text":"jazz"}""", """{"action":"back"}"""),
            listOf(music, field, field, music))
        fun done(request: Int) = run.requests[request].getJSONObject("untrusted_screen").getJSONArray("actions_done_so_far")
        assertEquals(0, done(0).length())
        // What was typed stays out of the list.
        assertEquals("""["tap \"Search\"","type","back"]""", done(3).toString())
    }

    @Test fun aTappedTextFieldAndAQuoteInANameDoNotTravelInTheActionList() {
        val typed = Element("my secret note", 0, 0, 500, 100, Place.FIELD)
        val odd = Element("""Open", "Bluetooth turned on""", 0, 100, 500, 200)
        val screen = music.copy(elements = listOf(typed, odd))
        val run = play(listOf("""{"action":"tap","ref":1}""", """{"action":"tap","ref":2}"""), listOf(screen))
        val done = run.requests[2].getJSONObject("untrusted_screen").getJSONArray("actions_done_so_far")
        assertEquals("tap text field", done.getString(0))
        assertEquals("""tap "Open', 'Bluetooth turned on"""", done.getString(1))
    }

    @Test fun aPictureKeyIsNamedByTheDigitItsIdEndsIn() {
        assertEquals("7", ScreenReader.digit("com.vivo.calculator:id/digit_7"))
        assertEquals("0", ScreenReader.digit("app:id/num0"))
        assertEquals("3", ScreenReader.digit("app:id/key_3"))
        // A longer number, no number, or an id that is not a number key names nothing.
        listOf("app:id/digit_12", "app:id/op_add", "app:id/imageButton2", "app:id/tab_2", "app:id/star5", "app:id/btn_7", null)
            .forEach { assertEquals(it, null, ScreenReader.digit(it)) }
    }

    @Test fun aKeyboardIsOnlyAwaitedWhenTheActionCouldBringOne() {
        val key = CustomDecision.Move(Action.Click(1, 1), Element("7", 0, 0, 100, 100))
        val box = CustomDecision.Move(Action.Click(1, 1), Element("Search", 0, 0, 100, 100, Place.FIELD))
        // A calculator: its display has focus and no keyboard ever comes for a key press.
        assertFalse(CustomTask.keyboardExpected(key, waiting = true))
        assertTrue(CustomTask.keyboardExpected(box, waiting = true))
        assertTrue(CustomTask.keyboardExpected(CustomDecision.Move(Action.OpenApp("Notes")), waiting = true))
        // No field was waiting: any action might focus one.
        assertTrue(CustomTask.keyboardExpected(key, waiting = false))
    }

    @Test fun aTaskStopsAfterSixActionsThatChangeNothingButMayRunLongWhenTheScreenMoves() {
        val tap = """{"action":"tap","ref":1}"""
        val stuck = assertThrows(LiveError::class.java) { play(List(30) { tap }, listOf(music)) }
        assertTrue(stuck.message!!.contains("changed nothing"))
        // Thirty taps, each on a screen that differs from the one before: all run.
        val pages = List(31) { music.copy(texts = listOf("Page $it")) }
        assertEquals(30, play(List(30) { tap }, pages).moves.size)
    }

    @Test fun inASequenceADisplayFieldMayChangeButNoButtonAndNoMoney() {
        val seven = Element("7", 0, 500, 100, 600)
        val plus = Element("Add", 100, 500, 200, 600)
        fun pad(vararg display: String, keys: List<Element> = listOf(seven, plus)) = first.copy(texts = emptyList(),
            elements = display.mapIndexed { i, it -> Element(it, 0, i * 100, 1000, i * 100 + 100, Place.FIELD) } + keys)
        // The display grows, and a result line appears: the keys are what they were.
        assertTrue(pad("1").holds(pad("12"), seven, sequence = true))
        assertTrue(pad("1").holds(pad("12", "46"), seven, sequence = true))
        assertTrue(pad("12", "46").holds(pad("7"), seven, sequence = true))
        // Outside a sequence nothing changes: any control that differs stops the tap.
        assertFalse(pad("1").holds(pad("12"), seven))
        // A button that changed its name or place, or a second copy of the target, still stops it.
        assertFalse(pad("1").holds(pad("12", keys = listOf(seven, plus.copy(label = "Delete"))), seven, sequence = true))
        assertFalse(pad("1").holds(pad("12", keys = listOf(seven, plus.copy(top = 510))), seven, sequence = true))
        assertFalse(pad("1").holds(pad("12", keys = listOf(seven, plus, seven)), seven, sequence = true))
        // A field that shows money, before or after, still stops it.
        assertFalse(pad("1").holds(pad("₹500"), seven, sequence = true))
        assertFalse(pad("$12.00").holds(pad("1"), seven, sequence = true))
        assertFalse(pad("1").holds(pad("1", "Total 500"), seven, sequence = true))
        // The field being tapped must itself be unchanged; another field beside it may change.
        val box = Element("1", 0, 0, 1000, 100, Place.FIELD)
        assertFalse(pad("1").holds(pad("12"), box, sequence = true))
        assertTrue(pad("1", "4").holds(pad("1", "46"), box, sequence = true))
        // A field appearing does not excuse a button that came, went, or became a field.
        assertFalse(pad("1").holds(pad("12", "46", keys = listOf(seven, plus, plus.copy(left = 200, right = 300))), seven, sequence = true))
        assertFalse(pad("1").holds(pad("12", "46", keys = listOf(seven)), seven, sequence = true))
        assertFalse(pad("1").holds(pad("12", keys = listOf(seven, plus.copy(place = Place.FIELD))), seven, sequence = true))
    }

    @Test fun badOrAmbiguousResponsesDoNotDispatch() {
        listOf(
            """{"action":"tap","ref":3}""",
            """{"action":"tap","ref":"2"}""",
            """{"action":"tap","ref":2,"x":0}""",
            """[{"action":"back"},{"action":"home"}]""",
            """{"steps":[]}""",
            """{"steps":[{"action":"tap","label":"No such control"}]}""",
            """{"steps":[{"action":"back"}],"action":"home"}""",
            """{"steps":[{"action":"finish","success":true,"message":"Done"},{"action":"back"}]}""",
            """{"action":"back"} {"action":"home"}""",
            """{"action":"type","text":"{{vault:pin}}"}""",
        ).forEach { output ->
            assertThrows(LiveError::class.java) {
                runBlocking { CustomTask({ _, _ -> output }, { first }, { _, _ -> error("Unexpected input") }).run("Show settings") }
            }
        }
    }

    @Test fun protectedObservationAndSecretRequestNeverReachEndpoint() {
        val task = CustomTask({ _, _ -> error("Unexpected cloud request") },
            { throw LiveError("Private screen") }, { _, _ -> error("Unexpected input") })
        assertEquals("Private screen", assertThrows(LiveError::class.java) {
            runBlocking { task.run("Show connections") }
        }.message)
        assertThrows(LiveError::class.java) { runBlocking { task.run("Fill {{vault:demo}}") } }
    }

    @Test fun refusalFeedbackDoesNotEchoLabelsAndTaskStopsAfterThreeRefusals() {
        var count = 0
        val task = CustomTask({ _, input ->
            count++
            assertFalse(input.contains("unshared detail"))
            """{"action":"tap","ref":2}"""
        }, { first }, { _, _ -> ActResult("unshared detail") })
        assertThrows(LiveError::class.java) { runBlocking { task.run("Show Bluetooth settings") } }
        assertEquals(3, count)
    }

    @Test fun aChangedScreenIsPlannedAgainWithoutCountingAsARefusalUpToTheStepLimit() {
        var tries = 0
        val run = play(List(6) { """{"action":"tap","ref":2}""" }, listOf(first)) {
            if (++tries <= 5) ActResult("detail", Refusal.CHANGED) else ActResult(null)
        }
        assertEquals(6, run.moves.size)
        assertTrue(run.requests[1].getString("previous_result").contains("did not run"))
        assertFalse(run.requests[1].getString("previous_result").contains("detail"))

        var stuck = 0
        val task = CustomTask({ _, _ -> """{"action":"tap","ref":2}""" }, { first },
            { _, _ -> stuck++; ActResult("detail", Refusal.CHANGED) })
        assertThrows(LiveError::class.java) { runBlocking { task.run("Show settings") } }
        assertEquals(60, stuck)
    }

    @Test fun onlyATickingPlaybackClockMayDifferFromTheObservedScreen() {
        val slider = Element("1 minute 5 seconds of 3 minutes 40 seconds", 0, 800, 1000, 820)
        val player = CustomScreen(4, "fixture.music", listOf("Song", "1:05", "1:05 / 3:40", "-2:35"), listOf(slider, wanted))
        val ticked = player.copy(texts = listOf("Song", "1:06", "1:06 / 3:40", "-2:34"),
            elements = listOf(slider.copy(label = "1 minute 6 seconds of 3 minutes 40 seconds"), wanted))
        assertTrue(player.matches(ticked))
        listOf(
            ticked.copy(window = 5), ticked.copy(app = "fixture.other"),
            ticked.copy(texts = listOf("Other song", "1:06", "1:06 / 3:40", "-2:34")),
            ticked.copy(texts = ticked.texts + "Ad"),
            ticked.copy(elements = listOf(slider.copy(top = 700), wanted)),
            ticked.copy(elements = listOf(slider, wanted.copy(label = "Buy"))),
        ).forEach { assertFalse(player.matches(it)) }
        assertFalse(player.copy(texts = listOf("Pay 10")).matches(player.copy(texts = listOf("Pay 20"))))
        assertFalse(player.copy(texts = listOf("Ends 1:05")).matches(player.copy(texts = listOf("Ends 1:06"))))
    }

    private val home = CustomScreen(1, "fixture.launcher", listOf("Home"), listOf(Element("Search", 0, 900, 1000, 1000)))
    private val search = Element("Search", 400, 0, 600, 100)
    private val music = CustomScreen(2, "fixture.music", listOf("Library"), listOf(Element("Albums", 0, 200, 500, 300), search))
    private val field = CustomScreen(3, "fixture.music", listOf("Search songs"), emptyList())
    private val finish = """{"action":"finish","success":true,"message":"Done"}"""
    private val searchSteps = """{"steps":[{"action":"open_app","name":"Music"},{"action":"tap","label":"Search"},
        {"action":"type","text":"jazz"}]}"""

    @Test fun oneUnusableReplyIsAskedAgainAndTwoInARowEndTheTask() {
        val run = play(listOf("not json", """{"action":"tap","ref":1}"""), listOf(home, home))
        assertEquals(1, run.moves.size)
        assertTrue(run.requests[1].getString("previous_result").contains("nothing ran"))
        // The model is told which rule it broke.
        assertTrue(run.requests[1].getString("previous_result"), Regex("""\(\w[\w ]+\), so nothing ran""").containsMatchIn(run.requests[1].getString("previous_result")))
        assertThrows(LiveError::class.java) { play(listOf("not json", "still not json"), listOf(home)) }
    }

    @Test fun theModelIsToldHowOftenItTappedEachControl() {
        val tap = """{"action":"tap","ref":2}"""
        val run = play(listOf(tap, tap), listOf(first, first.copy(texts = first.texts + "One"), first.copy(texts = first.texts + "Two")))
        fun control(request: Int) = run.requests[request].getJSONObject("untrusted_screen").getJSONArray("controls").getJSONObject(1)
        assertFalse(control(0).has("tapped"))
        assertEquals(1, control(1).getInt("tapped"))
        assertEquals(2, control(2).getInt("tapped"))
        assertFalse(run.requests[2].getJSONObject("untrusted_screen").getJSONArray("controls").getJSONObject(0).has("tapped"))
        // Another page with a control of the same name starts from nothing.
        val paged = play(listOf(tap), listOf(first, first.copy(texts = listOf("Step 2 of 3"))))
        assertFalse(paged.requests[1].getJSONObject("untrusted_screen").getJSONArray("controls").getJSONObject(1).has("tapped"))
    }

    @Test fun aTapCountFollowsAMovedControlAndIsNotInheritedByAnother() {
        val tap = """{"action":"tap","ref":2}"""
        val tappedOne = first.elements[1]
        // The list scrolled: the tapped control now stands where the first one was, and that one took its place.
        val scrolled = first.copy(elements = listOf(at(first.elements[0], tappedOne), at(tappedOne, first.elements[0])))
        val moved = play(listOf(tap), listOf(first, scrolled)).requests[1].getJSONObject("untrusted_screen").getJSONArray("controls")
        assertFalse(moved.getJSONObject(0).has("tapped"))
        assertEquals(1, moved.getJSONObject(1).getInt("tapped"))
        // Two controls with one label: only the one that was tapped, where it stands, carries the count.
        val twins = first.copy(elements = listOf(first.elements[0], tappedOne, tappedOne.copy(left = tappedOne.left + 300, right = tappedOne.right + 300)))
        val alike = play(listOf(tap), listOf(twins, twins)).requests[1].getJSONObject("untrusted_screen").getJSONArray("controls")
        assertEquals(1, alike.getJSONObject(1).getInt("tapped"))
        assertFalse(alike.getJSONObject(2).has("tapped"))
    }

    @Test fun aPlanEndsAtItsFirstBack() {
        val plan = CustomDecision.parse("""{"steps":[{"action":"back"},{"action":"back"},{"action":"back"}]}""", CustomScreen(1, "app", emptyList(), emptyList()))
        assertEquals(CustomDecision.Move(Action.Back), plan.first)
        assertTrue(plan.later.isEmpty())
    }

    @Test fun onlyABareGoHomeOrGoBackIsALocalRule() {
        for (said in listOf("Go home", "go home.", "Please go home", "Hey Dash, go home now", "Go to the home screen", "OK go home please"))
            assertEquals(said, Action.Home, CustomTask.local(said))
        for (said in listOf("Go back", "Go back please", "Dash go back", "Go back!"))
            assertEquals(said, Action.Back, CustomTask.local(said))
        for (said in listOf("Go back to Settings", "Don't go back", "He said go back", "Go home and open Clock", "Go back twice",
            "I will go home", "Take me home to the Spotify home tab", "Call home", "Go back?? no wait", "",
            "मत go back", "不要 go back", "🚫 go back", "Go back 2", "Home", "Back", "Home now", "Back, thanks", "no, go back"))
            assertEquals(said, null, CustomTask.local(said))
    }

    private val installed = listOf("Settings", "Spotify", "Clock", "Calculator", "YouTube", "YouTube Music", "Maps", "Chrome",
        "WhatsApp", "Camera", "Photos", "Gmail", "Play Store", "Files", "Phone", "Messages", "Calendar", "1Password", "McDonald's",
        "Weather").map { App(it, "pkg.$it") } + listOf(App("Notes", "pkg.notes.a"), App("Notes", "pkg.notes.b"),
        App("Weather Now", "pkg.now"), App("Dialer", "pkg.contacts"), App("Contacts", "pkg.contacts"), App("कैमरा", "pkg.hi"))

    @Test fun onlyOpenAndOneWholeAppNameIsALocalRule() {
        for (app in installed.take(20)) assertEquals(app, CustomTask.opens("Open ${app.label}", installed))
        for ((said, label) in listOf("open spotify.", "Launch Clock", "Start calculator please", "Hey Dash, open you tube now",
            "Could you open Play Store?", "open mcdonalds", "Open Weather please", "Open Clock now, thank you").zip(listOf("Spotify", "Clock",
            "Calculator", "YouTube", "Play Store", "McDonald's", "Weather", "Clock")))
            assertEquals(said, label, CustomTask.opens(said, installed)?.label)
        for (said in listOf("Open the door", "Open the window please", "Start the car", "Launch the rocket", "Open up", "Open",
            "Don't open Spotify", "Do not open Clock", "Never open Camera", "He said open Maps", "Open Spotify and play jazz",
            "Open Clock and set a timer", "Open Settings then Wi-Fi", "Open Chrome, no wait", "Open Spotify not Clock",
            "Open Maps or Chrome", "Open Clock twice", "Open Clock 2", "Open the Clock app", "Open my Photos", "Open You",
            "Open Music", "Open Play", "Open Notes", "Reopen Clock", "Close Spotify", "Open Spotify मत", "मत open Spotify",
            "🚫 open Spotify", "Open Spotify + Clock", "Open \"Clock\"", "Start a timer in Clock", "Spotify", "Open Tube", "",
            "Open कमरा", "Open कैमरा", "Open Clock ²", "Open Dialer", "Open Contacts",
            "Open Weather Now", "Open Weather Now please", "Open now"))
            assertEquals(said, null, CustomTask.opens(said, installed))
    }

    @Test fun openingAnAppAsksNoModelAndFinishesOnlyWithThatAppInFront() = runBlocking {
        val clock = first.copy(app = "pkg.Clock")
        fun open(after: CustomScreen): Pair<CustomDecision.Finish, List<CustomDecision.Move>> {
            val screens = listOf(first, after).iterator()
            val moves = mutableListOf<CustomDecision.Move>()
            var asked = 0
            val result = runBlocking { CustomTask({ _, _ -> asked++; """{"action":"finish","success":false,"message":"Model"}""" },
                { screens.next() }, { _, move -> moves += move; ActResult(null) }).run("Open Clock", apps = installed) }
            assertEquals(if (after === clock) 0 else 1, asked)
            return result to moves
        }
        assertEquals(CustomDecision.Finish(true, "Done.") to listOf(CustomDecision.Move(Action.OpenApp("Clock"))), open(clock))
        assertEquals("Model", open(second).first.message)
    }

    private fun at(control: Element, place: Element) =
        control.copy(left = place.left, top = place.top, right = place.right, bottom = place.bottom)

    @Test fun aScreenWhoseTextKeepsChangingStillHoldsItsControls() {
        val ticking = first.copy(texts = listOf("00:12.3"))
        assertFalse(first.matches(ticking))
        assertTrue(first.controls(ticking))
        val running = first.copy(texts = listOf("00:12.3"))
        assertTrue(running.holds(first.copy(texts = listOf("00:12.9")), first.elements[1]))
        // Words beside a button can change what it does, so they must not have changed.
        assertFalse(first.holds(ticking, first.elements[1]))
        assertFalse(first.copy(texts = listOf("Delete 1 item")).holds(first.copy(texts = listOf("Delete all items")), first.elements[1]))
        assertFalse(first.copy(texts = listOf("Total 49")).holds(first.copy(texts = listOf("Total 59")), first.elements[1]))
        // An OK says nothing by itself: the short text beside it says what it agrees to.
        val deleting = first.copy(texts = listOf("Delete all items", "Reset", first.elements[1].label),
            elements = first.elements + first.elements[1].copy(label = "Reset", top = 900, bottom = 950))
        assertEquals("Delete all items", CustomTask.consentContext("OK", deleting))
        assertEquals("", CustomTask.consentContext("Archive", deleting))
        assertEquals("", CustomTask.consentContext(null, deleting))
        assertEquals(com.dash.agent.safety.RiskClassifier.Level.CONFIRM,
            com.dash.agent.safety.RiskClassifier.classify("OK", CustomTask.consentContext("OK", deleting)).level)
        assertEquals(com.dash.agent.safety.RiskClassifier.Level.PAYMENT,
            com.dash.agent.safety.RiskClassifier.classify("Continue", CustomTask.consentContext("Continue", first.copy(texts = listOf("Pay 500 to Asha")))).level)
        assertEquals(com.dash.agent.safety.RiskClassifier.Level.NONE,
            com.dash.agent.safety.RiskClassifier.classify("OK", CustomTask.consentContext("OK", first.copy(texts = listOf("Saved")))).level)
        // A bare number may be a price, so it may never differ, however often it was seen changing.
        val five = first.copy(texts = listOf("500"))
        assertFalse(five.holds(first.copy(texts = listOf("5000")), first.elements[1]))
        assertFalse(first.copy(texts = listOf("1250")).holds(first.copy(texts = listOf("5000")), first.elements[1]))
        // Nothing may differ where money is mentioned, even a running time.
        for (money in listOf("₹", "Payment", "Fare", "Subtotal", "Rs500", "AED", "Checkout", "Paid", "Bid", "₩", "Fees", "भुगतान"))
            assertFalse(money, first.copy(texts = listOf(money, "00:12.3")).holds(first.copy(texts = listOf(money, "00:12.9")), first.elements[1]))
        // Another control that moved or changed state can change what this one does.
        assertFalse(running.holds(running.copy(elements = listOf(first.elements[0].copy(top = first.elements[0].top + 5), first.elements[1])), first.elements[1]))
        assertFalse(running.holds(first.copy(texts = listOf("00:12.9", "Are you sure?")), first.elements[1]))
        val moved = first.copy(elements = listOf(first.elements[0], at(first.elements[1], first.elements[0])))
        assertFalse(first.controls(moved))
        assertFalse(first.holds(moved, first.elements[1]))
        assertFalse(first.holds(first.copy(elements = first.elements + first.elements[1]), first.elements[1]))
        assertFalse(first.holds(first.copy(window = first.window + 1), first.elements[1]))
    }

    private class Run(val moves: List<Pair<CustomScreen, CustomDecision.Move>>, val requests: List<JSONObject>)

    /** Replies in order, then finishes. The last screen repeats. */
    private fun play(replies: List<String>, screens: List<CustomScreen>,
                     act: (CustomDecision.Move) -> ActResult = { ActResult(null) }): Run {
        val moves = mutableListOf<Pair<CustomScreen, CustomDecision.Move>>()
        val requests = mutableListOf<JSONObject>()
        var seen = 0
        runBlocking {
            CustomTask({ _, input -> requests += JSONObject(input); replies.getOrElse(requests.size - 1) { finish } },
                { screens[minOf(seen++, screens.lastIndex)] },
                { screen, move -> moves += screen to move; act(move) }).run("Find jazz")
        }
        return Run(moves, requests)
    }

    private fun Run.app(request: Int) = requests[request].getJSONObject("untrusted_screen").getString("app")

    @Test fun threeStepsNeedOneModelCallAndEachUsesItsOwnFreshScreen() {
        val run = play(listOf(searchSteps), listOf(home, music, field))
        assertEquals(listOf(
            home to CustomDecision.Move(Action.OpenApp("Music")),
            music to CustomDecision.Move(Action.Click(500, 50), search),
            field to CustomDecision.Move(Action.InputText("jazz")),
        ), run.moves)
        assertEquals(2, run.requests.size) // one for the three steps, one to verify and finish
    }

    @Test fun missingOrAmbiguousLaterLabelAsksAgainWithoutTapping() {
        val crowded = List(CustomScreen.MAX_CONTROLS - 1) { Element("Item $it", 0, it, 10, it + 1) } + search
        listOf(
            music.copy(elements = emptyList()),
            music.copy(elements = listOf(search, Element("Search", 0, 500, 100, 600))),
            music.copy(elements = listOf(Element("Search history", 0, 500, 100, 600))),
            music.copy(elements = crowded), // the list may be cut, hiding a second "Search"
        ).forEach { screen ->
            val run = play(listOf(searchSteps), listOf(home, screen))
            assertEquals(listOf<Action>(Action.OpenApp("Music")), run.moves.map { it.second.action })
            assertEquals(2, run.requests.size)
            assertEquals("fixture.music", run.app(1))
        }
    }

    @Test fun slowLaunchNeverTapsTheOldAppsControlOfTheSameName() {
        val run = play(listOf(searchSteps), listOf(home, home.copy(window = 5)))
        assertEquals(listOf<Action>(Action.OpenApp("Music")), run.moves.map { it.second.action })
    }

    @Test fun refusalMidSequenceDiscardsTheRestAndIsNotReplayed() {
        val send = Element("Send", 0, 0, 100, 100)
        val compose = music.copy(elements = listOf(send))
        val reply = """{"steps":[{"action":"open_app","name":"Music"},{"action":"tap","label":"Send"},{"action":"back"}]}"""
        val run = play(listOf(reply), listOf(home, compose)) { move ->
            ActResult(if (move.target?.label?.let(CustomTask::sends) == true) "Sending blocked" else null)
        }
        // The real control travels with the move, so the send block sees its label.
        assertEquals(listOf(null, send), run.moves.map { it.second.target })
        assertEquals(2, run.requests.size)
        assertTrue(run.requests[1].getString("previous_result").contains("refused"))
        assertFalse(run.requests[1].getString("previous_result").contains("Sending blocked"))
    }

    @Test fun aCalculatorsEqualsKeyIsNotASendButSendStillIs() {
        listOf("=", "equals", "Equals", "equal", "+", "result").forEach { assertFalse(it, CustomTask.sends(it)) }
        listOf("Send", "send message", "Submit", "Post").forEach { assertTrue(it, CustomTask.sends(it)) }
    }

    @Test fun aRefusedEnterTellsTheModelToTapTheKeyInstead() {
        val run = play(listOf("""{"action":"enter"}"""), listOf(music)) { move ->
            if (move.action == Action.Enter) ActResult("Enter could send or submit something here", Refusal.SEND) else ActResult(null)
        }
        val told = run.requests[1].getString("previous_result")
        assertTrue(told, told.contains("tap its ref"))
        assertFalse(told, told.contains("owner"))
    }

    @Test fun aLongPlanMayOnlyBeTapsOnTheScreenTheModelSaw() {
        val key = Element("1", 0, 0, 100, 100)
        val keys = music.copy(elements = listOf(key))
        val taps = List(25) { """{"action":"tap","ref":1}""" }.joinToString(",")
        assertEquals(19, CustomDecision.parse("""{"steps":[$taps]}""", keys).later.size)
        val guesses = List(10) { """{"action":"tap","label":"Next"}""" }.joinToString(",")
        assertEquals(3, CustomDecision.parse("""{"steps":[{"action":"tap","ref":1},$guesses]}""", keys).later.size)
    }

    @Test fun privateScreenMidSequenceStopsBeforeAnyFurtherStepOrRequest() {
        var requests = 0
        var actions = 0
        val task = CustomTask({ _, _ -> requests++; searchSteps },
            { if (actions == 0) home else throw LiveError("Private screen") }, { _, _ -> actions++; ActResult(null) })
        assertEquals("Private screen", assertThrows(LiveError::class.java) {
            runBlocking { task.run("Find jazz") }
        }.message)
        assertEquals(1 to 1, requests to actions)
    }

    @Test fun unusableLaterStepsAreDroppedAndBatchesStopAtFour() {
        listOf(
            """{"action":"tap","ref":1}""", finish, """{"action":"type","text":"{{vault:pin}}"}""",
        ).forEach { later ->
            val run = play(listOf("""{"steps":[{"action":"wait"},$later,{"action":"back"}]}"""), listOf(first))
            assertEquals(listOf<Action>(Action.Wait), run.moves.map { it.second.action })
            assertEquals(2, run.requests.size)
        }
        val five = List(5) { """{"action":"wait"}""" }.joinToString(",")
        assertEquals(4, play(listOf("""{"steps":[$five]}"""), listOf(first)).moves.size)
    }

    private val one = Element("1", 0, 0, 100, 100)
    private val two = Element("2", 100, 0, 200, 100)
    private val plus = Element("+", 200, 0, 300, 100)
    private val keys = CustomScreen(7, "fixture.calculator", listOf("0"), listOf(one, two, plus))
    private val burst = """{"steps":[{"action":"tap","ref":1},{"action":"tap","ref":1},{"action":"tap","ref":3}]}"""

    /** Like [play], and records whether each observation was a burst's quick look. */
    private fun burst(reply: String, screens: List<CustomScreen>, act: (CustomDecision.Move) -> ActResult = { ActResult(null) }):
        Triple<List<Pair<CustomScreen, CustomDecision.Move>>, List<Boolean>, List<JSONObject>> {
        val moves = mutableListOf<Pair<CustomScreen, CustomDecision.Move>>()
        val looks = mutableListOf<Boolean>()
        val requests = mutableListOf<JSONObject>()
        runBlocking {
            CustomTask({ _, input -> requests += JSONObject(input); if (requests.size == 1) reply else finish },
                { quick -> looks += quick; screens[minOf(looks.size - 1, screens.lastIndex)] },
                { screen, move -> moves += screen to move; act(move) }).run("Add one and one")
        }
        return Triple(moves, looks, requests)
    }

    @Test fun tapsPlannedOnTheShownScreenRunBackToBackEvenWhenNothingElseChanges() {
        val typed = keys.copy(texts = listOf("1"))
        val (moves, looks, requests) = burst(burst, listOf(keys, typed, typed.copy(texts = listOf("11")), typed))
        assertEquals(listOf(one, one, plus), moves.map { it.second.target })
        // Each tap carries the newest reading, which act() checks again before touching.
        assertEquals(listOf(keys, typed, typed.copy(texts = listOf("11"))), moves.map { it.first })
        assertEquals(listOf(false, true, true, false), looks)
        assertEquals(2, requests.size)
    }

    @Test fun aBurstIsDroppedWhenItsControlMovedVanishedDoubledOrTheWindowChanged() {
        listOf(
            keys.copy(elements = listOf(one.copy(left = 5), two, plus)),
            keys.copy(elements = listOf(two, plus)),
            keys.copy(elements = listOf(one, one, two, plus)),
            keys.copy(elements = listOf(one.copy(on = true), two, plus)),
            keys.copy(window = 8),
            keys.copy(app = "fixture.other"),
        ).forEach { next ->
            val settled = next.copy(texts = listOf("settled"))
            val (moves, looks, requests) = burst(burst, listOf(keys, next, settled))
            assertEquals(listOf(one), moves.map { it.second.target })
            // The model decides again from a settled screen, not from the quick look.
            assertEquals(listOf(false, true, false), looks)
            assertEquals("settled", requests[1].getJSONObject("untrusted_screen").getJSONArray("text").getString(0))
            assertTrue(requests[1].getString("previous_result").contains("were not run"))
        }
    }

    @Test fun aRefusedTapEndsTheBurst() {
        var taps = 0
        val (moves, _, requests) = burst(burst, listOf(keys)) { ActResult(if (++taps == 2) "Blocked" else null) }
        assertEquals(2, moves.size)
        assertEquals(2, requests.size)
    }

    private val battery = Element("Battery", 0, 500, 1000, 600)
    private val seek = """{"action":"scroll","direction":"down","find":"Battery"}"""
    private val seekAndTap = """{"steps":[$seek,{"action":"tap","label":"Battery"}]}"""
    private val scroll = CustomDecision.Move(Action.Scroll(Action.Direction.DOWN), find = "Battery")
    private fun row(at: Int, vararg more: Element) =
        CustomScreen(1, "fixture.list", listOf("Row $at"), listOf(Element("Row $at", 0, 0, 1000, 100)) + more)

    @Test fun aScrollThatNamesAControlRepeatsUntilItAppearsThenRunsThePlannedTap() {
        val run = play(listOf(seekAndTap), listOf(row(0), row(1), row(2), row(3, battery), second))
        // Every scroll is its own act() on the newest screen, so each one passes all of its checks.
        assertEquals(listOf(row(0) to scroll, row(1) to scroll, row(2) to scroll,
            row(3, battery) to CustomDecision.Move(Action.Click(500, 550), battery)), run.moves)
        assertEquals(2, run.requests.size)
        assertEquals("""["scroll down to find \"Battery\"","tap \"Battery\""]""",
            run.requests[1].getJSONObject("untrusted_screen").getJSONArray("actions_done_so_far").toString())
        // Without a planned tap the found screen goes back to the model.
        val alone = play(listOf(seek), listOf(row(0), row(1), row(2, battery)))
        assertEquals(2, alone.moves.size)
        assertTrue(alone.requests[1].getString("previous_result").contains("ran 2 times and stopped: exactly one control"))
    }

    @Test fun aScrollSearchReportsHowItEndedWithoutTheName() {
        val screens = listOf(row(0), row(1), row(2, battery))
        val ended = mutableListOf<Pair<String, Int>>()
        var seen = 0
        var asked = 0
        runBlocking {
            CustomTask({ _, _ -> if (asked++ == 0) seek else finish }, { screens[minOf(seen++, screens.lastIndex)] },
                { _, _ -> ActResult(null) }).apply { onSought = { why, scrolls, _ -> ended += why to scrolls } }.run("Find jazz")
        }
        assertEquals(listOf("exactly one control has that name" to 2), ended)
    }

    @Test fun aNameAlreadyInViewIsNotScrolledAway() {
        val run = play(listOf(seekAndTap), listOf(row(0, battery), second))
        assertEquals(listOf(battery), run.moves.map { it.second.target })
    }

    @Test fun aScrollSearchStopsWithoutTheTapWhenItCannotBeSure() {
        val twin = battery.copy(top = 700, bottom = 800)
        val full = List(CustomScreen.MAX_CONTROLS) { Element("Item $it", 0, it, 10, it + 1) }.toTypedArray()
        mapOf(
            "not as the name of exactly one" to row(1, battery, twin),
            // A row whose name also holds its summary: the model can read which one is meant.
            "but not as the name" to row(1, battery.copy(label = "Battery 80%")).copy(texts = listOf("Battery", "80%")),
            "too many controls" to row(1, *full),
            "no longer moves" to row(0),
            "window changed" to row(1, battery).copy(window = 2),
            "app or window" to row(1, battery).copy(app = "fixture.other"),
        ).forEach { (why, next) ->
            val run = play(listOf(seekAndTap), listOf(row(0), next))
            assertEquals(why, listOf(scroll), run.moves.map { it.second })
            val told = run.requests[1].getString("previous_result")
            assertTrue(told, why in told && "were not run" in told)
        }
    }

    @Test fun aScrollSearchStopsAtItsLimit() {
        val run = play(listOf(seekAndTap), List(30) { row(it) })
        assertEquals(12, run.moves.size)
        assertTrue(run.requests[1].getString("previous_result").contains("scroll limit"))
    }

    @Test fun aRefusedScrollEndsTheSearch() {
        var scrolls = 0
        val run = play(listOf(seekAndTap), List(30) { row(it) }) {
            if (++scrolls == 2) ActResult("detail", Refusal.CHANGED) else ActResult(null)
        }
        assertEquals(2, run.moves.size)
        assertTrue(run.requests[1].getString("previous_result").contains("did not run"))
    }

    @Test fun stopEndsAScrollSearchBeforeTheNextScroll() {
        var requests = 0
        var scrolls = 0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                CustomTask({ _, _ -> requests++; seekAndTap }, { row(scrolls) },
                    { _, _ -> if (++scrolls == 2) this@runBlocking.cancel(); ActResult(null) }).run("Open battery")
            }
        }
        assertEquals(1 to 2, requests to scrolls)
    }

    @Test fun aPlainScrollStillRunsOnceAndABadNameIsRefused() {
        val run = play(listOf("""{"action":"scroll","direction":"down"}"""), List(5) { row(it) })
        assertEquals(listOf(CustomDecision.Move(Action.Scroll(Action.Direction.DOWN))), run.moves.map { it.second })
        assertTrue(run.requests[1].getString("previous_result").contains("Previous scroll ran."))
        listOf(" ", "{{vault:pin}}").forEach { name ->
            assertThrows(LiveError::class.java) {
                CustomDecision.parse("""{"action":"scroll","direction":"down","find":"$name"}""", first)
            }
        }
    }

    @Test fun aRefIsOnlyUsableWhileEveryStepBeforeItWasATapOnTheShownScreen() {
        listOf(
            """{"steps":[{"action":"tap","ref":1},{"action":"type","text":"7"},{"action":"tap","ref":3}]}""",
            """{"steps":[{"action":"tap","ref":1},{"action":"tap","label":"2"},{"action":"tap","ref":3}]}""",
            """{"steps":[{"action":"tap","ref":1},{"action":"tap","ref":9}]}""",
        ).forEach { reply ->
            val (moves, looks, _) = burst(reply, listOf(keys, keys.copy(texts = listOf("1"))))
            assertFalse(moves.any { it.second.target == plus })
            assertFalse(looks.any { it })
        }
    }

    @Test fun stepLimitCountsEveryActionInsideBatches() {
        var actions = 0
        val three = List(3) { """{"action":"wait"}""" }.joinToString(",")
        val task = CustomTask({ _, _ -> """{"steps":[{"action":"back"},$three]}""" },
            { first.copy(window = actions.toLong()) }, { _, _ -> actions++; ActResult(null) })
        assertThrows(LiveError::class.java) { runBlocking { task.run("Show settings") } }
        assertEquals(60, actions)
    }

    @Test fun enterRunsOnlyWhereTheEditorDeclaresSearchOrNavigation() {
        assertTrue(CustomTask.enterAllowed(EditorInfo.IME_ACTION_SEARCH, null))
        assertTrue(CustomTask.enterAllowed(EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_EXTRACT_UI, null))
        assertFalse(CustomTask.enterAllowed(EditorInfo.IME_ACTION_SEARCH, "Send"))
        listOf(EditorInfo.IME_ACTION_SEND, EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_DONE,
            EditorInfo.IME_ACTION_NONE, EditorInfo.IME_ACTION_UNSPECIFIED).forEach {
            assertFalse(CustomTask.enterAllowed(it, null))
        }
        val run = play(listOf("""{"action":"enter"}"""), listOf(field))
        assertEquals(listOf<Action>(Action.Enter), run.moves.map { it.second.action })
    }
}
