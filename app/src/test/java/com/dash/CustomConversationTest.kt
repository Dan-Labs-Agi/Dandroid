package com.dash

import com.dash.control.CustomApi
import com.dash.control.CustomConversation
import com.dash.control.CustomEndpoint
import com.dash.control.LiveError
import com.dash.control.Orchestrator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomConversationTest {
    private fun endpoint(
        base: String = "https://gateway.example/v1",
        model: String = "test-model",
        api: CustomApi = CustomApi.OPENAI,
        key: String = "",
    ) = CustomEndpoint(api, base, model, key)

    @Test fun historyKeepsSixRecentTurnsInOrderAndSnapshotsDoNotChange() = runBlocking {
        val endpoint = endpoint()
        val requests = mutableListOf<JSONObject>()
        val conversation = CustomConversation { _, _, input ->
            requests += JSONObject(input)
            "Reply ${requests.size}"
        }
        repeat(7) { conversation.ask(endpoint, "Question ${it + 1}") }
        val snapshot = conversation.transcript(endpoint)
        conversation.ask(endpoint, "Question 8\"\nStill the same message")

        assertEquals((2..7).map { CustomConversation.Turn("Question $it", "Reply $it") }, snapshot)
        assertEquals((3..7).map { "Question $it" } + "Question 8\"\nStill the same message",
            conversation.transcript(endpoint).map { it.user })
        assertEquals("Question 8\"\nStill the same message", requests.last().getString("user_message"))
        val history = requests.last().getJSONArray("history")
        assertEquals(snapshot, (0 until history.length()).map {
            val turn = history.getJSONObject(it)
            CustomConversation.Turn(turn.getString("user"), turn.getString("reply"))
        })
    }

    @Test fun characterBudgetEvictsWholeOldTurns() = runBlocking {
        val endpoint = endpoint()
        val conversation = CustomConversation { _, _, _ -> "r".repeat(5_000) }
        conversation.ask(endpoint, "A".repeat(2_000))
        val latest = "B".repeat(2_000)
        conversation.ask(endpoint, latest)
        assertEquals(listOf(CustomConversation.Turn(latest, "r".repeat(5_000))), conversation.transcript(endpoint))
    }

    @Test fun equivalentUrlsShareHistoryButApiBaseAndModelSwitchesDoNot() = runBlocking {
        val original = endpoint()
        val equivalent = endpoint("HTTPS://GATEWAY.EXAMPLE:443/v1/chat/completions/", " test-model ")
        val requests = mutableListOf<JSONObject>()
        val conversation = CustomConversation { _, _, input -> requests += JSONObject(input); "Reply" }
        conversation.ask(original, "Initial conversation")
        conversation.ask(equivalent, "Same route follow-up")
        assertEquals("Initial conversation", requests.last().getJSONArray("history").getJSONObject(0).getString("user"))

        val different = listOf(
            endpoint(api = CustomApi.ANTHROPIC),
            endpoint(base = "https://gateway.example/other"),
            endpoint(model = "other-model"),
        )
        for (other in different) {
            assertTrue(conversation.transcript(other).isEmpty())
            conversation.ask(other, "Different route")
            assertEquals(0, requests.last().getJSONArray("history").length())
            assertTrue(conversation.transcript(original).isEmpty())
            conversation.ask(original, "Returning to original route")
            assertEquals(0, requests.last().getJSONArray("history").length())
        }
    }

    @Test fun clearingOrSwitchingDiscardsAnInFlightReplyEvenAfterReturningToItsRoute() = runBlocking {
        val endpoint = endpoint()
        val other = endpoint(model = "other-model")
        for (clear in listOf(true, false)) {
            val release = CompletableDeferred<Unit>()
            val conversation = CustomConversation { _, _, input ->
                if (JSONObject(input).getString("user_message") == "Stale request") {
                    release.await()
                    "Stale reply"
                } else "Current reply"
            }
            conversation.ask(endpoint, "Old history")
            val old = async(start = CoroutineStart.UNDISPATCHED) { conversation.ask(endpoint, "Stale request") }
            if (clear) conversation.clear() else conversation.ask(other, "Other route")
            assertTrue(conversation.transcript(endpoint).isEmpty())
            assertEquals("Current reply", conversation.ask(endpoint, "Current request"))
            release.complete(Unit)
            assertTrue(runCatching { old.await() }.exceptionOrNull() is CancellationException)
            assertEquals(listOf(CustomConversation.Turn("Current request", "Current reply")), conversation.transcript(endpoint))
        }
    }

    @Test fun lateTaskSummariesAndSensitiveResultsDoNotRepopulateMemory() {
        val endpoint = endpoint()
        val conversation = CustomConversation { _, _, _ -> error("Task memory should not call the model") }
        val stale = conversation.taskMemory(endpoint)
        conversation.clear()
        val current = conversation.taskMemory(endpoint)
        stale("Open settings", "Old task succeeded")
        current("Open settings", "Open network settings succeeded")
        current("Show network info", "password: example-pass")
        assertEquals(listOf(CustomConversation.Turn("Open settings", "Open network settings succeeded")),
            conversation.transcript(endpoint))
    }

    @Test fun draftCanLeaveRecipientEmptyOrUseAnAddressTheUserActuallySupplied() = runBlocking {
        val address = "Morgan+project@example.org"
        val outputs = ArrayDeque(listOf(draftJson(""), "Thanks, I have the address.", draftJson(address)))
        val conversation = CustomConversation { _, _, _ -> outputs.removeFirst() }
        val endpoint = endpoint()
        val unknown = conversation.draft(endpoint, "Write a follow-up to Morgan")
        assertEquals(CustomConversation.Draft("", "Project follow-up", "Hi Morgan, any updates?"), unknown)
        conversation.ask(endpoint, "Morgan's address is $address.")
        assertEquals(address, conversation.draft(endpoint, "Write that follow-up again").recipient)
        assertTrue(conversation.transcript(endpoint).last().reply.startsWith("Email draft (not sent)\nTo: $address\n"))
    }

    @Test fun draftsRejectInventedAssistantOnlyPartialAndMultipleRecipients() {
        val endpoint = endpoint()
        val outputs = ArrayDeque(listOf(
            "For example, suggested@example.org.",
            draftJson("invented@example.org"),
            draftJson("suggested@example.org"),
            draftJson("partial@example.org"),
            draftJson("one@example.org, two@example.org"),
        ))
        val conversation = CustomConversation { _, _, _ -> outputs.removeFirst() }
        runBlocking { conversation.ask(endpoint, "Give me an example of an address") }
        listOf(
            "Draft the follow-up",
            "Draft the follow-up",
            "Draft an email to partial@example.org.other",
            "Draft one email to one@example.org and two@example.org",
        ).forEach { message ->
            assertThrows(LiveError::class.java) { runBlocking { conversation.draft(endpoint, message) } }
        }
        assertEquals(listOf(CustomConversation.Turn("Give me an example of an address", "For example, suggested@example.org.")),
            conversation.transcript(endpoint))
    }

    @Test fun draftRejectsNonStringDuplicateUnsafeOrTrailingFields() {
        val endpoint = endpoint()
        val good = draftJson("")
        val outputs = listOf(
            """{"recipient":"","subject":1,"body":"Text"}""",
            """{"recipient":"","subject":"Subject","body":"Hidden","body":"Text"}""",
            """{"recipient":"","subject":"Subject","body":"Text","action":"send"}""",
            "$good $good",
            draftJson("", subject = "Project\nBcc: sneak@example.org"),
            draftJson("", body = "The password is hidden-password"),
        )
        outputs.forEach { output ->
            val conversation = CustomConversation { _, _, _ -> output }
            assertThrows(LiveError::class.java) { runBlocking { conversation.draft(endpoint, "Draft a follow-up") } }
            assertTrue(conversation.transcript(endpoint).isEmpty())
        }
    }

    @Test fun rawCredentialsNeverReachProviderOrConversationHistory() {
        val credential = "fixture-opaque-credential"
        val endpoint = endpoint(key = credential)
        val blocked = CustomConversation { _, _, _ -> throw AssertionError("Sensitive input reached the provider") }
        for (message in listOf("Consider $credential", "Consider sk-or-v1-abcdefghijklmnop")) {
            assertThrows(LiveError::class.java) { runBlocking { blocked.ask(endpoint, message) } }
            assertThrows(LiveError::class.java) { runBlocking { blocked.draft(endpoint, message) } }
        }
        val reply = CustomConversation { _, _, _ -> credential }
        assertThrows(LiveError::class.java) { runBlocking { reply.ask(endpoint, "What is next?") } }
        assertTrue(reply.transcript(endpoint).isEmpty())
        val draft = CustomConversation { _, _, _ -> draftJson("", body = "Value: $credential") }
        assertThrows(LiveError::class.java) { runBlocking { draft.draft(endpoint, "Draft a follow-up") } }
        assertTrue(draft.transcript(endpoint).isEmpty())
    }

    @Test fun aFactOutlivesTheProcessIsRecalledTypedAndSpokenAndForgottenForGood() = runBlocking {
        val folder = java.nio.file.Files.createTempDirectory("memory").toFile()
        val sent = mutableListOf<JSONObject>()
        /** What a new process starts with: nothing but the files. */
        fun restarted() = CustomConversation { _, _, input -> sent += JSONObject(input); "Noted." }.apply { store = java.io.File(folder, "memory.jsonl") }
        fun onDisk() = folder.listFiles()!!.joinToString { it.readText() }
        fun seen() = sent.last().optJSONArray("facts")?.toString().orEmpty()
        val endpoint = endpoint()
        try {
            val said = "Remember I pay with super.money"
            restarted().run {
                taskMemory(endpoint)(said, "I will remember.")
                memory(endpoint)!!.remember("payment app", "super.money", said)
                // Secrets are kept neither as a fact nor as a request.
                memory(endpoint)!!.remember("wifi password", "hunter2")
                memory(endpoint)!!.remember("locker", "48213")
                taskMemory(endpoint)("My wifi password is hunter2", "Noted.")
            }
            assertTrue("super.money" in onDisk())
            assertFalse("hunter2" in onDisk() || "48213" in onDisk())

            val later = restarted()
            assertEquals(listOf(said), later.recall(endpoint, "Which app do I pay with?").map { it.user })
            for (spoken in listOf(true, false)) {
                Orchestrator.decide("Which app do I pay with?", emptyList(), later.memory(endpoint)!!, spoken) { _, input ->
                    sent += JSONObject(input); """{"kind":"answer","say":"super.money"}""" }
                assertTrue("spoken=$spoken", "super.money" in seen())
            }
            // The typed chat knows them too.
            later.ask(endpoint, "Which app do I pay with?")
            assertTrue("super.money" in seen())

            val memory = later.memory(endpoint)!!
            later.forget(memory.forget(memory.facts().map { it.id }))
            assertFalse("super.money" in onDisk())
            restarted().ask(endpoint, "Which app do I pay with?")
            assertFalse("super.money" in sent.last().toString())
        } finally { folder.deleteRecursively() }
    }

    private fun draftJson(recipient: String, subject: String = "Project follow-up", body: String = "Hi Morgan, any updates?") =
        JSONObject().put("recipient", recipient).put("subject", subject).put("body", body).toString()
}
