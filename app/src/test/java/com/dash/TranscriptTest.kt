package com.dash

import com.dash.control.Transcript
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TranscriptTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun secretsDigitRunsAndTypedTextAreNeverWritten() {
        val transcript = Transcript(folder.root)
        transcript.add("request", "text" to "call 98765 43210")
        transcript.add("request", "text" to "the key is sk-abcdefghijklmnop")
        transcript.reply("""{"action":"type","text":"meet me at the gate"}""")
        val written = File(folder.root, "session.jsonl").readText()
        assertTrue("call ####" in written)
        assertTrue("[withheld]" in written)
        assertTrue("(19 chars)" in written)
        for (secret in listOf("43210", "sk-abc", "the gate")) assertFalse(secret, secret in written)
    }

    @Test fun theEndpointKeyIsNeverWrittenWhateverItLooksLike() {
        val transcript = Transcript(folder.root) { "plainpass" in it }
        for (event in listOf("heard", "partial", "interrupt", "request")) transcript.add(event, "text" to "use plainpass now")
        transcript.reply("""{"action":"finish","success":true,"message":"plainpass"}""")
        assertFalse("plainpass" in File(folder.root, "session.jsonl").readText())
    }

    @Test fun aFailedWriteStaysInside() {
        // A directory where the file should be: every write fails.
        folder.newFolder("session.jsonl")
        Transcript(folder.root).add("request", "text" to "open Clock")
    }
}
