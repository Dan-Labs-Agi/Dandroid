package com.dash.agent.safety

import kotlinx.coroutines.withTimeoutOrNull

/**
 * Decides whether a screen or a text may be sent to a cloud model, using only what the phone reads
 * itself. A screen that cannot be checked is [Sensitivity.UNSURE], never [Sensitivity.NOT_SENSITIVE].
 */
object CloudGate {
    enum class Sensitivity { SENSITIVE, NOT_SENSITIVE, UNSURE }

    /** A busy app takes a few hundred milliseconds to read. */
    const val CHECK_TIMEOUT_MS = 800L
    /** After a vault fill, no frame may leave the phone for this long: the secret may still be on screen. */
    const val VAULT_HOLD_MS = 2000L

    /** Classifies a screen from locally read data only. */
    fun sensitivity(screen: ScreenInfo): Sensitivity {
        if (!screen.readable || screen.pkg == null) return Sensitivity.UNSURE
        if (screen.locked || screen.secretVisible) return Sensitivity.SENSITIVE
        if (PaymentGuard.reason(screen) != null) return Sensitivity.SENSITIVE
        if (Words.firstMatch(screen.joined, SafetyLists.secretScreenPhrases) != null) return Sensitivity.SENSITIVE
        if (SecretPatterns.shownOnScreen(screen.joined)) return Sensitivity.SENSITIVE
        return Sensitivity.NOT_SENSITIVE
    }

    /** Tells a private screen from one that just couldn't be checked, which is worth another try. */
    suspend fun judge(now: Long, lastVaultFill: Long?, read: suspend () -> ScreenInfo): Sensitivity {
        if (lastVaultFill != null && now - lastVaultFill < VAULT_HOLD_MS) return Sensitivity.SENSITIVE
        return try {
            withTimeoutOrNull(CHECK_TIMEOUT_MS) { sensitivity(read()) }
        } catch (e: Exception) { null } ?: Sensitivity.UNSURE
    }

    /** May this text go to a cloud model? No if it contains a secret, any known vault value or a payment prompt. */
    fun allowText(text: String, vaultValues: Collection<String> = emptyList()): Boolean =
        !SecretPatterns.containsSecret(text, vaultValues) &&
            Words.firstMatch(text, SafetyLists.paymentScreenPhrases) == null
}
