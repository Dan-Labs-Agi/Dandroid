package com.dash.agent

import com.dash.agent.CommandRouter.Command
import com.dash.agent.safety.BrainContract
import com.dash.agent.safety.CloudGate
import com.dash.agent.safety.CloudGate.Route
import com.dash.agent.safety.CloudGate.Sensitivity
import com.dash.agent.safety.ScreenInfo
import com.dash.agent.safety.SecretPatterns
import com.dash.agent.vault.Placeholders
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GuardsTest {
    // --- P2: system commands ---
    @Test fun commandsMatchOnlyExactPhrases() {
        assertEquals(Command.LOCK, CommandRouter.match("Lock my phone"))
        assertEquals(Command.LOCK, CommandRouter.match("please lock the phone!"))
        assertEquals(Command.LOCK, CommandRouter.match("phone lock kar do"))
        assertEquals(Command.HOME, CommandRouter.match("go home"))
        assertEquals(Command.VOLUME_UP, CommandRouter.match("can you turn the volume up"))
        assertEquals(Command.VOLUME_DOWN, CommandRouter.match("awaaz kam karo"))
        for (miss in listOf("unlock my phone", "lock icon", "open the lock screen settings", "turn on Wi-Fi",
            "go home and open WhatsApp", "lock the door in the smart home app", ""))
            assertNull(miss, CommandRouter.match(miss))
    }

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

    // --- P5 / I10: cloud routing fails closed ---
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
        assertEquals(Sensitivity.SENSITIVE, CloudGate.judge(10_000, 9_000) { plain })
        assertEquals("A busy screen may take a while", Sensitivity.NOT_SENSITIVE, CloudGate.judge(10_000, null) { delay(300); plain })
    }

    @Test fun routeFailsClosed() = runBlocking {
        val plain = ScreenInfo("com.android.settings", listOf("Wi-Fi"))
        assertEquals(Route.CLOUD_OK, CloudGate.route(10_000, null) { plain })
        assertEquals(Route.LOCAL_ONLY, CloudGate.route(10_000, null) { error("tree gone") })
        assertEquals(Route.LOCAL_ONLY, CloudGate.route(10_000, null) { delay(1_000); plain })
        assertEquals(Route.LOCAL_ONLY, CloudGate.route(10_000, 9_000) { plain }) // just after a vault fill
        assertEquals(Route.CLOUD_OK, CloudGate.route(20_000, 9_000) { plain })
    }

    @Test fun redactionReplacesSensitiveSteps() =
        assertEquals(listOf("Open Settings", CloudGate.SENSITIVE_STEP),
            CloudGate.redact(listOf("Open Settings", "Typed the OTP 482193"), setOf(1)))

    // --- P8: spoken secrets never reach the cloud ---
    @Test fun transcriptsWithSecretsAreHeldBack() {
        assertFalse(CloudGate.allowText("my bank PIN is 4821"))
        assertFalse(CloudGate.allowText("what's the upi pin"))
        assertFalse(CloudGate.allowText("type S3NT1NEL-9917 there", listOf("S3NT1NEL-9917")))
        assertTrue(CloudGate.allowText("what's the weather in Pune"))
    }

    // --- P7: planner contract ---
    @Test fun plannerResponsesAreSchemaChecked() {
        val ok = BrainContract.validate("""{"status":"CONTINUE","instruction":"Tap Wi-Fi","risky":false}""")
        assertEquals(BrainContract.Next(BrainContract.Status.CONTINUE, "Tap Wi-Fi", false, null), ok)
        val blocked = BrainContract.Status.BLOCKED
        assertEquals(blocked, BrainContract.validate("not json").status)
        assertEquals(blocked, BrainContract.validate("""{"status":"CONTINUE"}""").status)
        assertEquals(blocked, BrainContract.validate("""{"status":"CONTINUE","instruction":"x","coordinate":[1,2]}""").status)
        assertEquals(blocked, BrainContract.validate("""{"status":"CONTINUE","instruction":"${"a".repeat(201)}"}""").status)
        assertEquals(blocked, BrainContract.validate("""{"status":"CONTINUE","instruction":"x","risky":"no"}""").status)
        assertEquals(BrainContract.Status.DONE, BrainContract.validate("""{"status":"DONE","answer":"It is on"}""").status)
    }

    // --- P9: placeholders ---
    @Test fun placeholders() {
        assertEquals("wifi_home", Placeholders.whole(" {{vault:wifi_home}} "))
        assertNull(Placeholders.whole("{{vault:wifi_home}} and more"))
        assertNull(Placeholders.whole("{{vault:Wifi}}"))
        assertTrue(Placeholders.mentions("{{ Vault:x"))
        assertEquals("home_wi_fi", Placeholders.idFor("Home Wi-Fi!"))
        val hint = Placeholders.hint(listOf("wifi_home" to "Home Wi-Fi"))
        assertTrue("{{vault:wifi_home}}: Home Wi-Fi" in hint)
        assertEquals("", Placeholders.hint(emptyList()))
    }
}
