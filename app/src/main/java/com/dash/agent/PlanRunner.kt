package com.dash.agent

import com.dash.agent.safety.CloudGate
import com.dash.agent.safety.Place
import com.dash.agent.safety.SafetyLists
import com.dash.agent.safety.SafetyPolicy
import com.dash.agent.safety.ScreenInfo
import com.dash.agent.safety.Words
import com.dash.agent.vault.Placeholders
import kotlinx.coroutines.delay

/** One named cursor pressing one button. */
internal data class Press(
    val cursor: String, val button: String,
    /** Roughly where it is, to tell buttons with the same name apart. */
    val at: Pair<Int, Int>? = null,
    /** For a switch or checkbox: what it should end up as. One that already is gets left alone. */
    val on: Boolean? = null,
)

/**
 * What happens on one screen, in this order: open an app, press buttons together, type into the
 * focused field, search. The next stage waits until [expect], if any, is on the screen.
 */
internal data class Stage(val presses: List<Press> = emptyList(), val expect: String = "", val open: String = "",
                          val type: String = "", val enter: Boolean = false)

internal data class Plan(val stages: List<Stage>, val note: String) {
    companion object {
        const val MAX_CURSORS = 5
        const val MAX_STAGES = 6
    }
}

/** [problem] is null when every stage finished. [done] says what happened, in order, either way. */
internal class PlanResult(val problem: String?, val done: List<String>)

/** One reading of the phone. [window] changes whenever another window, keyboard or field comes up.
 * [field] is true when a text field that is safe to type in has the cursor. */
internal class PlanScreen(val info: ScreenInfo, val elements: List<Element>, val window: Long, val field: Boolean = false)

/** What a plan needs from the phone. An interface so the rules can be tested without one. */
internal interface PlanPhone {
    /** A fresh reading, or null when the session ended or Dash may not act here. */
    suspend fun read(): PlanScreen?
    /** Moves every cursor to its button at once: name and point. */
    suspend fun point(cursors: List<Pair<String, Pair<Int, Int>>>)
    /** Presses [element], which must come from the last [read]. */
    suspend fun press(cursor: String, element: Element): Boolean
    /** The package of the app with this name, or null when that isn't clear. */
    suspend fun app(name: String): String?
    suspend fun open(pkg: String): Boolean
    suspend fun type(text: String): Boolean
    /** Presses Enter, but only where the field says that means search. */
    suspend fun search(): Boolean
    /** The owner spoke or ended the session. */
    val stopped: Boolean
}

/**
 * Runs several cursors in stages, handing over the moment the next stage's buttons are there. Within a
 * stage the cursors move together and press one right after another. All buttons are found and checked
 * before the first press, and the screen is read again before each later one: a list that moves a
 * ticked row must not put the next press on another row.
 *
 * Anything that needs the owner's OK is refused here, so it only ever happens as a single tap.
 */
