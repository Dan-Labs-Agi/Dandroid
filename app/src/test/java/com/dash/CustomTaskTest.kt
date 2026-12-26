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
import com.dash.control.TaskRecord
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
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

    @Test fun aCorrectionChangesTheRunningTaskWithoutWaitingForTheReplyToTheOldOne() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        val moves = mutableListOf<CustomDecision.Move>()
        lateinit var task: CustomTask
        task = CustomTask({ _, input ->
            requests += JSONObject(input)
            when (requests.size) {
                1 -> """{"action":"tap","ref":2}"""
                // The owner speaks while the model is thinking about the old task.
                2 -> { launch { task.steer("Show Wi-Fi settings", emptyList()) }; awaitCancellation() }
                3 -> """{"action":"tap","ref":1}"""
                else -> """{"action":"finish","success":true,"message":"Wi-Fi settings opened."}"""
            }
        }, { first }, { _, move -> moves += move; ActResult(null) })
        val end = task.run("Show Bluetooth settings")
        assertEquals("Wi-Fi settings opened.", end.message)
        assertEquals(listOf(wanted, wrong), moves.map { it.target })
        assertEquals("Show Wi-Fi settings", requests[2].getString("task"))
        assertTrue(requests[2].getString("previous_result").contains("changed the task"))
        // What was done is not forgotten.
        assertEquals("tap \"Bluetooth\"", requests[2].getJSONObject("untrusted_screen").getJSONArray("actions_done_so_far").getString(0))
    }

    @Test fun nothingIsDoneWhileTheOwnerSpeaksAndAStaleStepOrFinishNeverRuns() = runBlocking {
        for (stale in listOf("""{"action":"tap","ref":2}""", """{"action":"finish","success":true,"message":"Old."}""")) {
            val moves = mutableListOf<CustomDecision.Move>()
            var asked = 0
            val speaking = kotlinx.coroutines.CompletableDeferred<Unit>()
            val task = CustomTask({ _, _ -> when (++asked) { 1 -> stale; 2 -> """{"action":"tap","ref":1}"""
                else -> """{"action":"finish","success":true,"message":"New."}""" } }, { first }, { _, move -> moves += move; ActResult(null) })
            task.hold = { speaking.await() }
            val run = launch { assertEquals("New.", task.run("Show Bluetooth settings").message) }
            kotlinx.coroutines.delay(20)
            assertEquals(1, asked); assertTrue(moves.isEmpty())
            task.steer("Show Wi-Fi settings", emptyList())
            speaking.complete(Unit)
            run.join()
            assertEquals(listOf(wrong), moves.map { it.target })
        }
    }

    @Test fun aTaskThatIsStoppedStillStops() = runBlocking {
        val asked = kotlinx.coroutines.CompletableDeferred<Unit>()
        val task = CustomTask({ _, _ -> asked.complete(Unit); awaitCancellation() }, { first }, { _, _ -> error("nothing may run") })
        val run = launch { task.run("Show Bluetooth settings") }
        asked.await()
        run.cancel(); run.join()
        assertTrue(run.isCancelled)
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

    @Test fun aLabelBesideARefMustBeThatControlsName() {
        val plan = CustomDecision.parse("""{"action":"tap","ref":2,"label":" blue tooth "}""", first)
        assertEquals(wanted, (plan.first as CustomDecision.Move).target)
        assertEquals("label is not the name of the control with that ref",
            assertThrows(LiveError::class.java) { CustomDecision.parse("""{"action":"tap","ref":1,"label":"Bluetooth"}""", first) }.reason)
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
            """{"action":"finish","success":true,"message":"{{vault:bank}}"}""" to "finish message looks like a secret",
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

    @Test fun theModelMayLookAndThenTapASpotOnThePictureAndNotWithoutIt() {
        val look = """{"action":"look"}"""
        val spot = """{"action":"tap_at","x":144,"y":960,"label":"Classic button"}"""
        val finish = """{"action":"finish","success":true,"message":"Done."}"""
        val plain = mutableListOf<JSONObject>(); val seen = mutableListOf<JSONObject>(); val moves = mutableListOf<CustomDecision.Move>()
        val refused = mutableListOf<String>()
        // A tap on a spot is refused while no picture was sent; then the model looks, taps, and looks again by itself.
        val replies = ArrayDeque(listOf(spot, look, spot, finish))
        val task = CustomTask({ _, input -> plain += JSONObject(input); replies.removeFirst() }, { first }, { _, move -> moves += move; ActResult(null) })
        task.shoot = { CustomTask.Shot(byteArrayOf(1), 576, 1280) }
        task.show = { _, input, _ -> seen += JSONObject(input); replies.removeFirst() }
        task.onRefused = { refused += it }
        runBlocking { task.run("Start the game") }
        assertEquals(listOf("tap_at without a picture"), refused)
        assertTrue(plain[0].getBoolean("can_look") && !plain[0].has("picture"))
        assertEquals(576, seen[0].getJSONObject("picture").getInt("width"))
        assertFalse(seen[0].has("can_look"))
        // The pixel is turned into the thousandths the touch uses, and the model's name travels with it for the safety checks.
        assertEquals(listOf(Action.Click(250, 750)), moves.map { it.action })
        assertEquals("Classic button", moves[0].name)
        // After a tap placed on a picture, the next request has a picture again.
        assertEquals(2, seen.size)
        // Outside the picture is no point on the screen.
        assertThrows(LiveError::class.java) { CustomDecision.parse("""{"action":"tap_at","x":576,"y":1,"label":"x"}""", first, CustomTask.Shot(byteArrayOf(1), 576, 1280)) }
        // A window that ends above a keyboard: a point in its picture is a point in that part of the screen.
        val above = CustomTask.Shot(byteArrayOf(1), 576, 640, 0, 0, 1000, 500)
        assertEquals(Action.Click(500, 250), (CustomDecision.parse("""{"action":"tap_at","x":288,"y":320,"label":"x"}""", first, above).first as CustomDecision.Move).action)
    }

    @Test fun aScreenWithNothingToReadIsLookedAtAtOnceAndWithoutEyesNeverMentioned() {
        val blank = first.copy(texts = emptyList(), elements = emptyList())
        val finish = """{"action":"finish","success":false,"message":"No."}"""
        var pictures = 0
        var input = JSONObject()
        val task = CustomTask({ _, i -> input = JSONObject(i); finish }, { blank }, { _, _ -> ActResult(null) })
        runBlocking { task.run("Find biryani") }
        assertFalse(input.has("can_look") || input.has("picture"))
        task.shoot = { pictures++; CustomTask.Shot(byteArrayOf(1), 576, 1280) }
        task.show = { _, i, _ -> input = JSONObject(i); finish }
        runBlocking { task.run("Find biryani") }
        assertEquals(1, pictures)
        assertTrue(input.has("picture"))
    }

    @Test fun aPictureThatCannotBeHadIsNotAskedForOverAndOver() {
        val requests = mutableListOf<JSONObject>()
        val task = CustomTask({ _, input -> requests += JSONObject(input); """{"action":"look"}""" }, { first }, { _, _ -> ActResult(null) })
        task.shoot = { null }
        task.show = { _, _, _ -> error("no picture was taken") }
        assertThrows(LiveError::class.java) { runBlocking { task.run("Start the game") } }
        assertTrue(requests.size.toString(), requests.size <= 4)
        assertFalse(requests[1].has("can_look"))
        assertTrue(requests[1].getString("previous_result").contains("No picture"))
    }

    @Test fun withEyesANameNoControlHasGetsOneMoreTryWithThePictureBeforeGivingUp() {
        val bad = """{"action":"tap","label":"Compose"}"""
        val spot = """{"action":"tap_at","x":100,"y":100,"label":"compose button"}"""
        val finish = """{"action":"finish","success":true,"message":"Done."}"""
        fun task(replies: ArrayDeque<String>, moves: MutableList<CustomDecision.Move>, seen: MutableList<JSONObject>) =
            CustomTask({ _, _ -> replies.removeFirst() }, { first }, { _, move -> moves += move; ActResult(null) }).apply {
                shoot = { CustomTask.Shot(byteArrayOf(1), 576, 1280) }
                show = { _, input, _ -> seen += JSONObject(input); replies.removeFirst() }
            }
        val moves = mutableListOf<CustomDecision.Move>(); val seen = mutableListOf<JSONObject>()
        runBlocking { task(ArrayDeque(listOf(bad, bad, spot, finish)), moves, seen).run("Write a mail") }
        assertEquals("compose button", moves.single().name)
        assertTrue(seen[0].getString("previous_result").contains("tap_at"))
        // Only one extra try: names that stay wrong still end the request.
        assertThrows(LiveError::class.java) { runBlocking { task(ArrayDeque(List(6) { bad }), mutableListOf(), mutableListOf()).run("Write a mail") } }
    }

    @Test fun nobodyIsAskedInTheMiddleOfARequestAndOnlyWhatWasAskedForIsDone() {
        fun runs(label: String, asked: Boolean, about: String = "") = CustomTask.unasked(listOf(label), about, asked) == null
        assertTrue(runs("Delete", asked = true))
        assertFalse(runs("Delete", asked = false))
        assertFalse(runs("Voice call", asked = false))
        // A plain "Confirm" is fine unless what it confirms is not.
        assertTrue(runs("Confirm", asked = false, about = "Set the alarm for 7:00"))
        assertFalse(runs("Confirm", asked = false, about = "Delete all photos"))
        assertFalse(runs("Confirm deletion", asked = false))
        // Money stays with the owner, whatever was asked for.
        for (label in listOf("Buy now", "Place order", "ऑर्डर करें")) assertFalse(label, runs(label, asked = true))
        assertFalse(runs("Confirm", asked = true, about = "Place order"))
        assertTrue(CustomTask.risky("delete the last photo")); assertFalse(CustomTask.risky("take a selfie"))
        // What was not asked for is left out, and the request goes on.
        val replies = ArrayDeque(listOf("""{"action":"tap","ref":1}""", """{"action":"finish","success":true,"message":"Done."}"""))
        var acted = 0
        val result = runBlocking { CustomTask({ _, _ -> replies.removeFirst() }, { first }, { _, _ -> acted++; ActResult("no", Refusal.UNASKED) }).run("Tidy up") }
        assertEquals(1, acted); assertEquals("Done.", result.message)
    }

    @Test fun aKeyShownOnScreenNeverGoesToTheModel() {
        assertFalse(CustomTask.allowed("api key: abcd1234efgh"))
        assertFalse(CustomTask.allowed("Authorization: Bearer abcdefgh12345678"))
        assertTrue(CustomTask.allowed("Keyboard settings"))
    }

    @Test fun aYesIsJudgedByTheWholeQuestionAboveIt() {
        val asked = "Do you want to pay for this subscription right now?"
        val dialog = CustomScreen(1, "app", listOf(asked), listOf(Element("Yes", 0, 0, 100, 100)))
        assertTrue(CustomTask.consentContext("Yes", dialog).contains("pay"))
    }

    @Test fun everyEightActionsASecondLookCanCorrectTheCourse() {
        var actions = 0
        var checks = 0
        val previous = mutableListOf<String>()
        val task = CustomTask({ system, input ->
            if (system.contains("You check a phone task")) { checks++; """{"advice":"Open the search page instead."}""" }
            else { previous += JSONObject(input).getString("previous_result")
                if (actions < 9) """{"action":"tap","ref":1}""" else """{"action":"finish","success":true,"message":"Done."}""" }
        }, { first.copy(texts = listOf("page $actions")) }, { _, _ -> actions++; ActResult(null) })
        task.supervise = true
        runBlocking { task.run("Find a song") }
        assertEquals(1, checks)
        assertEquals(1, previous.count { "Open the search page instead." in it })
    }

    @Test fun aPictureIsCheckedBeforeItIsTakenAndAgainBeforeItIsSent() = runBlocking {
        val jpeg = byteArrayOf(1, 2, 3)
        var taken = 0
        suspend fun picture(vararg safe: Boolean): ByteArray? {
            val answers = safe.iterator()
            return CustomTask.picture({ answers.next() }) { taken++; jpeg }
        }
        assertEquals(jpeg, picture(true, true))
        assertEquals(1, taken)
        // Unsafe at the first look: no picture is taken at all.
        assertEquals(null, picture(false))
        assertEquals(1, taken)
        // A private screen came up while it was taken: it is dropped.
        assertEquals(null, picture(true, false))
        // Android refused the picture, as for a protected window.
        assertEquals(null, CustomTask.picture({ true }) { null })
    }

    @Test fun anOpenedAppIsGivenTheFullRestBeforeItsScreenIsRead() {
        assertFalse(CustomTask.restsQuickly(Action.OpenApp("Clock")))
        listOf(Action.Click(1, 1), Action.Back, Action.Enter, null).forEach { assertTrue(CustomTask.restsQuickly(it)) }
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
        val other = """{"action":"tap","ref":2}"""
        val back = """{"action":"back"}"""
        val stuck = assertThrows(LiveError::class.java) { play(listOf(tap, tap, other, other, back, back), listOf(music)) }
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
        // A new button may appear, anywhere in the list, while every planned one is as it was.
        val delete = Element("Delete", 200, 500, 300, 600)
        assertTrue(pad("1").holds(pad("12", "46", keys = listOf(seven, plus, delete)), seven, sequence = true))
        assertTrue(pad("1").holds(pad("12", keys = listOf(delete, seven, plus)), seven, sequence = true))
        assertFalse(pad("1").holds(pad("12", keys = listOf(seven, plus, delete)), seven))
        // But not one that went, moved, swapped places, or shows money; and never a second copy of the target.
        assertFalse(pad("1").holds(pad("12", keys = listOf(delete, seven)), seven, sequence = true))
        assertFalse(pad("1").holds(pad("12", keys = listOf(plus, seven, delete)), seven, sequence = true))
        assertFalse(pad("1").holds(pad("12", keys = listOf(seven, plus, Element("Pay", 200, 500, 300, 600))), seven, sequence = true))
        assertFalse(pad("1").holds(pad("12", keys = listOf(seven, plus, seven.copy())), seven, sequence = true))
        // Nor in another window, nor past a switch that flipped.
        assertFalse(pad("1").holds(pad("12", keys = listOf(seven, plus, delete)).copy(window = first.window + 1), seven, sequence = true))
        val toggle = Element("Sound", 300, 500, 400, 600, on = false)
        assertFalse(pad("1", keys = listOf(seven, toggle)).holds(pad("12", keys = listOf(seven, toggle.copy(on = true), delete)), seven, sequence = true))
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

    @Test fun eightRefusedActionsStopATaskEvenWithSuccessesBetween() {
        var tries = 0
        val task = CustomTask({ _, _ -> """{"action":"wait"}""" }, { first },
            { _, _ -> ActResult(if (++tries % 2 == 0) null else "detail") })
        val stopped = assertThrows(LiveError::class.java) { runBlocking { task.run("Show settings") } }
        assertTrue(stopped.message!!, stopped.message!!.contains("too many actions were refused"))
        // Refused on every odd try: the eighth refusal is the fifteenth action.
        assertEquals(15, tries)
    }

    @Test fun aChangedScreenIsPlannedAgainAndThreeInARowAreStuck() {
        var tries = 0
        val run = play(List(6) { """{"action":"tap","ref":2}""" }, listOf(first)) {
            if (++tries % 3 != 0) ActResult("detail", Refusal.CHANGED) else ActResult(null)
        }
        assertEquals(6, run.moves.size)
        assertTrue(run.requests[1].getString("previous_result").contains("did not run"))
        assertFalse(run.requests[1].getString("previous_result").contains("detail"))

        var stuck = 0
        val task = CustomTask({ _, _ -> """{"action":"tap","ref":2}""" }, { first },
            { _, _ -> stuck++; ActResult("detail", Refusal.CHANGED) })
        assertThrows(LiveError::class.java) { runBlocking { task.run("Show settings") } }
        assertEquals(3, stuck)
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

    @Test fun aSearchThatReachedTheEndSaysTheNameIsNotThereWithTheNamesPassedAndIsNotRunAgain() {
        val typed = Element("my note", 0, 200, 1000, 300, Place.FIELD)
        // Rows 0 to 2, then the list stops moving. The model asks for the same search twice more, then for another name.
        val other = seek.replace("Battery", "Storage")
        val run = play(listOf(seek, seek, seek, other, """{"action":"wait"}"""), listOf(row(0, typed), row(1), row(2), row(2)))
        val told = run.requests[1]
        assertTrue(told.getString("previous_result"), told.getString("previous_result").contains("ran 3 times and stopped: the list no longer moves. So no control in this list has that name"))
        // The names are screen content: they travel in the untrusted part, without what was typed, and for one request.
        fun names(request: Int) = run.requests[request].getJSONObject("untrusted_screen").optJSONArray("names_passed_by_search")?.toString()
        assertEquals("""["Row 0","Row 1","Row 2"]""", names(1))
        assertFalse(told.getString("previous_result").contains("Row 1"))
        // The same search from a place the first one passed costs no scroll and gets the same answer.
        for (again in 2..3) {
            assertTrue(run.requests[again].getString("previous_result").contains("ran 0 times and stopped: the list no longer moves"))
            assertEquals(names(1), names(again))
        }
        // Another name is searched for. The request after the next action carries no names.
        assertEquals(4, run.moves.count { it.second.find != null })
        assertEquals("""["Row 2"]""", names(4))
        assertEquals(null, names(5))
        // Upwards, or from a place the search never passed, it runs.
        assertEquals(4, play(listOf(seek, seek.replace("down", "up")), listOf(row(0), row(1), row(1), row(0))).moves.size)
        val elsewhere = play(listOf(seek, """{"action":"back"}""", seek), listOf(row(5), row(6), row(6), row(1), row(2)))
        assertEquals(4, elsewhere.moves.count { it.second.find != null })
        // And its answer holds the names of the list it just searched, not of the first one.
        assertEquals("""["Row 1","Row 2"]""", elsewhere.requests[3].getJSONObject("untrusted_screen").getJSONArray("names_passed_by_search").toString())
        // A search in another app with the same few names on the screen runs too.
        assertEquals(4, play(listOf(seek, """{"action":"wait"}""", seek), listOf(row(0), row(1), row(1), row(1).copy(app = "other.app"))).moves.size)
    }

    @Test fun aSearchIsOneStepOfTheGoalsLimitAndThreeWithoutTheNameEndTheRoute() {
        // Two searches of 12 scrolls each used to be 24 of the goal's 25 steps. Now they are two.
        val rows = List(60) { row(it) }
        val run = play(listOf("""{"action":"wait","record":{"goals":["a","b"]}}""", seek, seek, seek, seek), rows)
        fun told(request: Int) = run.requests[request].getString("previous_result")
        assertTrue(told(2), told(2).contains("ran 12 times and stopped: the text did not appear within the scroll limit"))
        assertTrue(told(3), told(3).contains("ran 12 times"))
        // The third search without the name ends this route, and the count starts again for the next one.
        assertTrue(told(4), told(4).startsWith("Goal 1 made no progress this way"))
        assertTrue(told(5), told(5).contains("ran 12 times"))
        assertEquals(1 + 4 * 12, run.moves.size)
    }

    @Test fun anAppNameNoSingleAppHasIsAnsweredWithCloseNamesAndNotTriedTwice() {
        val apps = listOf("Clock", "World Clock Pro", "Maps", "Clock Widgets", "Alarm Clock", "Clockwork", "Clock Faces").map { App(it, "p.$it") }
        var launches = 0
        fun run(vararg replies: String): List<JSONObject> {
            val requests = mutableListOf<JSONObject>()
            runBlocking { CustomTask({ _, input -> requests += JSONObject(input); replies.getOrElse(requests.size - 1) { finish } }, { first },
                { _, move -> if (move.action is Action.OpenApp) { launches++; ActResult("Several apps match", Refusal.NO_APP) } else ActResult(null) })
                .run("Set a timer", apps = apps) }
            return requests
        }
        val ask = """{"action":"open_app","name":"Google Clock"}"""
        val told = run(ask)[1]
        assertTrue(told.getString("previous_result").contains("similar_app_names"))
        // Names only, five at most, in the untrusted part, and for that one request.
        assertEquals("""["Clock","World Clock Pro","Clock Widgets","Alarm Clock","Clock Faces"]""", told.getJSONObject("untrusted_screen").getJSONArray("similar_app_names").toString())
        assertFalse(told.getString("previous_result").contains("World Clock"))
        assertFalse(run(ask, """{"action":"wait"}""")[2].getJSONObject("untrusted_screen").has("similar_app_names"))
        // The same name again is not launched. A short request ends there; a long one changes route, then gives the goal up.
        launches = 0
        assertThrows(LiveError::class.java) { run(ask, ask.replace("Google Clock", " google clock ")) }
        assertEquals(1, launches)
        launches = 0
        val long = run("""{"action":"wait","record":{"goals":["a","b"]}}""", ask, ask, ask)
        assertEquals(1, launches)
        assertTrue(long[3].getString("previous_result").startsWith("That app name was refused before, so nothing was opened. Goal 1 made no progress this way"))
        // The refused name itself is never among the close names, also when two apps carry it.
        assertEquals(listOf("Clock Pro"), CustomTask.similarApps("clock", listOf(App("Clock", "a"), App("Clock", "b"), App("Clock Pro", "c"), App("Clockwork", "d"))))
        assertTrue(long[4].getString("previous_result").contains("given up. Go on with goal 2"))
    }

    // A banner is a window of its own above the app. These are the windows a touch sees: the app, the status
    // bar, and a banner that does or does not hold the touched point.
    private val app = com.dash.control.Pane(1, system = false, focused = true, bounds = listOf(0, 0, 1080, 2400), covers = true)
    private val bar = com.dash.control.Pane(5, system = true, focused = false, bounds = listOf(0, 0, 1080, 80), covers = false)
    private fun banner(covers: Boolean) = com.dash.control.Pane(6, system = true, focused = false, bounds = listOf(20, 90, 1060, 400), covers = covers)

    @Test fun aTouchIsHeldBackWhileAnotherWindowIsOverItOrCameSinceTheReading() {
        fun clear(vararg panes: com.dash.control.Pane, moved: Boolean = false) = com.dash.control.Panes.clear(panes.toList(), moved)
        fun system(vararg panes: com.dash.control.Pane) = com.dash.control.Panes.system(panes.toList())
        assertTrue(clear(app, bar))
        // A banner that was there before the reading and is over the control: the app's own tree never showed it.
        assertFalse(clear(app, bar, banner(covers = true)))
        // One that came between the reading and the touch, wherever it is: it may still be sliding in. It is
        // noticed because the system's windows are no longer where they were.
        assertFalse(system(app, bar) == system(app, bar, banner(covers = false)))
        assertFalse(clear(app, bar, banner(covers = false), moved = true))
        // Inside a sequence the reading is the one the sequence was planned on, so the same holds for every tap of it.
        assertFalse(clear(app, bar, moved = true))
        // One that was already there at the reading and is not over the spot does not hold the touch back.
        assertTrue(clear(app, bar, banner(covers = false)))
        // Another app's window above the app counts too, a window below it does not, and with no window in focus
        // or no windows read at all nothing is touched.
        assertFalse(clear(app, bar, com.dash.control.Pane(3, false, false, listOf(700, 1500, 1000, 1800), covers = true)))
        assertTrue(clear(app, bar, com.dash.control.Pane(0, false, false, listOf(0, 0, 1080, 2400), covers = true)))
        assertFalse(clear(app.copy(focused = false), bar))
        assertFalse(clear())
        // The keyboard is not a stranger: a touch beside or above it is made as before.
        assertTrue(clear(app, bar, com.dash.control.Pane(4, false, false, listOf(0, 1500, 1080, 2400), covers = true, keyboard = true)))
    }

    @Test fun aTouchThatASystemWindowMayHaveTakenEndsTheRequestWithNoFurtherTouch() {
        assertTrue(com.dash.control.Panes.taken(listOf(app, bar, banner(covers = true))))
        assertFalse(com.dash.control.Panes.taken(listOf(app, bar, banner(covers = false))))
        // A banner that came and went unseen: another app in front after a touch during which the system's windows moved.
        assertTrue(com.dash.control.Panes.strayed("com.store", "com.social", moved = true))
        // An app the touched control opened by itself moves no system window. The same app, or no touch, is nothing.
        assertFalse(com.dash.control.Panes.strayed("com.store", "com.social", moved = false))
        assertFalse(com.dash.control.Panes.strayed("com.store", "com.store", moved = true))
        assertFalse(com.dash.control.Panes.strayed(null, "com.social", moved = true))
        // Dash's part of it: the request ends, with what was reached, and nothing is touched or pressed after it.
        val phone = Phone()
        var asked = 0
        val replies = listOf("""{"action":"open_app","name":"Mail","record":{"goals":["a","b"]}}""",
            """{"steps":[{"action":"tap","ref":1},{"action":"tap","ref":1},{"action":"back"}]}""", """{"action":"back"}""")
        val stopped = assertThrows(LiveError::class.java) { runBlocking { CustomTask({ _, _ -> replies[asked++] }, { phone.screen() },
            { _, move -> if (move.target != null) ActResult("Another window came over the screen", Refusal.TAKEN) else phone.act(move) }).run("Do two things") } }
        assertTrue(stopped.message, stopped.message!!.startsWith("Dash stopped: another window came over the screen as it touched it"))
        assertEquals(listOf<Action>(Action.OpenApp("Mail")), phone.moves)
        assertEquals(2, asked)
    }

    @Test fun theNamesASearchPassedAreBounded() {
        val long = CustomScreen(1, "fixture.list", emptyList(), List(39) { Element("Row $it " + "x".repeat(60), 0, it * 10, 1000, it * 10 + 10) })
        val next = long.copy(elements = List(39) { Element("More $it", 0, it * 10, 1000, it * 10 + 10) })
        val names = play(listOf(seek), listOf(long, next, next)).requests[1].getJSONObject("untrusted_screen").getJSONArray("names_passed_by_search")
        assertEquals(50, names.length())
        assertEquals(40, names.getString(0).length)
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
            { first.copy(texts = listOf("Page $actions")) }, { _, _ -> actions++; ActResult(null) })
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
    /** A phone with apps of numbered pages. "Next" turns the page, "Dead" does nothing, and Mail interrupts once. */
    private class Phone {
        var app = "Launcher"; var page = 0; var asking = false
        val moves = mutableListOf<Action>()
        fun screen() = if (asking) CustomScreen(-1, app, listOf("Rate this app"), listOf(Element("Not now", 0, 0, 500, 100)))
            else CustomScreen(app.hashCode() * 31L + page, app, listOfNotNull("$app page $page", "K7Q9".takeIf { app == "Mail" && page == 2 }),
                listOf(Element("Next", 0, 0, 500, 100), Element("Dead", 0, 100, 500, 200)))
        fun act(move: CustomDecision.Move): ActResult {
            moves += move.action
            when {
                move.action is Action.OpenApp -> { app = (move.action as Action.OpenApp).name; page = 0 }
                move.target?.label == "Not now" -> asking = false
                move.target?.label == "Next" -> { page++; asking = app == "Mail" && page == 2 }
            }
            return ActResult(null)
        }
    }

    private val goals = listOf("Open Mail", "Mail first page", "Mail second page", "Read the code", "Open Shop", "Shop first page",
        "Use the dead control", "Shop second page", "Open Maps", "Maps first page", "Maps second page", "Maps third page")
    private fun next(record: String = "") = """{"action":"tap","ref":1$record}"""
    private fun done(vararg seen: String) = ""","record":{"done":[${seen.joinToString { "\"$it\"" }}]}"""
    private val dead = """{"action":"tap","ref":2}"""
    private fun record(request: JSONObject) = request.getJSONObject("untrusted_screen").getJSONObject("task_record")

    @Test fun aTwelveGoalRequestKeepsItsPlaceThroughADetourABadReplyAndAStuckGoal() = runBlocking {
        val replies = listOf(
            """{"action":"open_app","name":"Mail","record":{"goals":[${goals.joinToString { "\"$it\"" }}]}}""",
            next(done("Mail page 0")), next(done("Mail page 1")),
            next(),                                               // 3: the detour, "Not now"
            "I think the next step is",                           // 4: a bad reply
            """{"action":"wait","record":{"done":["Mail page 2","K7Q9"]}}""", // 5: two quotes settle one goal, not two
            """{"action":"open_app","name":"Shop","record":{"done":"K7Q9","facts":["code: K7Q9","made up: 42"]}}""",
            next(done("Shop page 0")),
            """{"action":"tap","ref":2${done("Shop page 1")}}""", dead, dead,   // 8-10: one route, a third tap on the same screen
            dead, dead, dead,                                     // 11-13: the same again, so the goal is given up
            next(),                                               // 14
            """{"action":"open_app","name":"Maps"${done("Shop page 2")}}""",
            next(done("Maps page 0")),
            """{"action":"wait"${done("Maps page 9")}}""",        // 17: evidence that is not on the screen
            next(done("Maps page 1")), next(done("Maps page 2")),
            finish,                                               // 20: "finished" with a goal still open
            """{"action":"finish","success":true,"message":"All done"${done("Maps page 3")}}""")
        val phone = Phone()
        val requests = mutableListOf<JSONObject>()
        val result = CustomTask({ _, input -> requests += JSONObject(input); replies[requests.size - 1] },
            { phone.screen() }, { _, move -> phone.act(move) }).run("Do the twelve things")

        assertEquals(replies.size, requests.size) // the record rides in the replies: no call was added
        // The detour and the bad reply cost nothing that was reached.
        assertEquals("3. Mail second page", record(requests[3]).getString("current"))
        assertEquals(2, record(requests[5]).getJSONArray("settled").length())
        assertEquals("4. Read the code", record(requests[6]).getString("current"))
        assertTrue(requests[5].getString("previous_result").contains("not a valid Dash action"))
        // A fact read in Mail is there in Shop. One that was on no screen is not.
        assertEquals("Shop", requests[7].getJSONObject("untrusted_screen").getString("app"))
        assertEquals("""["code: K7Q9"]""", record(requests[7]).getJSONArray("facts").toString())
        // No progress: another route first, then the goal is given up and the next one goes on.
        assertTrue(requests[11].getString("previous_result").startsWith("Goal 7 made no progress this way"))
        assertTrue(requests[14].getString("previous_result").contains("given up. Go on with goal 8"))
        assertEquals("8. Shop second page", record(requests[14]).getString("current"))
        // Done needs evidence from the screen, and finish needs every goal settled.
        assertTrue(requests[18].getString("previous_result").contains("record.done was refused"))
        assertEquals("10. Maps first page", record(requests[18]).getString("current"))
        assertTrue(requests[21].getString("previous_result").startsWith("Not finished"))
        assertEquals(CustomDecision.Finish(false, "Not done: Use the dead control (failed: no progress on two routes). Done: " +
            (goals - "Use the dead control").joinToString("; ") + "."), result)
        // Only the current goal keeps its actions, so the last request is no longer than an early one.
        assertEquals(1, requests[21].getJSONObject("untrusted_screen").getJSONArray("actions_done_so_far").length())
        assertTrue(requests[21].toString().length < requests[1].toString().length + 12 * 80)
    }

    @Test fun stopEndsALongRequestAtOnce() = runBlocking {
        val phone = Phone()
        var asked = 0
        val job = launch {
            CustomTask({ _, _ -> if (++asked == 3) awaitCancellation(); if (asked == 1) """{"action":"open_app","name":"Mail","record":{"goals":["a","b"]}}""" else next() },
                { phone.screen() }, { _, move -> phone.act(move) }).run("Do two things")
        }
        while (asked < 3) kotlinx.coroutines.yield()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(2, phone.moves.size)
        assertEquals(3, asked)
    }

    @Test fun aLongRequestStopsOnTimeAndSaysWhatWasReached() {
        fun stoppedAfter(first: String): Pair<Int, String?> {
            val phone = Phone()
            var asked = 0
            val task = CustomTask({ _, _ -> if (++asked == 1) first else next() }, { phone.screen() }, { _, move -> phone.act(move) })
            task.now = { asked * 60_000L }
            val stopped = assertThrows(Exception::class.java) { runBlocking { task.run("Keep turning pages") } }
            return asked to stopped.message.takeIf { stopped is LiveError }
        }
        assertEquals(3 to null, stoppedAfter(next())) // a short request times out as before, with the coroutine timeout
        assertEquals(15 to "Dash stopped at its time limit. Not done: a; b. Done: nothing.", stoppedAfter("""{"action":"wait","record":{"goals":["a","b"]}}"""))
    }

    /** A request with three goals whose first is reached, then [bad] twice (null is a reply cut short), then the second goal. */
    private fun afterTwo(bad: String?, times: Int = 2): Pair<CustomDecision.Finish, List<JSONObject>> {
        val phone = Phone()
        val requests = mutableListOf<JSONObject>()
        val replies = listOf("""{"action":"open_app","name":"Mail","record":{"goals":["a","b","c"]}}""",
            """{"action":"tap","ref":1,"record":{"done":"Mail page 0"}}""") + List(times) { bad } +
            listOf("""{"action":"tap","ref":1,"record":{"done":"Mail page 1"}}""", """{"action":"wait","record":{"done":"Mail page 2"}}""")
        return runBlocking { CustomTask({ _, input ->
            requests += JSONObject(input)
            replies.getOrElse(requests.size - 1) { finish } ?: throw LiveError("The custom endpoint response was cut short.", reason = CustomDecision.CUT_SHORT)
        }, { phone.screen() }, { _, move -> phone.act(move) }).run("Do three things") } to requests
    }

    @Test fun twoRepliesDashCannotUseCostOneGoalAndTheNextGoalGoesOn() {
        // The endings of the five long requests on the phone: a name no control has, wrong fields, no JSON, cut short.
        for (bad in listOf("""{"action":"tap","label":"Compose"}""", "Sure, tapping Next now.", null)) {
            val (result, requests) = afterTwo(bad)
            assertEquals("Not done: b (failed: two replies Dash could not use). Done: a; c.", result.message)
            assertEquals("Goal 2 got two replies Dash could not use and was given up. Go on with goal 3.", requests[4].getString("previous_result"))
            assertEquals("3. c", requests[4].getJSONObject("untrusted_screen").getJSONObject("task_record").getString("current"))
        }
    }

    @Test fun theRequestAfterAnUnusableReplyIsHeldToTheShapeOfOneActionOnThatScreen() {
        val schemas = mutableListOf<JSONObject>()
        var plain = 0
        val task = CustomTask({ _, _ -> if (plain++ == 0) "Sure, tapping it now." else finish }, { first }, { _, _ -> ActResult(null) })
        task.brief = { _, _, schema -> schemas += JSONObject(schema); """{"action":"tap","ref":2}""" }
        runBlocking { task.run("Show settings") }
        // One forced request, then plain ones again.
        assertEquals(1, schemas.size); assertEquals(2, plain)
        val shapes = schemas[0].getJSONArray("anyOf").let { all -> List(all.length()) { all.getJSONObject(it) } }
        fun shape(action: String) = shapes.single { it.getJSONObject("properties").getJSONObject("action").getJSONArray("enum").getString(0) == action }
        // A tap only by a ref that is on the screen: no name, no list of steps, nothing else.
        assertEquals("[1,2]", shape("tap").getJSONObject("properties").getJSONObject("ref").getJSONArray("enum").toString())
        assertEquals(setOf("action", "ref", "record"), shape("tap").getJSONObject("properties").keys().asSequence().toSet())
        assertTrue(shapes.all { !it.getBoolean("additionalProperties") })
        assertTrue(shapes.none { it.getJSONObject("properties").has("label") || it.getJSONObject("properties").has("steps") })
        assertEquals(300, shape("finish").getJSONObject("properties").getJSONObject("message").getInt("maxLength"))
        // A screen without controls offers no tap at all.
        assertFalse(CustomDecision.schema(second).contains("\"tap\""))
        // What the shape allows, the parser takes.
        for (reply in listOf("""{"action":"tap","ref":1,"record":{"done":"Connections","goals":["a","b"],"facts":["x: Connections"]}}""",
            """{"action":"scroll","direction":"down","find":"Battery"}""", """{"action":"scroll","direction":"up"}""", """{"action":"type","text":"jazz"}""",
            """{"action":"open_app","name":"Clock"}""", """{"action":"finish","success":false,"message":"No."}""", """{"action":"enter"}"""))
            CustomDecision.parse(reply, first)
    }

    @Test fun aFinishMessageThatIsTooLongIsCutAndAnEmptyOneGetsAFixedSentence() {
        fun finish(success: Boolean, message: String) = CustomDecision.parse("""{"action":"finish","success":$success,"message":"$message"}""", first).first
        assertEquals(CustomDecision.Finish(false, "x".repeat(300)), finish(false, "x".repeat(900)))
        assertEquals(CustomDecision.Finish(true, "Done."), finish(true, " "))
        // Not finished stays not finished.
        assertEquals(CustomDecision.Finish(false, "Dash could not finish that."), finish(false, ""))
        // The cut message still passes the same filter as before.
        assertThrows(LiveError::class.java) { finish(true, "x".repeat(20) + " {{vault:bank}}") }
        // Also where the cut would have hidden it, and a cut never leaves half a character.
        assertThrows(LiveError::class.java) { finish(true, "x".repeat(296) + " {{vault:bank}}") }
        assertEquals(299, (finish(true, "x".repeat(299) + "😀😀") as CustomDecision.Finish).message.length)
    }

    @Test fun aForcedReplyDoesNotTapAControlWhoseNameAnotherShares() {
        val twin = first.copy(elements = first.elements + first.elements[0].copy(top = 900, bottom = 1000))
        val refused = mutableListOf<String>()
        var plain = 0
        val moves = mutableListOf<CustomDecision.Move>()
        fun task() = CustomTask({ _, _ -> if (plain++ == 0) "no json" else finish }, { twin }, { _, move -> moves += move; ActResult(null) })
            .apply { onRefused = { refused += it } }
        // The forced reply picks one of the twins: it is refused and nothing is tapped, but the model is asked once more, freely.
        var forced = 0
        runBlocking { task().apply { brief = { _, _, _ -> forced++; """{"action":"tap","ref":1}""" } }.run("Show settings") }
        assertEquals(listOf("not a JSON object", "forced reply chose a name several controls share"), refused)
        assertEquals(0, moves.size)
        assertEquals(1, forced); assertEquals(2, plain)
        // That free reply is the last one: when it cannot be used either, the request ends.
        assertThrows(LiveError::class.java) { runBlocking { CustomTask({ _, _ -> "no json" }, { twin }, { _, move -> moves += move; ActResult(null) })
            .apply { brief = { _, _, _ -> forced++; """{"action":"tap","ref":1}""" } }.run("Show settings") } }
        assertEquals(2, forced)
        assertEquals(0, moves.size)
        // An endpoint that refuses the shape is asked again plainly, and the request goes on.
        plain = 0
        runBlocking { task().apply { brief = { _, _, _ -> throw LiveError("The custom endpoint returned HTTP 400.") } }.run("Show settings") }
        assertEquals(2, plain)
        // A control with a name of its own is tapped, and without a forced reply a ref to a twin is as good as ever.
        plain = 0
        runBlocking { task().apply { brief = { _, _, _ -> """{"action":"tap","ref":2}""" } }.run("Show settings") }
        assertEquals(1, moves.size)
        plain = 0
        runBlocking { CustomTask({ _, _ -> if (plain++ == 0) """{"action":"tap","ref":1}""" else finish }, { twin }, { _, move -> moves += move; ActResult(null) }).run("Show settings") }
        assertEquals(2, moves.size)
    }

    private fun cutShort(): String = throw LiveError("The custom endpoint response was cut short.", reason = CustomDecision.CUT_SHORT)

    @Test fun oneReplyCutShortIsAskedAgainBrieflyAndCostsNoGoal() {
        val (result, requests) = afterTwo(null, times = 1)
        assertTrue(requests[3].getString("previous_result").contains("cut short"))
        assertTrue(requests[3].getString("previous_result").contains("briefly"))
        assertFalse(result.message, "failed" in result.message)
        // The one request after it goes out without reasoning, and the one after that as usual.
        var plain = 0; var short = 0
        val task = CustomTask({ _, _ -> if (plain++ == 0) cutShort() else if (plain == 2) """{"action":"wait"}""" else finish }, { home }, { _, _ -> ActResult(null) })
        task.brief = { _, _, _ -> short++; """{"action":"wait"}""" }
        runBlocking { task.run("Find jazz") }
        assertEquals(1, short); assertEquals(3, plain)
        // Without goals it is asked again too, and two in a row end the request as two bad replies always did.
        var asked = 0
        assertTrue(runBlocking { CustomTask({ _, _ -> if (asked++ == 0) cutShort() else finish }, { home }, { _, _ -> ActResult(null) }).run("Find jazz") }.success)
        assertThrows(LiveError::class.java) { runBlocking { CustomTask({ _, _ -> cutShort() }, { home }, { _, _ -> ActResult(null) }).run("Find jazz") } }
    }

    @Test fun aNameNoControlHasIsAnsweredWithTheRefsOfSimilarNamesAndNeverTapped() {
        val screen = music.copy(elements = listOf(Element("Search songs", 0, 0, 500, 100), Element("Library", 0, 100, 500, 200), Element("Search", 0, 200, 500, 300)))
        val run = play(listOf("""{"action":"tap","label":"Search bar"}"""), listOf(screen))
        assertTrue(run.requests[1].getString("previous_result").contains("Controls with a similar name have ref 1, 3."))
        assertFalse("Search songs" in run.requests[1].getString("previous_result"))
        assertEquals(0, run.moves.size)
        assertEquals(" No control on this screen has a similar name.", screen.near("Compose"))
        // In a long request the screen is read again first. If it changed, the refs would point elsewhere, so none are sent.
        val goals = """{"action":"wait","record":{"goals":["a","b"]}}"""
        fun retry(then: CustomScreen) = play(listOf(goals, """{"action":"tap","label":"Search bar"}"""), listOf(screen, screen, then)).requests[2].getString("previous_result")
        assertTrue(retry(screen).contains("have ref 1, 3"))
        assertFalse(retry(screen.copy(elements = screen.elements.reversed())).contains("ref 1"))
    }

    @Test fun aReplyTheEndpointBlockedOrAFailedEndpointStillEndsALongRequest() {
        for (error in listOf(LiveError("Blocked.", denied = true, reason = "blocked"), LiveError("No network."))) {
            val phone = Phone()
            var asked = 0
            assertEquals(error, assertThrows(LiveError::class.java) { runBlocking { CustomTask({ _, _ ->
                if (asked++ == 0) """{"action":"wait","record":{"goals":["a","b"]}}""" else throw error
            }, { phone.screen() }, { _, move -> phone.act(move) }).run("Do two things") } })
            assertEquals(2, asked)
        }
    }

    @Test fun whatWasReachedSurvivesTwoBadRepliesAndTwoGoalsFailedInARow() {
        fun stops(vararg after: String): String? {
            val phone = Phone()
            val replies = listOf("""{"action":"open_app","name":"Mail","record":{"goals":["a","b","c"]}}""",
                // The whole list again, after the first goal is settled: it is not opened a second time.
                """{"action":"tap","ref":1,"record":{"done":"Mail page 0","goals":["a","b","c"]}}""") + after
            var asked = 0
            return assertThrows(LiveError::class.java) { runBlocking {
                CustomTask({ _, _ -> replies[asked++] }, { phone.screen() }, { _, move -> phone.act(move) }).run("Do three things")
            } }.message
        }
        // Two bad replies cost one goal, not the request. It ends when no goal is left to try.
        val bad = "failed: two replies Dash could not use"
        assertEquals("Dash could not work out what to tap here. Say it another way. Not done: b ($bad); c ($bad). Done: a.", stops("no", "no", "no", "no"))
        // A finish that says no is believed at once, and its reason comes first.
        val phone = Phone()
        val refusal = listOf("""{"action":"wait","record":{"goals":["a","b"]}}""", """{"action":"finish","success":false,"message":"That needs a payment."}""")
        var asked = 0
        assertEquals(CustomDecision.Finish(false, "That needs a payment. Not done: a; b. Done: nothing."), runBlocking {
            CustomTask({ _, _ -> refusal[asked++] }, { phone.screen() }, { _, move -> phone.act(move) }).run("Do two things") })
        val gaveUp = """{"action":"wait","record":{"failed":"not there"}}"""
        assertEquals("Dash stopped: 2 goals in a row could not be reached. Not done: b (failed: not there); c (failed: not there). Done: a.",
            stops(gaveUp, gaveUp))
    }

    @Test fun aOneGoalRequestCarriesNoRecordAndNothingTypedIsKept() {
        assertFalse(play(emptyList(), listOf(first)).requests[0].getJSONObject("untrusted_screen").has("task_record"))
        // A model that sends a list of one all the same pays nothing for it: two calls, and its own finish stands.
        val one = play(listOf("""{"action":"wait","record":{"goals":["Find jazz"]}}"""), listOf(first))
        assertEquals(2, one.requests.size)
        assertFalse(one.requests[1].getJSONObject("untrusted_screen").has("task_record"))
        val record = TaskRecord()
        val shown = first.copy(texts = listOf("Connections", "jazz playlist", "smooth jazz tonight"))
        fun note(json: String) = record.update(kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject, shown, listOf("jazz", "smooth jazz tonight"))
        assertEquals("", note("""{"goals":["Find the playlist","Play it"]}"""))
        // A placeholder "failed", or one beside an accepted "done", gives no goal up.
        assertEquals("", note("""{"failed":""}"""))
        assertEquals("", note("""{"done":"jazz playlist","failed":"not needed"}"""))
        // A later list cannot drop the goal that is still open. It only adds.
        assertEquals("", note("""{"goals":["Share it"]}"""))
        assertEquals("2. Play it", record.json()!!.getString("current"))
        assertEquals("""["Share it"]""", record.json()!!.getJSONArray("later").toString())
        assertTrue(note("""{"facts":["name: jazz playlist"]}""").contains("fact was refused"))
        assertTrue(note("""{"facts":["said: jazz tonight"]}""").contains("fact was refused")) // part of what was typed
        assertEquals("""["1. Find the playlist: done"]""", record.json()!!.getJSONArray("settled").toString())
        assertEquals("[]", record.json()!!.getJSONArray("facts").toString())
        // A goal added later cannot carry typed text on either.
        assertTrue(note("""{"goals":["Send smooth jazz tonight to Asha"]}""").contains("goal was refused"))
        assertEquals("""["Share it"]""", record.json()!!.getJSONArray("later").toString())
    }

    /** The camera of 26 December: its button changes nothing on the screen, and the gallery shows a photo without a word. */
    private fun selfie(vararg replies: String, saves: Boolean, counted: Boolean = true, goal: String = "Take a selfie", only: String? = null): Triple<CustomDecision.Finish, Int, List<String>> {
        val camera = CustomScreen(1, "camera", listOf("Front camera preview"), listOf(Element("Take photo", 0, 800, 500, 900), Element("View photos or videos", 500, 800, 1000, 900)))
        val gallery = CustomScreen(2, "gallery", emptyList(), listOf(Element("Favourite", 0, 0, 500, 100)))
        var now = first
        var asked = 0
        var saved = 0
        val log = mutableListOf<String>()
        val task = CustomTask({ _, _ -> replies[asked++] }, { now }, { _, move ->
            when {
                move.action is Action.OpenApp -> now = camera
                move.target?.label == "Take photo" -> if (saves) saved++
                else -> now = gallery
            }
            ActResult(null)
        })
        if (counted) task.pictures = { saved }
        task.onRecord = { log += it }
        return Triple(runBlocking { if (only != null) task.run(only) else task.run("open camera, take a selfie", goals = listOf("Open the camera app", goal)) }, asked, log)
    }
    private val openCamera = """{"action":"open_app","name":"Camera"}"""
    private val press = """{"action":"tap","ref":1,"record":{"done":"Front camera preview"}}"""
    private val look = """{"action":"tap","ref":2}"""
    private val claim = """{"action":"finish","success":true,"message":"Taken.","record":{"done":"2. Take a selfie: selfie photo shown in gallery"}}"""

    @Test fun aSelfieIsDoneWhenThePhoneSavedAPictureWhateverTheModelQuotes() {
        // As soon as it is saved the request is over: no look in the gallery, no more model calls.
        val (result, asked, log) = selfie(openCamera, press, saves = true)
        assertEquals(CustomDecision.Finish(true, "Done: Open the camera app; Take a selfie."), result)
        assertEquals(2, asked)
        assertEquals("goal 2 done (the phone saved a picture)", log.last())
    }

    @Test fun aSelfieAskedForAloneIsHeldToTheSameProof() {
        val tap = """{"action":"tap","ref":1}"""
        val end = """{"action":"finish","success":true,"message":"Taken."}"""
        for (only in listOf("Take a selfie", "can you take a selfie?")) {
            assertTrue(only, selfie(openCamera, tap, saves = true, only = only).first.success)
            val unsure = selfie(openCamera, tap, look, end, end, saves = false, only = only).first
            assertFalse(only, unsure.success)
            assertTrue(unsure.message, unsure.message.startsWith("Could not confirm"))
            // The camera's own button is always on the screen, so quoting it proves nothing.
            val quoted = """{"action":"finish","success":true,"message":"Taken.","record":{"done":"Take photo"}}"""
            assertFalse(only, selfie(openCamera, tap, quoted, quoted, quoted, saves = false, only = only).first.success)
        }
    }

    @Test fun aSelfieNobodySawSavedIsNeitherDoneNorCalledNotDone() {
        val unsure = CustomDecision.Finish(false, "Could not confirm: Take a selfie. Done: Open the camera app.")
        assertEquals(unsure, selfie(openCamera, press, look, claim, finish, saves = false).first)
        assertEquals(unsure, selfie(openCamera, press, look, claim, finish, saves = true, counted = false).first)
        // A saved picture proves nothing about a goal that asks for more than a picture.
        assertEquals("Could not confirm: Take a selfie and send it to Ravi. Done: Open the camera app.",
            selfie(openCamera, press, look, claim, finish, saves = true, goal = "Take a selfie and send it to Ravi").first.message)
        // The model says so without having pressed anything for it: that is not done.
        assertEquals("Not done: Take a selfie. Done: Open the camera app.",
            selfie(openCamera, claim.replace("2. Take a selfie: selfie photo shown in gallery", "Front camera preview"), finish, finish, saves = false).first.message)
    }

    @Test fun aCorrectionKeepsWhatFinishedGoalsDid() = runBlocking {
        val phone = Phone()
        val requests = mutableListOf<JSONObject>()
        lateinit var task: CustomTask
        fun ran(at: Int) = requests[at].getJSONObject("untrusted_screen").getJSONArray("actions_done_so_far").toString()
        task = CustomTask({ _, input ->
            requests += JSONObject(input)
            when (requests.size) {
                1 -> """{"action":"open_app","name":"Mail"}"""
                2 -> """{"action":"wait"${done("Mail page 0")}}"""
                3 -> { launch { task.steer("Open Mail, then Shop, then Maps", listOf("Open Shop", "Open Maps"), done = listOf("OpenApp Mail")) }; awaitCancellation() }
                4 -> """{"action":"open_app","name":"Shop"}"""
                5 -> """{"action":"open_app","name":"Maps"${done("Shop page 0")}}"""
                else -> """{"action":"finish","success":true,"message":"All open."${done("Maps page 0")}}"""
            }
        }, { phone.screen() }, { _, move -> phone.act(move) })
        assertTrue(task.run("Open Mail, then Clock", goals = listOf("Open Mail", "Open Clock")).success)
        assertEquals("""["OpenApp Mail"]""", ran(3))
        // Also after the first of the new goals is settled.
        assertEquals("""["OpenApp Mail","open_app Maps"]""", ran(5))
    }

    @Test fun aSecretInACorrectionNeverReachesTheModel() {
        for (bad in listOf("my password is hunter2", " ", "a".repeat(1_001))) {
            val sent = mutableListOf<String>()
            lateinit var task: CustomTask
            task = CustomTask({ _, input -> sent += input; if (sent.size == 1) task.steer(bad, null); """{"action":"tap","ref":1}""" },
                { first }, { _, _ -> error("nothing may run") })
            assertThrows(LiveError::class.java) { runBlocking { task.run("Show Bluetooth settings") } }
            assertEquals(1, sent.size)
        }
    }

    @Test fun aCorrectionDuringAShortcutIsStillDone() = runBlocking {
        for (said in listOf("Open Clock", "Go home")) {
            var now = first
            val sent = mutableListOf<JSONObject>()
            lateinit var task: CustomTask
            task = CustomTask({ _, input -> sent += JSONObject(input); """{"action":"finish","success":true,"message":"Timer set."}""" }, { now },
                { _, _ -> now = first.copy(app = "pkg.Clock"); task.steer("Open Clock and set a timer", emptyList()); ActResult(null) })
            assertEquals(said, "Timer set.", task.run(said, apps = installed).message)
            assertEquals("Open Clock and set a timer", sent.single().getString("task"))
        }
    }

    /** Runs [replies] on the test phone and returns the answer, the moves and the record's log. */
    private fun longRun(vararg replies: String): Triple<CustomDecision.Finish, List<Action>, List<String>> {
        val phone = Phone()
        val log = mutableListOf<String>()
        var asked = 0
        val result = runBlocking { CustomTask({ _, _ -> replies.getOrElse(asked++) { finish } }, { phone.screen() }, { _, move -> phone.act(move) })
            .apply { onRecord = { log += it } }.run("Do two things") }
        return Triple(result, phone.moves, log)
    }

    @Test fun aGoalReachedOnAPageAlreadyLeftIsTickedFromWhatDashReadThere() {
        // One plan reaches the first goal in Mail and moves on to Shop, so the model first speaks on Shop.
        val (result, _, log) = longRun("""{"action":"open_app","name":"Mail","record":{"goals":["a","b"]}}""",
            """{"steps":[{"action":"tap","ref":1},{"action":"open_app","name":"Shop"}]}""",
            """{"action":"wait","record":{"done":"Mail page 1"}}""",
            // Spacing and punctuation do not matter. A text from before this goal began does not count for it.
            """{"action":"wait","record":{"done":"mail, page 1"}}""",
            """{"action":"wait","record":{"done":"SHOP page-0"}}""")
        assertEquals(CustomDecision.Finish(true, "Done: a; b."), result)
        assertEquals(listOf("goal 1 done (evidence on an earlier screen of this goal)",
            "goal 2 done refused (evidence on no screen read for this goal)", "goal 2 done (evidence on this screen)"), log)
    }

    @Test fun aQuoteIsKeptOnlyLetterForLetterAndAShortOneCountsOnlyOnTheScreenInFront() {
        val shown = first.copy(texts = listOf("Total 6,003", "meet at noon"))
        val record = TaskRecord()
        fun note(json: String, read: List<String> = emptyList(), typed: List<String> = emptyList()) =
            record.update(kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject, shown, typed, read)
        fun settled() = record.json()!!.getJSONArray("settled")
        note("""{"goals":["a","b","c","d"]}""")
        // Reworded punctuation ticks the goal but is not quoted, so typed text cannot slip past its check that way.
        assertEquals("", note("""{"done":"meet-at-noon"}""", typed = listOf("meet at noon")))
        assertEquals("1. a: done", settled().getString(0))
        assertEquals("", note("""{"done":"6003"}"""))
        assertEquals("2. b: done", settled().getString(1))
        // Two letters from an earlier screen are too little. Four are enough, and a word-for-word quote is kept.
        assertTrue(note("""{"done":"ok"}""", read = listOf("Look here")).contains("record.done was refused"))
        assertEquals("", note("""{"done":"Look"}""", read = listOf("Look here")))
        assertEquals("3. c: done, seen \"Look\"", settled().getString(2))
    }

    @Test fun onceEveryGoalIsSettledNothingMoreIsTapped() {
        val (result, moves, log) = longRun("""{"action":"open_app","name":"Mail","record":{"goals":["a","b"]}}""",
            """{"action":"tap","ref":1,"record":{"done":"Mail page 0"}}""",
            // The last goal is settled by this reply, so its tap and everything after it stay undone.
            """{"action":"tap","ref":1,"record":{"done":"Mail page 1"}}""", """{"action":"tap","ref":1}""")
        assertEquals(CustomDecision.Finish(true, "Done: a; b."), result)
        assertEquals(2, moves.size)
        // With a failed goal the request ends the same way, says so, and the log has the reason.
        val (failed, fewer, why) = longRun("""{"action":"open_app","name":"Mail","record":{"goals":["a","b"]}}""",
            """{"action":"tap","ref":1,"record":{"done":"Mail page 0"}}""", """{"action":"tap","ref":1,"record":{"failed":"not there"}}""")
        assertEquals(CustomDecision.Finish(false, "Not done: b (failed: not there). Done: a."), failed)
        assertEquals(2, fewer.size)
        assertEquals(listOf("goal 1 done (evidence on this screen)", "goal 2 failed (given up by the model)", "finish not completed (a goal failed)"), why)
        // A finish with a goal still open is logged with that goal's number.
        assertEquals("finish not completed (goal 2 still open)", longRun("""{"action":"open_app","name":"Mail","record":{"goals":["a","b"]}}""",
            """{"action":"tap","ref":1,"record":{"done":"Mail page 0"}}""", finish, finish).third.last())
    }

    @Test fun aRowAndItsPartWithOneNameAreOneControlAndSeveralRowsAreNamedByRef() {
        val row = Element("Display", 0, 100, 1000, 200)
        val part = Element("Display", 800, 120, 950, 180)
        val nested = CustomScreen(1, "fixture.list", listOf("Display"), listOf(Element("Sound", 0, 0, 1000, 100), row, part))
        assertEquals(row, nested.only("Display"))
        val twice = nested.copy(elements = listOf(row, Element("Display", 0, 300, 1000, 400)))
        assertEquals(null, twice.only("Display"))
        // A pane that also holds a control of another name is not a row: a tap in its middle could land there.
        assertEquals(null, nested.copy(elements = listOf(Element("Display", 0, 0, 1000, 2000), Element("Sound", 0, 0, 1000, 100), part)).only("Display"))
        assertEquals(" Controls with that name have ref 1, 2: tap the one you mean by its ref.", twice.refs("Display"))
        assertEquals(" No control has that name: it is only text. Tap the control it belongs to by its ref.",
            nested.copy(elements = listOf(Element("Sound", 0, 0, 1000, 100))).refs("Display"))
        // A search that ends on several rows tells the model their refs, and taps none of them.
        val find = """{"steps":[{"action":"scroll","direction":"down","find":"Display"},{"action":"tap","label":"Display"}]}"""
        val run = play(listOf(find), listOf(nested.copy(elements = listOf(Element("Sound", 0, 0, 1000, 100)), texts = emptyList()), twice))
        assertEquals(1, run.moves.size)
        assertTrue(run.requests[1].getString("previous_result").endsWith("have ref 1, 2: tap the one you mean by its ref."))
    }

    @Test fun theSameActionOnTheSameScreenIsNotRunAThirdTimeWhateverItsWindow() {
        var looks = 0
        var taps = 0
        // The window is numbered anew at every look; what it shows never changes.
        val task = CustomTask({ _, _ -> """{"action":"tap","ref":2}""" }, { first.copy(window = (++looks).toLong()) },
            { _, _ -> taps++; ActResult(null) })
        val stopped = assertThrows(LiveError::class.java) { runBlocking { task.run("Show settings") } }
        assertTrue(stopped.message, "third time" in stopped.message!!)
        assertEquals(2, taps)
    }

    @Test fun aScrollSearchStopsAtANameThatContainsTheTextAndGivesItsRef() {
        val album = Element("Battery saver, Settings", 0, 500, 1000, 600)
        val run = play(listOf(seekAndTap), listOf(row(0), row(1), row(2, album), row(3)))
        assertEquals(listOf(scroll, scroll), run.moves.map { it.second })
        val told = run.requests[1].getString("previous_result")
        assertTrue(told, "contains it have ref 2" in told && "were not run" in told)
        assertFalse("saver" in told)
    }

    @Test fun aScrollSearchStopsAfterTwoScrollsWithNoNewName() {
        // The text ticks, so the screen never matches the one before, but the list shows the same names.
        val run = play(listOf(seek), List(30) { row(0).copy(texts = listOf("Tick $it")) })
        assertEquals(2, run.moves.size)
        assertTrue(run.requests[1].getString("previous_result").contains("showed no new name"))
    }

    @Test fun aSharedNameIsAnsweredWithItsRefsAndARefBesideItsLabelPicksOne() {
        val twins = first.copy(elements = listOf(wrong, wanted, wanted.copy(top = 900, bottom = 1000)))
        val run = play(listOf("""{"action":"tap","label":"Bluetooth"}""", """{"action":"tap","ref":3,"label":"Bluetooth"}"""), listOf(twins))
        assertTrue(run.requests[1].getString("previous_result").contains("Controls with that name have ref 2, 3"))
        assertEquals(listOf(twins.elements[2]), run.moves.map { it.second.target })
    }

    @Test fun goalsReadInTheRequestSeedTheRecordAndFactsTravelAsContext() {
        val phone = Phone()
        val requests = mutableListOf<JSONObject>()
        val replies = listOf("""{"action":"open_app","name":"Mail","record":{"goals":["Open the mail app","Open the shop app"]}}""",
            """{"action":"open_app","name":"Shop","record":{"done":"Mail page 0"}}""", """{"action":"wait","record":{"done":"Shop page 0"}}""")
        val result = runBlocking { CustomTask({ _, input -> requests += JSONObject(input); replies[requests.size - 1] }, { phone.screen() },
            { _, move -> phone.act(move) }).run("Open Mail then Shop", goals = listOf("Mail", "Shop"), facts = listOf("shop: corner store")) }
        // The model's own list, in other words, adds nothing to the two goals already there.
        assertEquals(CustomDecision.Finish(true, "Done: Mail; Shop."), result)
        assertEquals("1. Mail", record(requests[0]).getString("current"))
        assertEquals("""["shop: corner store"]""", requests[0].getJSONArray("owner_memory").toString())
    }

    @Test fun hindiAndKannadaWordsKeepTheirMarksAndCountForMoneySendingAndYes() {
        assertEquals(listOf("संगीत बॉक्स"), CustomTask.similarApps("मेरा संगीत", listOf(App("संगीत बॉक्स", "a"))))
        listOf("भेजो", "भेज दें", "ಕಳುಹಿಸಿ").forEach { assertTrue(it, CustomTask.sends(it)) }
        listOf("पैसे", "ಹಣ ಪಾವತಿಸಿ", "ಒಟ್ಟು").forEach { assertTrue(it, first.copy(texts = listOf(it)).money()) }
        assertFalse(first.copy(texts = listOf("ಹಣ್ಣು")).money())
        val asked = CustomScreen(1, "app", listOf("सब हटाएँ?"), listOf(Element("हाँ", 0, 0, 100, 100)))
        assertEquals("सब हटाएँ?", CustomTask.consentContext("हाँ", asked))
        assertEquals("सब हटाएँ?", CustomTask.consentContext("ಸರಿ", asked))
    }

    @Test fun textDashTriedToTypeStaysOutOfTheRecordEvenWhenTheTypingWasRefused() {
        val shown = first.copy(texts = listOf("Connections", "meet at noon"))
        val run = play(listOf("""{"action":"wait","record":{"goals":["Open the chat","Write the note"]}}""",
            """{"action":"type","text":"meet at noon"}""",
            """{"action":"wait","record":{"done":"meet at noon"}}"""), listOf(shown)) {
            if (it.action is Action.InputText) ActResult("The screen changed.", Refusal.CHANGED) else ActResult(null)
        }
        assertFalse(run.requests.last().getJSONObject("untrusted_screen").getJSONObject("task_record").toString().contains("meet at noon"))
    }
}
