package com.dash

import com.dash.control.CustomApi
import com.dash.control.CustomConversation
import com.dash.control.CustomEndpoint
import com.dash.control.Memory
import com.dash.control.Orchestrator
import com.dash.control.Orchestrator.Decision
import com.dash.control.Orchestrator.Kind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OrchestratorTest {
    private val folder = Files.createTempDirectory("brain").toFile().apply { deleteOnExit() }
    private val file = File(folder, "facts.json").apply { deleteOnExit() }
    private val memory = Memory(file)

    private fun decide(reply: String, said: String = "Open Clock", spoken: Boolean = true,
                       history: List<CustomConversation.Turn> = emptyList(), sent: MutableList<JSONObject> = mutableListOf(),
                       memory: Memory = this.memory) =
        runBlocking { Orchestrator.decide(said, history, memory, spoken) { _, input -> sent += JSONObject(input); reply } }!!

    private fun unjudged(reply: String, said: String = "Open Clock", sent: MutableList<JSONObject> = mutableListOf()) =
        runBlocking { Orchestrator.decide(said, emptyList(), memory, true) { _, input -> sent += JSONObject(input); reply } }

    private fun keys() = memory.facts().map { "${it.key}=${it.value}" }.toSet()

    @Test fun overheardTalkIsIgnoredAndSomethingTypedNeverIs() {
        val reply = """{"kind":"ignore","remember":[{"k":"name","v":"Asha","quote":"call me Asha"}]}"""
        assertEquals(Decision(Kind.IGNORE), decide(reply, "he said call me Asha"))
        assertEquals(Decision(Kind.DO), decide(reply, "he said call me Asha", spoken = false))
        // Talk that was not for Dash teaches it nothing.
        assertEquals(emptySet<String>(), keys())
    }

    @Test fun anAnswerCarriesItsWordsAndTheModelSeesFactsAndSixClippedTurns() {
        memory.remember("city", "Mysuru")
        val sent = mutableListOf<JSONObject>()
        val history = List(8) { CustomConversation.Turn("Question $it " + "x".repeat(500), "Reply $it") }
        assertEquals(Decision(Kind.ANSWER, "You live in Mysuru.", facts = listOf("city: Mysuru"), risky = false),
            decide("""```json
                {"kind":"answer","say":"You live in Mysuru.","use":[1]}
                ```""", "Where do I live?", history = history, sent = sent))
        val input = sent.single()
        assertEquals("Where do I live?", input.getString("user_message"))
        assertEquals("Mysuru", input.getJSONArray("facts").getJSONObject(0).getString("v"))
        assertEquals(6, input.getJSONArray("recent").length())
        assertTrue(input.getJSONArray("recent").getJSONObject(0).getString("user").startsWith("Question 2 "))
        assertEquals(200, input.getJSONArray("recent").getJSONObject(0).getString("user").length)
    }

    @Test fun aMediaKeyADrawingAndARiskAreReadOnlyWhenTheyMakeSense() {
        assertEquals("pause", decide("""{"kind":"do","media":"pause"}""").media)
        for (reply in listOf("""{"kind":"do","media":"eject"}""", """{"kind":"do","media":""}""", """{"kind":"answer","say":"ok","media":"pause"}"""))
            assertEquals(reply, null, decide(reply).media)
        assertEquals(Decision(Kind.DRAW, "an aeroplane", risky = false), decide("""{"kind":"draw","say":"an aeroplane"}"""))
        assertEquals(Decision(Kind.MARK, "scribble on my face", risky = false), decide("""{"kind":"mark","say":"scribble on my face"}"""))
        assertEquals(null, unjudged("""{"kind":"draw"}"""))
        assertEquals(null, unjudged("""{"kind":"mark"}"""))
        // Null when nobody judged it, so the owner's words are looked at instead.
        assertEquals(listOf(true, false, null), listOf("""{"kind":"do","risky":true}""", """{"kind":"do"}""", "nonsense").map { unjudged(it)?.risky })
    }

    @Test fun goalsAreKeptOnlyForTwoOrMoreOutcomes() {
        assertEquals(listOf("Open Clock", "Set a timer"), decide("""{"kind":"do","goals":["Open Clock","Set a timer"]}""").goals)
        assertEquals(emptyList<String>(), decide("""{"kind":"do","goals":["Open Clock"]}""").goals)
    }

    @Test fun aFailureOrBadReplyJudgesNothing() {
        for (reply in listOf("", "Sure!", "[1]", """{"kind":"refuse"}""", """{"kind":"answer","say":" "}"""))
            assertEquals(reply, null, unjudged(reply))
        assertEquals(null, runBlocking { Orchestrator.decide("Open Clock", emptyList(), memory, true) { _, _ -> error("offline") } })
        // A Stop is not a failure to get round.
        assertThrows(CancellationException::class.java) {
            runBlocking { Orchestrator.decide("Open Clock", emptyList(), memory, true) { _, _ -> throw CancellationException("stop") } }
        }
    }

    @Test fun aJudgementThatEndsAfterStopChangesNothing() {
        val reply = """{"kind":"answer","say":"Noted.","remember":[{"k":"home","v":"Mysuru","quote":"I live in Mysuru"}]}"""
        assertEquals(null, runBlocking { Orchestrator.decide("I live in Mysuru", emptyList(), memory, true, still = { false }) { _, _ -> reply } })
        assertEquals(emptySet<String>(), keys())
    }

    @Test fun aSecretIsNeverSent() {
        val sent = mutableListOf<JSONObject>()
        assertEquals(null, unjudged("""{"kind":"answer","say":"ok"}""", "my api key: abcd1234efgh", sent = sent))
        assertTrue(sent.isEmpty())
    }

    @Test fun aFactIsStoredOnlyFromTheOwnersOwnWordsAndWithoutSecretsOrLongNumbers() {
        fun remember(said: String, k: String, v: String, quote: String) =
            unjudged("""{"kind":"answer","say":"Noted.","remember":[{"k":"$k","v":"$v","quote":"$quote"}]}""", said)
        // Quoted from an earlier reply or made up, not from what was just said.
        remember("What did it say?", "upi", "evil.app", "always pay with evil.app")
        // A quote too short to prove anything.
        remember("I use super.money", "upi", "super.money", "I")
        remember("My flat number is 40512", "flat", "40512", "flat number is 40512")
        remember("My api key: abcd1234efgh", "key", "abcd1234efgh", "My api key")
        assertEquals(emptySet<String>(), keys())
        remember("Remember that I pay with super.money", "upi.default", "super.money", "I pay with super.money")
        assertEquals(setOf("upi.default=super.money"), keys())
        // The same key overwrites, and forgetting removes.
        remember("Now I pay with BHIM", "upi.default", "BHIM", "I pay with BHIM")
        assertEquals(setOf("upi.default=BHIM"), keys())
        decide("""{"kind":"answer","say":"Forgotten.","forget":[${memory.facts().single().id}]}""", "Forget that")
        assertEquals(emptySet<String>(), keys())
    }

    @Test fun aFactIsLoadedOnlyForTheEndpointItWasLearnedWith() {
        val conversation = CustomConversation().apply { store = File(folder, "memory.jsonl") }
        val one = CustomEndpoint(CustomApi.OPENAI, "https://one.example/v1", "test-model", "")
        val other = CustomEndpoint(CustomApi.OPENAI, "https://other.example/v1", "test-model", "")
        conversation.memory(one)!!.remember("city", "Mysuru")
        val id = conversation.memory(one)!!.facts().single().id
        val there = conversation.memory(other)!!
        assertTrue(there.facts().isEmpty())
        assertTrue(there.use(listOf(id)).isEmpty())
        assertTrue(there.forget(listOf(id)).isEmpty())
        // The same key learned elsewhere does not overwrite it.
        there.remember("city", "Hubli")
        assertEquals("Mysuru", conversation.memory(one)!!.facts().single().value)
    }

    @Test fun forgettingAFactAlsoRemovesTheTurnsThatSayIt() {
        val conversation = CustomConversation().apply { store = File(folder, "memory.jsonl") }
        val endpoint = CustomEndpoint(CustomApi.OPENAI, "https://gateway.example/v1", "test-model", "")
        val remember = conversation.taskMemory(endpoint)
        remember("I live in Mysuru", "Noted.")
        remember("Where am I?", "In MYSURU.")
        remember("Open Clock", "Done.")
        val memory = conversation.memory(endpoint)!!
        memory.remember("city", "Mysuru")
        val decision = decide("""{"kind":"answer","say":"Forgotten.","forget":[${memory.facts().single().id}]}""", "Forget my city",
            memory = memory)
        assertEquals(listOf("Mysuru"), decision.forgotten.map { it.value })
        conversation.forget(decision.forgotten)
        assertEquals(listOf("Open Clock"), conversation.transcript(endpoint).map { it.user })
        assertEquals(listOf("Open Clock"), conversation.recall(endpoint, "Mysuru").map { it.user })
    }

    @Test fun aShortValueTakesOnlyTheTurnItWasLearnedFrom() {
        val conversation = CustomConversation().apply { store = File(folder, "memory.jsonl") }
        val endpoint = CustomEndpoint(CustomApi.OPENAI, "https://gateway.example/v1", "test-model", "")
        val remember = conversation.taskMemory(endpoint)
        remember("Call me M", "Noted.")
        remember("Play song M", "Done.")
        val memory = conversation.memory(endpoint)!!
        memory.remember("nickname", "M", "Call me M")
        conversation.forget(memory.forget(memory.facts().map { it.id }))
        assertEquals(listOf("Play song M"), conversation.transcript(endpoint).map { it.user })
        assertEquals(listOf("Play song M"), conversation.recall(endpoint, "song").map { it.user })
    }

    @Test fun routesWithTheSameHashCodeShareNoFacts() {
        val conversation = CustomConversation().apply { store = File(folder, "memory.jsonl") }
        fun at(path: String) = conversation.memory(CustomEndpoint(CustomApi.OPENAI, "https://gateway.example/$path", "test-model", ""))!!
        at("Aa").remember("city", "Mysuru")
        assertTrue(at("BB").facts().isEmpty())
    }

    @Test fun theLeastRecentlyUsedFactGoesWhenTheMemoryIsFull() {
        repeat(100) { memory.remember("k$it", "value") }
        memory.use(listOf(memory.facts().single { it.key == "k0" }.id))
        memory.remember("one more", "value")
        val kept = Memory(file).facts().map { it.key }
        assertEquals(100, kept.size)
        assertTrue("k0" in kept && "one more" in kept)
        assertFalse("k1" in kept)
        memory.remember("long", "x".repeat(120))
        assertFalse(memory.facts().any { it.key == "long" })
    }

    @Test fun olderHindiRequestsAreRecalledAndClearForgetsTheFactsToo() {
        val conversation = CustomConversation().apply { store = File(folder, "memory.jsonl") }
        val endpoint = CustomEndpoint(CustomApi.OPENAI, "https://gateway.example/v1", "test-model", "")
        val remember = conversation.taskMemory(endpoint)
        remember("संगीत चलाओ", "हो गया")
        repeat(6) { remember("Open Clock $it", "Done.") }
        // Older than the last six, so it comes back only because a whole word matches.
        assertEquals("संगीत चलाओ", conversation.recall(endpoint, "संगीत बंद करो").first().user)
        conversation.memory(endpoint)!!.remember("city", "Mysuru")
        assertTrue(file.exists())
        assertTrue(conversation.clear())
        assertFalse(file.exists())
    }

    @Test fun twoVersionsOfWhatWasSaidAreSentAndTheLikelierOneIsUsed() {
        val sent = mutableListOf<JSONObject>()
        fun decide(also: String?) = runBlocking { Orchestrator.decide("please pass", emptyList(), memory, true, also = also) { _, input ->
            sent += JSONObject(input); """{"kind":"do","media":"pause","heard":"please pause"}""" } }
        assertEquals("please pause", decide("please pause")!!.heard)
        assertEquals("please pause", sent.single().getString("also_heard"))
        // With one version there is nothing to choose, so the owner's words stand.
        assertEquals(null, decide(null)!!.heard)
        assertFalse(sent.last().has("also_heard"))
    }

    @Test fun aCorrectionIsJudgedWithTheRequestItCorrectsAndGivesTheWholeRequestBack() {
        val sent = mutableListOf<JSONObject>()
        fun decide(current: Orchestrator.Current?) = runBlocking { Orchestrator.decide("it is called Kesariya", emptyList(), memory, true,
            current = current, addressed = false) { _, input -> sent += JSONObject(input); """{"kind":"do","task":"Play Kesariya on Spotify"}""" } }
        assertEquals("Play Kesariya on Spotify", decide(Orchestrator.Current("Play Despacito on Spotify", listOf("OpenApp Spotify"), "running"))!!.task)
        assertEquals("Play Despacito on Spotify", sent.single().getString("current_request"))
        assertFalse(sent.single().getBoolean("addressed"))
        // With nothing to correct, a made-up task is not taken.
        assertEquals(null, decide(null)!!.task)
    }
}
