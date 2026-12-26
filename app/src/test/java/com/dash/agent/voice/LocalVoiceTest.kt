package com.dash.agent.voice

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalVoiceTest {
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
