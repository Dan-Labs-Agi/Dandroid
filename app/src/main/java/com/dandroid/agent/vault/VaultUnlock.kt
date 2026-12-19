package com.dandroid.agent.vault

import android.app.Activity
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal

/**
 * Asks for a fingerprint, face or screen lock. Success opens the Keystore's [Vault.UNLOCK_SECONDS]
 * window. Uses the framework BiometricPrompt (API 30+), so no androidx.biometric dependency.
 */
object VaultUnlock {
    fun prompt(activity: Activity, title: String, done: (Boolean) -> Unit) {
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
            .build()
        prompt.authenticate(CancellationSignal(), activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = done(true)
            override fun onAuthenticationError(code: Int, message: CharSequence) = done(false)
        })
    }
}
