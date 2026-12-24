package com.dash.agent.safety

import kotlinx.coroutines.withTimeoutOrNull

/**
 * plan2 P5, P8, I10: the single door any cloud call must pass through. Today the agent is
 * offline-only and has no cloud path, so nothing calls this yet; the future OpenAI planner and
 * any cloud speech-to-text MUST route through it. Every error or doubt answers "local only".
 */
object CloudGate {
    enum class Route { CLOUD_OK, LOCAL_ONLY }
    enum class Sensitivity { SENSITIVE, NOT_SENSITIVE, UNSURE }

    /** A busy app takes a few hundred milliseconds to read. */
    const val CHECK_TIMEOUT_MS = 800L
    const val SENSITIVE_STEP = "[sensitive step, local only]"
    /** After a vault fill, no frame may leave the phone for this long (plan2 §3). */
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

    /**
     * Decides where one step may run. Fails closed: a slow, throwing or unsure check, or a recent
     * vault fill, means [Route.LOCAL_ONLY].
     */
    suspend fun route(now: Long, lastVaultFill: Long?, read: suspend () -> ScreenInfo): Route =
        if (judge(now, lastVaultFill, read) == Sensitivity.NOT_SENSITIVE) Route.CLOUD_OK else Route.LOCAL_ONLY

    /** Tells a private screen from one that just couldn't be checked, which is worth another try. */
    suspend fun judge(now: Long, lastVaultFill: Long?, read: suspend () -> ScreenInfo): Sensitivity {
        if (lastVaultFill != null && now - lastVaultFill < VAULT_HOLD_MS) return Sensitivity.SENSITIVE
        return try {
            withTimeoutOrNull(CHECK_TIMEOUT_MS) { sensitivity(read()) }
        } catch (e: Exception) { null } ?: Sensitivity.UNSURE
    }

    /** History as it may be sent to the cloud: sensitive steps replaced by a fixed marker. */
    fun redact(history: List<String>, sensitiveSteps: Set<Int>): List<String> =
        history.mapIndexed { i, step -> if (i in sensitiveSteps) SENSITIVE_STEP else step }

    /**
     * plan2 P8: may this transcript (text only, never audio) go to a cloud model? No if it
     * contains a secret pattern or any known vault value.
     */
    fun allowText(text: String, vaultValues: Collection<String> = emptyList()): Boolean =
        !SecretPatterns.containsSecret(text, vaultValues) &&
            Words.firstMatch(text, SafetyLists.paymentScreenPhrases) == null
}
