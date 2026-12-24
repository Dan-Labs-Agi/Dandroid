package com.dash.agent.safety

import com.dash.agent.Action
import com.dash.agent.vault.Placeholders

/**
 * plan2 P3: the one gate between Sico's parsed action and the device. Sico's output is untrusted;
 * every decision here comes from the action's shape and the locally read [ScreenInfo].
 * Step, time and repetition limits stay in [com.dash.agent.Orchestrator].
 */
object SafetyPolicy {
    sealed interface Verdict {
        data object Allow : Verdict
        /** Ask the user first; act only on an explicit yes. */
        data class Confirm(val reason: String) : Verdict
        /** Refuse this action. [handOff] = stop the task and let the user finish by hand. */
        data class Deny(val reason: String, val handOff: Boolean = false) : Verdict
    }

    /**
     * @param label text of the element under a tap (null for no label or non-tap actions).
     * @param place what that element is, read on the phone.
     * @param summary Sico's one-line summary for this step.
     */
    fun check(action: Action, screen: ScreenInfo, label: String?, summary: String,
              place: Place = Place.BUTTON): Verdict {
        if (action.terminal) return Verdict.Allow
        if (screen.locked) return Verdict.Deny("The phone is locked")
        if (!inRange(action)) return Verdict.Deny("Coordinates outside the screen")

        // Leaving a screen is always allowed, even a payment screen: it can only reduce risk.
        if (action == Action.Back || action == Action.Home || action == Action.Wait) return Verdict.Allow

        // Fail closed: without the screen's text there is no way to rule out a payment or a secret.
        if (!screen.readable) return Verdict.Deny("Can't read this screen safely")

        PaymentGuard.reason(screen)?.let { return Verdict.Deny("Finish this payment yourself: $it", handOff = true) }

        if (action is Action.InputText) {
            val placeholder = Placeholders.whole(action.text)
            // Vault fills carry their own checks (app binding, unlock, field) in VaultFill.
            if (placeholder != null) return Verdict.Allow
            if (Placeholders.mentions(action.text)) return Verdict.Deny("A vault placeholder must be typed on its own")
            if (SecretPatterns.containsSecret(action.text)) return Verdict.Deny("Won't type something that looks like a secret; use the vault")
            if (screen.focusedSecret) return Verdict.Deny("Won't type into a password or PIN field")
            return Verdict.Allow
        }

        val tap = action is Action.Click || action is Action.DoubleTap || action is Action.LongPress || action == Action.Enter
        if (!tap) return Verdict.Allow // drag, scroll
        val risk = RiskClassifier.classify(label, summary, place)
        return when (risk.level) {
            RiskClassifier.Level.PAYMENT -> Verdict.Deny("Payments are yours to finish (\"${risk.word}\")", handOff = true)
            RiskClassifier.Level.CONFIRM -> Verdict.Confirm(describe(action, label, risk.word))
            RiskClassifier.Level.NONE -> Verdict.Allow
        }
    }

    private fun describe(action: Action, label: String?, word: String?): String {
        val what = if (action == Action.Enter) "press Enter" else "tap"
        val target = label?.trim()?.takeIf { it.isNotEmpty() }?.take(60)
        return if (target != null) "Dash wants to $what \"$target\"." else "Dash wants to $what something that looks like \"$word\"."
    }

    private fun inRange(action: Action): Boolean {
        fun ok(vararg v: Int) = v.all { it in 0..1000 }
        return when (action) {
            is Action.Click -> ok(action.x, action.y)
            is Action.DoubleTap -> ok(action.x, action.y)
            is Action.LongPress -> ok(action.x, action.y)
            is Action.Drag -> ok(action.x1, action.y1, action.x2, action.y2)
            else -> true
        }
    }
}
