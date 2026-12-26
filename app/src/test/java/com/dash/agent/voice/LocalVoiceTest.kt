package com.dash.agent.voice

import com.dash.agent.safety.SecretPatterns
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVoiceTest {
    @Test fun onlyMissingModelsThePhoneCanHearAreFetched() {
        assertEquals(listOf("hi-IN", "kn-IN"), LocalVoice.toFetch(listOf("en-IN"), listOf("en-IN", "kn-IN", "hi-IN", "fr-FR")))
        assertEquals(emptyList<String>(), LocalVoice.toFetch(listOf("en-US"), listOf("en-US")))
    }

    @Test fun aReplyIsSpokenInTheVoiceOfItsScript() {
        assertEquals("kn-IN", LocalVoice.replyLocale("ಆಯಿತು।").toLanguageTag())
        assertEquals("hi-IN", LocalVoice.replyLocale("हो गया").toLanguageTag())
        assertEquals("en-IN", LocalVoice.replyLocale("Done").toLanguageTag())
    }

    @Test fun aPinSaidInHindiOrKannadaIsASecretAndAPostcodeIsNot() {
        assertTrue(SecretPatterns.containsSecret("मेरा पिन 4821 है"))
        assertTrue(SecretPatterns.containsSecret("ನನ್ನ ಪಿನ್ 4821"))
        assertTrue(SecretPatterns.shownOnScreen("ಒಟಿಪಿ: 482193"))
        assertFalse(SecretPatterns.containsSecret("पिन कोड 560001 पर भेजो"))
    }

    @Test fun sessionsListenInIndianEnglishOnlyWhenItIsInstalled() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("en-IN", LocalVoice.sessionLocale(listOf("en-US", "en-IN")).toLanguageTag())
            assertEquals("en-US", LocalVoice.sessionLocale(listOf("en-US", "hi-IN")).toLanguageTag())
            assertEquals("en-US", LocalVoice.sessionLocale(emptyList()).toLanguageTag())
            assertEquals("hi-IN", LocalVoice.sessionLocale(listOf("en-IN", "hi-IN"), Locale.forLanguageTag("hi-IN")).toLanguageTag())
        } finally {
            Locale.setDefault(before)
        }
    }
}
