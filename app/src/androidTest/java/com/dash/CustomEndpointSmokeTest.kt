package com.dash

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dash.control.CustomApi
import com.dash.control.CustomConversation
import com.dash.control.CustomEndpoint
import com.dash.control.CustomTask
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in integration check over the Android network stack; sends only fixed synthetic data. */
@RunWith(AndroidJUnit4::class)
class CustomEndpointSmokeTest {
    @Test fun realEndpointFromDebugAppSupportsActionsRecallAndDrafts() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val base = args.getString("dashSmokeBase")
        val model = args.getString("dashSmokeModel")
        assumeNotNull(base, model)
        val endpoint = CustomEndpoint(CustomApi.OPENAI, checkNotNull(base), checkNotNull(model), "")
        val chat = CustomConversation()
        withTimeout(75_000) {
            CustomTask.probe(endpoint)
            val first = "Remember Morgan at morgan@example.org for the cedar launch review."
            assertTrue(chat.ask(endpoint, first).isNotBlank())
            val followUp = chat.ask(endpoint, "Who was the launch review with? Give only the first name.")
            assertTrue(followUp.contains("Morgan", ignoreCase = true))
            val draft = chat.draft(endpoint, "Draft a short email to that person asking for a review time. Do not send it.")
            assertEquals("morgan@example.org", draft.recipient)
            assertTrue(draft.body.isNotBlank())
            assertEquals(first, chat.transcript(endpoint).first().user)
        }
    }
}
