package com.dash.agent

import com.dash.agent.safety.CloudGate
import com.dash.agent.safety.CloudGate.Sensitivity
import com.dash.agent.safety.ScreenInfo
import com.dash.agent.safety.SecretPatterns
import com.dash.agent.vault.Placeholders
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GuardsTest {
    // --- secrets ---
    @Test fun cardNumbersNeedALuhnPass() {
        assertTrue(SecretPatterns.hasCardNumber("card 4111 1111 1111 1111"))
        assertFalse(SecretPatterns.hasCardNumber("Order #1234567812345678"))
        assertFalse(SecretPatterns.hasCardNumber("call 9876543210"))
    }

    @Test fun disclosuresAreSecrets() {
        assertTrue(SecretPatterns.containsSecret("my bank PIN is 4821"))
        assertTrue(SecretPatterns.containsSecret("OTP: 482193"))
        assertTrue(SecretPatterns.containsSecret("mera pin 4821 hai"))
        assertTrue(SecretPatterns.containsSecret("the code is S3NT1NEL-9917", listOf("S3NT1NEL-9917")))
        assertFalse(SecretPatterns.containsSecret("turn on wifi and open settings"))
    }

    // --- what may leave the phone ---
    @Test fun sensitivityComesFromLocalScreenData() {
        val plain = ScreenInfo("com.android.settings", listOf("Wi-Fi", "Bluetooth"))
        assertEquals(Sensitivity.NOT_SENSITIVE, CloudGate.sensitivity(plain))
        assertEquals(Sensitivity.SENSITIVE, CloudGate.sensitivity(plain.copy(texts = listOf("Enter the OTP sent to you"))))
        assertEquals(Sensitivity.SENSITIVE, CloudGate.sensitivity(plain.copy(secretVisible = true)))
        assertEquals(Sensitivity.SENSITIVE, CloudGate.sensitivity(ScreenInfo("com.phonepe.app", listOf("Home"))))
        assertEquals(Sensitivity.UNSURE, CloudGate.sensitivity(ScreenInfo.UNREADABLE))
        assertEquals(Sensitivity.UNSURE, CloudGate.sensitivity(plain.copy(pkg = null)))
    }

    @Test fun theWordPinOrPasswordAloneDoesNotHideAScreen() {
        fun check(vararg text: String) = CloudGate.sensitivity(ScreenInfo("com.linkedin.android", text.toList()))
        for (plain in listOf("Pin to profile", "Pin this post", "Password manager", "Change password", "Password tips for 2026"))
            assertEquals(plain, Sensitivity.NOT_SENSITIVE, check(plain, "Share", "Post"))
        for (secret in listOf("PIN: 4821", "Password: correcthorse", "Your OTP is 482193", "Enter your password", "Enter PIN",
            "password hunter2", "Your PIN is 4821"))
            assertEquals(secret, Sensitivity.SENSITIVE, check(secret))
        assertEquals(Sensitivity.SENSITIVE, check("PIN", "4821"))
    }

    @Test fun aScreenThatCannotBeCheckedIsUnsureNotPrivate() = runBlocking {
        val plain = ScreenInfo("com.android.settings", listOf("Wi-Fi"))
        assertEquals(Sensitivity.UNSURE, CloudGate.judge(10_000, null) { error("tree gone") })
        assertEquals(Sensitivity.UNSURE, CloudGate.judge(10_000, null) { delay(1_000); plain })
        assertEquals("Just after a vault fill", Sensitivity.SENSITIVE, CloudGate.judge(10_000, 9_000) { plain })
        assertEquals(Sensitivity.NOT_SENSITIVE, CloudGate.judge(20_000, 9_000) { plain })
        assertEquals("A busy screen may take a while", Sensitivity.NOT_SENSITIVE, CloudGate.judge(10_000, null) { delay(300); plain })
    }

    @Test fun transcriptsWithSecretsAreHeldBack() {
        assertFalse(CloudGate.allowText("my bank PIN is 4821"))
        assertFalse(CloudGate.allowText("what's the upi pin"))
        assertFalse(CloudGate.allowText("type S3NT1NEL-9917 there", listOf("S3NT1NEL-9917")))
        assertTrue(CloudGate.allowText("what's the weather in Pune"))
    }

    // --- vault placeholders ---
    @Test fun placeholders() {
        assertEquals("wifi_home", Placeholders.whole(" {{vault:wifi_home}} "))
        assertNull(Placeholders.whole("{{vault:wifi_home}} and more"))
        assertNull(Placeholders.whole("{{vault:Wifi}}"))
        assertTrue(Placeholders.mentions("{{ Vault:x"))
        assertEquals("home_wi_fi", Placeholders.idFor("Home Wi-Fi!"))
    }
}