internal class PlanRunner(
    private val phone: PlanPhone,
    /** How long a stage may take to appear, and an app to open and load. */
    private val waitMs: Long = 4_000, private val openMs: Long = 9_000,
    /** How long a press may take to show. */
    private val changeMs: Long = 1_500,
    /** Exact names get this long to appear before a similar one will do. */
    private val exactMs: Long = 700,
    private val pollMs: Long = 60,
) {
    private class Stop(message: String) : Exception(message)
    private class Target(val press: Press, val element: Element)
    private val done = ArrayList<String>()
    private var app: String? = null
    private fun now() = System.nanoTime() / 1_000_000

    /** [window] is the one in the last picture the model saw, or null if there is none. */
    suspend fun run(plan: Plan, window: Long?): PlanResult {
        var problem: String? = null
        var number = 1
        try {
            var seen: PlanScreen? = null
            if (plan.stages.first().open.isEmpty()) {
                seen = read()
                if (seen.window != window) throw Stop("The screen changed. Check the newest picture and try again.")
                app = seen.info.pkg
            }
            plan.stages.forEachIndexed { i, stage ->
                number = i + 1
                val opened = stage.open.isNotEmpty() || i > 0 && plan.stages[i - 1].open.isNotEmpty()
                stage(stage, plan.note, seen, window, if (opened) openMs else waitMs, last = i == plan.stages.lastIndex)
                seen = null
            }
        } catch (e: Stop) {
            problem = "Stopped in stage $number of ${plan.stages.size}: ${e.message}"
        }
        return PlanResult(problem, done)
    }

    private suspend fun stage(stage: Stage, note: String, seen: PlanScreen?, window: Long?, limit: Long, last: Boolean) {
        if (stage.open.isNotEmpty()) open(stage.open)
        if (stage.presses.isNotEmpty()) press(stage, note, seen, window, limit, last)
        if (stage.type.isNotEmpty()) type(stage.type, note, limit)
        if (stage.enter) search(note, last)
        if (stage.expect.isNotEmpty() && !until(limit) { Words.contains(it.info.joined, stage.expect) })
            throw Stop("The text you expected did not show up.")
    }

    private suspend fun open(name: String) {
        if (phone.stopped) throw Stop(INTERRUPTED)
        val pkg = phone.app(name) ?: throw Stop("There is no app called \"$name\", or several.")
        if (pkg in SafetyLists.paymentPackages) throw Stop("Payment apps are for the owner to use.")
        if (!phone.open(pkg)) throw Stop("\"$name\" could not be opened.")
        app = pkg
        if (!until(openMs) { true }) throw Stop("\"$name\" did not open.")
        done += "opened $name"
    }

    private suspend fun press(stage: Stage, note: String, seen: PlanScreen?, window: Long?, limit: Long, last: Boolean) {
        var screen = seen ?: appeared(stage, limit) ?: return // the field to type in is ready already
        // Positions only mean something on the screen the model saw.
        val placed = screen.window == window
        val targets = stage.presses.map { Target(it, find(screen, it, if (placed) it.at else null, stage)) }
        targets.groupBy { it.element }.values.firstOrNull { it.size > 1 }?.let {
            throw Stop("Two cursors were given \"${it[0].press.button}\". Use one per button.")
        }
        targets.forEach { check(screen, it.element, note) }

        val todo = targets.filter { target ->
            val on = target.element.on
            val already = target.press.on != null && on == target.press.on
            if (already) done += "${target.press.button}: already ${state(on)}"
            !already
        }
        if (todo.isEmpty()) return
        phone.point(todo.map { it.press.cursor to Elements.aim(screen.elements, it.element, it.element.x, it.element.y) })
        val before = screen
        todo.forEachIndexed { i, target ->
            val press = target.press
            val first = target.element
            var element = first
            // The first was read just before the cursors moved, unless it waited for the model.
            if (i > 0 || seen != null) {
                screen = read()
                if (screen.window != before.window)
                    throw Stop(if (i == 0) "The screen changed." else "The screen changed after \"${todo[i - 1].press.button}\".")
                element = find(screen, press, first.x to first.y, stage)
                // Of several with one name, only its place tells which it was.
                val moved = element.x != first.x || element.y != first.y
                if (moved && Elements.all(screen.elements, press.button).size > 1)
                    throw Stop("The buttons called \"${press.button}\" moved.")
                check(screen, element, note)
                if (element.on != first.on) throw Stop("\"${press.button}\" changed by itself.")
            }
            if (!phone.press(press.cursor, element)) throw Stop("The app refused the press on \"${press.button}\". Try tap instead.")
            done += "${press.button}: pressed"
        }
        todo.forEach { if (it.element.on != null) switched(it.press, it.element) }
        // The next stage may use the same name, so it must not find it on the screen that is leaving.
        val opens = todo.any { it.element.on == null }
        if (opens && (stage.type.isEmpty() && !last || stage.type.isNotEmpty() && before.field)) changed(before)
    }

    private suspend fun type(text: String, note: String, limit: Long) {
        var screen: PlanScreen? = null
        if (!until(limit) { screen = it; it.field }) throw Stop("No text field was ready for typing.")
        if (Placeholders.mentions(text)) throw Stop("Fill saved secrets with type_text, not in a plan.")
        allowed(screen!!, Action.InputText(text), null, note)
        if (phone.stopped) throw Stop(INTERRUPTED)
        if (!phone.type(text)) throw Stop("The field did not take the text.")
        done += "typed the text"
    }

    private suspend fun search(note: String, last: Boolean) {
        val before = read()
        allowed(before, Action.Enter, null, note)
        if (!phone.search()) throw Stop("Enter does not search here. If it is safe, use press_enter.")
        done += "pressed Enter"
        if (!last) changed(before)
    }

    private suspend fun read(): PlanScreen {
        if (phone.stopped) throw Stop(INTERRUPTED)
        val screen = phone.read() ?: throw Stop("The phone can't be used right now.")
        if (phone.stopped) throw Stop(INTERRUPTED)
        return screen
    }

    /** Polls the plan's app until [test] passes. Between screens there may be nothing to read for a moment. */
    private suspend fun until(limit: Long, test: (PlanScreen) -> Boolean): Boolean {
        val start = now()
        var other = false
        while (true) {
            if (phone.stopped) throw Stop(INTERRUPTED)
            val screen = phone.read()
            if (phone.stopped) throw Stop(INTERRUPTED)
            other = screen != null && screen.info.pkg != null && screen.info.pkg != app
            if (screen != null && !other && screen.window >= 0 && screen.info.readable && test(screen)) return true
            if (now() - start >= limit) break
            delay(pollMs)
        }
        if (other) throw Stop("Another app opened.")
        return false
    }

    /**
     * The screen once every button of the stage is on it and has stopped moving. Null when the stage
     * only wanted to reach a text field, and that already has the cursor.
     */
    private suspend fun appeared(stage: Stage, limit: Long): PlanScreen? {
        val start = now()
        var last: PlanScreen? = null
        var places: List<Element>? = null
        var typing = false
        until(limit) { screen ->
            last = screen
            val loose = now() - start >= exactMs
            val all = stage.presses.map { candidates(screen, it, stage, loose) }
            val current = if (all.any { it.isEmpty() }) null else all.flatten()
            val still = current != null && current == places
            places = current
            typing = !still && current == null && loose && stage.type.isNotEmpty() && screen.field
            still || typing
        }
        // Falling through on time says which button is missing.
        return if (typing) null else last ?: throw Stop("The phone can't read this screen.")
    }

    private fun candidates(screen: PlanScreen, press: Press, stage: Stage, loose: Boolean): List<Element> {
        val same = Elements.likely(screen.elements, press.button, loose).filter { it.clickable }
        if (same.isNotEmpty() || !loose || stage.type.isEmpty() || stage.presses.size > 1) return same
        // A search box often shows a hint nobody could guess. If it is the only field, it is the one.
        return screen.elements.filter { it.place == Place.FIELD && it.clickable }.takeIf { it.size == 1 }.orEmpty()
    }

    private fun find(screen: PlanScreen, press: Press, near: Pair<Int, Int>?, stage: Stage): Element {
        val same = candidates(screen, press, stage, loose = false).ifEmpty { candidates(screen, press, stage, loose = true) }
        if (same.isEmpty()) throw Stop("There is no button called \"${press.button}\".")
        if (same.size > 1 && near == null) throw Stop("There are ${same.size} buttons called \"${press.button}\". Use tap with a position.")
        return if (near == null) same.single()
            else same.minBy { (it.x - near.first) * (it.x - near.first) + (it.y - near.second) * (it.y - near.second) }
    }

    private fun check(screen: PlanScreen, element: Element, note: String) =
        allowed(screen, Action.Click(element.x, element.y), element, note)

    private fun allowed(screen: PlanScreen, action: Action, element: Element?, note: String) {
        // The model has not seen a later stage's screen, so a private one ends the plan.
        if (CloudGate.sensitivity(screen.info) != CloudGate.Sensitivity.NOT_SENSITIVE) throw Stop("This screen is private.")
        when (val verdict = SafetyPolicy.check(action, screen.info, element?.label, note, element?.place ?: Place.BUTTON)) {
            SafetyPolicy.Verdict.Allow -> Unit
            is SafetyPolicy.Verdict.Deny -> throw Stop(verdict.reason)
            is SafetyPolicy.Verdict.Confirm -> throw Stop((element?.let { "\"${it.label.take(60)}\"" } ?: "Enter") +
                " needs the owner's OK. Leave it out of the plan and do it by itself.")
        }
    }

    /** A press on a switch has worked once it shows. It may also leave, like a ticked item in a list. */
    private suspend fun switched(press: Press, before: Element) {
        val wanted = press.on ?: !before.on!!
        val worked = until(changeMs) { screen ->
            val now = Elements.all(screen.elements, press.button)
            now.isEmpty() || now.any { it.on == wanted }
        }
        if (!worked) throw Stop("\"${press.button}\" did not turn ${state(wanted)}.")
    }

    /** Gives a press a moment to show. Some change nothing visible, so this never stops the plan. */
    private suspend fun changed(before: PlanScreen) {
        val start = now()
        while (now() - start < changeMs) {
            val screen = phone.read()
            if (phone.stopped) throw Stop(INTERRUPTED)
            if (screen != null && (screen.window != before.window || screen.info.pkg != before.info.pkg ||
                    screen.elements != before.elements || screen.info.texts != before.info.texts)) return
            delay(pollMs)
        }
    }

    private fun state(on: Boolean?) = if (on == true) "on" else "off"

    private companion object { const val INTERRUPTED = "The owner interrupted. Listen before you act." }
}
