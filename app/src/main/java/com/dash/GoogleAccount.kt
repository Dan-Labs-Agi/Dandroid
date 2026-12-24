package com.dash

import android.content.Context
import android.util.Log
import com.clerk.api.Clerk
import com.clerk.api.ClerkConfigurationOptions
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.sso.OAuthProvider
import com.clerk.api.sso.SSOCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Google account that unlocks Gemini, signed in through Clerk. Clerk starts only when someone
 * uses it, so ChatGPT users never contact it.
 *
 * This decides what the app shows. It can't protect a key inside the APK: that needs a server.
 */
internal object GoogleAccount {
    private const val SIGNED_IN = "signedIn"
    private const val START_MS = 15_000L
    private const val BROWSER_MS = 600_000L
    private const val SETTLE_MS = 5_000L

    /** [message] is safe to show. */
    class Failed(message: String) : Exception(message)

    val configured get() = BuildConfig.CLERK_PUBLISHABLE_KEY.isNotEmpty()

    // Clerk loads its session in the background, and offline it may not load at all, so remember the result.
    fun signedIn(context: Context) = configured && prefs(context).getBoolean(SIGNED_IN, false)

    /** Opens Google in the browser. New users get an account. */
    suspend fun signIn(context: Context) {
        if (!configured) throw Failed("Google sign-in isn’t set up in this build yet.")
        start(context)
        // Left over from a sign-out that never reached Clerk. Always ask Google again.
        if (Clerk.user != null && Clerk.auth.signOut() is ClerkResult.Failure)
            throw Failed("Couldn’t reach the sign-in service. Check your connection and try again.")
        val result = withTimeoutOrNull(BROWSER_MS) { Clerk.auth.signInWithOAuth(OAuthProvider.GOOGLE) }
            ?: throw Failed("Sign-in timed out. Try again.")
        if (result is ClerkResult.Failure) {
            Log.w("Dash", "Google sign-in failed: ${result.throwable?.javaClass?.simpleName ?: result.error?.errors?.firstOrNull()?.code}")
            throw Failed(if (result.throwable is SSOCancellationException) "Sign-in was cancelled. Try again."
                else "Google sign-in didn’t complete. Try again.")
        }
        // Clerk also reports success for an account that still has required details missing.
        withTimeoutOrNull(SETTLE_MS) { Clerk.userFlow.filterNotNull().first() }
            ?: throw Failed("Your account needs more details to finish signing in.")
        prefs(context).edit().putBoolean(SIGNED_IN, true).apply()
    }

    /** True when Clerk no longer has the remembered session, for example after it was revoked. */
    suspend fun expired(context: Context): Boolean {
        if (!signedIn(context)) return false
        try { start(context) } catch (_: Failed) { return false }
        delay(SETTLE_MS)
        if (Clerk.user != null) return false
        prefs(context).edit().remove(SIGNED_IN).apply()
        return true
    }

    /** Forgets the account now. [endSession] tells Clerk. */
    fun signOut(context: Context) = prefs(context).edit().remove(SIGNED_IN).apply()

    suspend fun endSession(context: Context) {
        if (!configured) return
        try { start(context) } catch (_: Failed) { return }
        if (Clerk.user != null) Clerk.auth.signOut()
    }

    private suspend fun start(context: Context) {
        try {
            Clerk.initialize(context.applicationContext, BuildConfig.CLERK_PUBLISHABLE_KEY,
                ClerkConfigurationOptions(telemetryEnabled = false))
        } catch (_: IllegalArgumentException) {
            throw Failed("Google sign-in isn’t set up correctly in this build.")
        }
        withTimeoutOrNull(START_MS) { Clerk.isInitialized.first { it } }
            ?: throw Failed("Couldn’t reach the sign-in service. Check your connection and try again.")
    }

    private fun prefs(context: Context) = context.getSharedPreferences("google", Context.MODE_PRIVATE)
}
