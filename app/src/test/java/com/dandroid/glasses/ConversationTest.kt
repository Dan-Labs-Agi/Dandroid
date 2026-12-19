package com.dandroid.glasses

import org.junit.Assert.*
import org.junit.Test

class ConversationTest {
    private val audible = ShortArray(320) { 1_000 }

    @Test fun rapidRestartDrainsTheOldOffAndWaitsForItsMatchingOn() {
        val gate = DuplexGate()
        assertFalse(gate.gateOn(0, packets = 0)) // Initial connection, no Talk yet.
        assertTrue(gate.begin(1, packets = 0))
        assertTrue(gate.audio(packets = 1))
        assertTrue(gate.end()) // End A, before its off reply.
        assertFalse(gate.begin(2, packets = 1))
        assertFalse(gate.audio(packets = 2))
        assertFalse(gate.gateOn(3, packets = 2)) // Duplicate initial on.
        gate.gateOff()
        gate.gateOff()
        assertFalse(gate.authorized(4))
        assertFalse(gate.audio(packets = 3))

        assertTrue(gate.gateOn(5, packets = 3)) // Only now request B's off.
        assertFalse(gate.gateOn(6, packets = 3))
        gate.gateOff()
        assertFalse(gate.authorized(7))
        assertFalse(gate.audio(packets = 3)) // Not a new decoded packet.
        assertTrue(gate.audio(packets = 4))
        assertTrue(gate.authorized(8))
        assertTrue(gate.end())
        assertFalse(gate.authorized(9))
    }

    @Test fun delayedInitialOnAndRepeatedCancellationCannotSkipTheBarrier() {
        val gate = DuplexGate()
        assertFalse(gate.begin(0, packets = 0))
        assertFalse(gate.audio(packets = 1))
        gate.gateOff()
        assertFalse(gate.end()) // Don't enqueue another on behind the initial one.
        assertFalse(gate.begin(1, packets = 1))
        assertTrue(gate.gateOn(2, packets = 1))
        assertTrue(gate.end())
        repeat(3) {
            assertFalse(gate.begin(3, packets = 1))
            assertFalse(gate.end())
        }
        gate.gateOff()
        assertFalse(gate.gateOn(4, packets = 1))
        assertTrue(gate.begin(5, packets = 1))
        assertTrue(gate.audio(packets = 2))
        assertFalse(gate.authorized(6))
        gate.gateOff()
        assertTrue(gate.authorized(7))
    }

    @Test fun missingRepliesFailClosedEvenIfTheTimerRunsLateAndReconnectClearsTheDebt() {
        val gate = DuplexGate()
        assertFalse(gate.begin(0, packets = 0))
        assertFalse(gate.gateOn(DuplexGate.TIMEOUT_MS, packets = 0))
        assertFalse(gate.end())
        assertTrue(gate.begin(4_000, packets = 0))
        assertTrue(gate.audio(packets = 1))
        assertFalse(gate.authorized(4_000 + DuplexGate.TIMEOUT_MS))
        gate.gateOff() // Arrives before the delayed timeout callback, but too late to open.
        assertFalse(gate.authorized(4_000 + DuplexGate.TIMEOUT_MS))
        assertTrue(gate.end())
        assertFalse(gate.begin(8_000, packets = 1))
        assertFalse(gate.audio(packets = 2))
        assertFalse(gate.authorized(8_000 + DuplexGate.TIMEOUT_MS))
        gate.reset()
        assertFalse(gate.gateOn(12_000, packets = 0))
        assertTrue(gate.begin(12_001, packets = 0))
        assertTrue(gate.end()) // Disconnect while an old off is still outstanding.
        gate.reset()
        assertFalse(gate.begin(12_002, packets = 0))
        assertTrue(gate.gateOn(12_003, packets = 0))
        gate.gateOff()
        assertTrue(gate.audio(packets = 1))
        assertTrue(gate.authorized(12_004))
    }

    @Test fun wakeAndHardwareTalkStayLocalUntilThePhoneIsOnlineAndFree() {
        val state = Conversation()
        state.connected()
        state.enableWake(true)

        fun assertBlocked(now: Long, offlineSelected: Boolean, phoneBusy: Boolean) {
            assertFalse(state.beginIfAllowed(now, keyword = true, offlineSelected, phoneBusy))
            assertTrue(state.standby)
            state.buttonDown(now + 10)
            assertEquals(Conversation.Button.TALK, state.buttonUp(now + 110))
            assertFalse(state.beginIfAllowed(now + 110, keyword = false, offlineSelected, phoneBusy))
            assertFalse(state.ready(now + 120, "gpt-realtime"))
            assertTrue(state.standby)
        }

        assertBlocked(0, offlineSelected = true, phoneBusy = false)
        assertBlocked(200, offlineSelected = true, phoneBusy = true)
        // Returning online must not bypass an open task, recording, vault or consent prompt.
        assertBlocked(400, offlineSelected = false, phoneBusy = true)

        assertTrue(state.beginIfAllowed(600, keyword = true, offlineSelected = false, phoneBusy = false))
        assertTrue(state.ready(700, "gpt-realtime"))
        state.sleep()
        state.buttonDown(800)
        assertEquals(Conversation.Button.TALK, state.buttonUp(900))
        assertTrue(state.beginIfAllowed(900, keyword = false, offlineSelected = false, phoneBusy = false))
        assertTrue(state.ready(1_000, "gpt-realtime"))
    }

    @Test fun normalWakeBuffersOnlyPostWakeAudioAndNeedsBothConfirmations() {
        val state = Conversation()
        val gate = DuplexGate()
        state.connected()
        state.enableWake(true)
        assertFalse(gate.gateOn(0, packets = 0))
        assertFalse(gate.audio(packets = 20))
        assertTrue(state.begin(100, keyword = true))
        assertTrue(gate.begin(100, packets = 20))
        assertTrue(gate.audio(packets = 21))
        assertFalse(gate.authorized(101))
        gate.gateOff()
        assertTrue(gate.authorized(102))
        assertTrue(state.ready(200, "gpt-realtime"))
        state.sleep()
        assertTrue(gate.end())
        assertTrue(state.standby)
        assertFalse(gate.gateOn(201, packets = 21))
        assertFalse(gate.audio(packets = 22))
    }

    @Test fun tenThousandWakeSleepAndReconnectCycles() {
        val state = Conversation()
        repeat(10_000) { i ->
            val start = i * 100_000L
            assertFalse(state.begin(start, keyword = true))
            assertFalse(state.begin(start, keyword = false))
            state.enableWake(true)
            assertFalse(state.handsFree)
            state.connected()
            assertFalse(state.active)
            assertFalse(state.begin(start, keyword = true))
            state.enableWake(true)
            assertTrue(state.standby)
            assertTrue(state.begin(start, keyword = true))
            assertFalse(state.begin(start, keyword = false))
            val ready = start + i % 1_023
            assertTrue(state.ready(ready, "gpt-live-1.2"))
            assertFalse(state.standby)
            assertEquals(1L, state.remaining(ready + 29_999))
            state.speech(ready + 29_999, active = true)
            assertEquals(30_000L, state.remaining(ready + 29_999))
            // An assistant reply still playing on the glasses isn't silence.
            state.playback(ready + 31_000, audible, 400, 0)
            assertEquals(1L, state.remaining(ready + 61_399))
            assertEquals(0L, state.remaining(ready + 61_400))
            state.buttonDown(ready + 61_400)
            state.sleep()
            assertTrue(state.standby)
            assertNull(state.buttonUp(ready + 61_401))
            assertFalse(state.ready(ready + 61_401, "gpt-live-1.2"))
            assertTrue(state.begin(ready + 61_420, keyword = true))
            if (i % 2 == 0) {
                assertTrue(state.ready(ready + 61_500, "gpt-realtime"))
                state.speech(ready + 61_501, active = true)
            }
            state.buttonDown(ready + 61_505)
            state.disconnected(userStopped = false)
            assertFalse(state.active)
            assertFalse(state.ready(ready + 61_510, "gpt-realtime"))
            state.buttonDown(ready + 61_511)
            state.connected()
            assertNull(state.buttonUp(ready + 61_512))
            assertTrue(state.standby)
            assertFalse(state.active)
            state.disconnected(userStopped = true)
        }
    }

    @Test fun realtimeHoldsTheTimerUntilSpeechStopsButTranscriptPulsesExpire() {
        val state = Conversation()
        state.connected()
        state.enableWake(true)
        for (model in listOf("gpt-realtime", "gpt-realtime-2.1", "gpt-live-1.2", "chatgpt-realtime")) {
            assertTrue(state.begin(0, keyword = true))
            assertTrue(state.ready(100, model))
            state.speech(1_000, active = true)
            if (model == "gpt-live-1.2" || model == "chatgpt-realtime") {
                assertEquals(1L, state.remaining(30_999))
                assertEquals(0L, state.remaining(31_000))
            } else {
                state.playback(2_000, audible, 400, 0)
                assertTrue(state.speaking)
                assertEquals(30_000L, state.remaining(41_000))
                state.speech(41_000, active = false)
                assertFalse(state.speaking)
                assertEquals(1L, state.remaining(70_999))
                assertEquals(0L, state.remaining(71_000))
            }
            state.sleep()
            assertTrue(state.standby)
        }
    }

    @Test fun queuedCallbacksCannotReviveSilenceBeforeTheTimeoutHandlerRuns() {
        val state = Conversation()
        state.connected()
        assertTrue(state.begin(0, keyword = false))
        assertTrue(state.ready(100, "gpt-realtime"))
        state.playback(1_000, audible, 500, 0)
        val expiry = 31_500L
        assertEquals(1L, state.remaining(expiry - 1))

        // A late VAD start would cancel the pending timeout and wait for a stop edge.
        state.speech(expiry, active = true)
        assertFalse(state.speaking)
        state.playbackProgress(expiry + 1, 0, 250)
        assertEquals(0L, state.remaining(expiry + 1))
        assertEquals(0, state.playback(expiry + 2, audible, 500, 0))
        state.interrupted(expiry + 3)
        assertEquals(0L, state.remaining(expiry + 3))
    }

    @Test fun silenceStartsAtActualPlayoutEvenWhenBleFallsBehind() {
        val state = Conversation()
        state.connected()
        assertTrue(state.begin(0, keyword = false))
        assertTrue(state.ready(100, "gpt-realtime"))
        assertEquals(12_800, state.playback(1_000, audible, 12_000, 800))
        assertEquals(30_000L, state.remaining(13_800))
        // After 12.8 seconds the glasses still have seven seconds left, not zero.
        state.playbackProgress(13_800, 5_000, 2_000)
        assertEquals(37_000L, state.remaining(13_800))
        state.playbackProgress(21_000, 0, 900)
        assertEquals(30_900L, state.remaining(21_000))
        // The last positive reading projects a finish at 21.9 s, not the next poll.
        state.playbackProgress(22_500, 0, 0)
        assertEquals(1L, state.remaining(51_899))
        assertEquals(0L, state.remaining(51_900))
    }

    @Test fun lateSilenceCannotMoveTheEndOfAnAlreadyDrainedFrame() {
        val state = Conversation()
        state.connected()
        assertTrue(state.begin(0, keyword = false))
        assertTrue(state.ready(0, "gpt-live-1.2"))
        state.playback(0, ShortArray(1_600) { 1_000 }, 100, 0)
        state.playback(5_000, ShortArray(1_600), 100, 0)
        assertEquals(1L, state.remaining(30_099))
        assertEquals(0L, state.remaining(30_100))
    }

    @Test fun silenceWithinOneChunkStartsAfterItsLastAudibleSample() {
        val state = Conversation()
        state.connected()
        assertTrue(state.begin(0, keyword = false))
        assertTrue(state.ready(0, "gpt-live-1.2"))
        val mixed = ShortArray(32_000).apply { fill(1_000, toIndex = 16_000) }
        state.playback(1_000, mixed, 2_000, 0)
        assertEquals(1L, state.remaining(31_999))
        assertEquals(0L, state.remaining(32_000))
    }

    @Test fun silenceAndRepeatedTelemetryCannotKeepAnOldReplyAlive() {
        val state = Conversation()
        state.connected()
        assertTrue(state.begin(0, keyword = false))
        assertTrue(state.ready(100, "gpt-live-1.2"))
        val silence = ShortArray(16_000)
        state.playback(1_000, audible, 1_500, 500)
        repeat(35) { i ->
            val now = 2_000L + i * 1_000
            // New silent audio maintains two seconds of queue after the audible tail drains.
            state.playback(now, silence, 1_500, 500)
            state.playbackProgress(now, 1_500, 500)
        }
        assertEquals(0L, state.remaining(36_000))
        state.sleep()
        assertTrue(state.begin(37_000, keyword = false))
        assertTrue(state.ready(37_100, "gpt-live-1.2"))
        assertEquals(38_000, state.playback(38_000, audible, Int.MAX_VALUE, Int.MAX_VALUE))
        state.playbackProgress(75_000, Int.MAX_VALUE, Int.MAX_VALUE)
        assertEquals(1L, state.remaining(105_999))
        assertEquals(0L, state.remaining(106_000))
    }

    @Test fun aPressBelongsOnlyToTheConversationInWhichItStarted() {
        val state = Conversation()
        state.connected()
        state.buttonDown(0)
        assertEquals(Conversation.Button.TALK, state.buttonUp(100))
        assertNull(state.buttonUp(101))
        assertTrue(state.begin(100, keyword = false))
        state.buttonDown(200)
        assertTrue(state.ready(300, "gpt-realtime"))
        state.playback(350, audible, 12_000, 4_000)
        assertEquals(Conversation.Button.INTERRUPT, state.buttonUp(400))
        state.interrupted(400)
        state.playbackProgress(450, 0, 3_000)
        assertEquals(29_950L, state.remaining(450))
        state.buttonDown(500)
        assertEquals(Conversation.Button.END, state.buttonUp(2_000))
        state.buttonDown(2_100)
        state.sleep() // End in the app, before the physical release.
        assertNull(state.buttonUp(2_200))
        state.buttonDown(2_300)
        assertTrue(state.begin(2_400, keyword = false))
        assertNull(state.buttonUp(2_500))
        state.buttonDown(2_600)
        state.sleep()
        assertNull(state.buttonUp(2_700))
    }

    @Test fun manualConversationWorksWithoutWakeButCannotRearmIt() {
        val state = Conversation()
        state.connected()
        assertTrue(state.begin(0, keyword = false))
        assertEquals(12_000L, state.remaining(0))
        assertFalse(state.ready(12_000, "gpt-realtime"))
        state.sleep()
        assertFalse(state.standby)
        assertTrue(state.begin(15_000, keyword = false))
        assertTrue(state.ready(16_000, "gpt-realtime"))
        state.enableWake(true)
        assertTrue(state.active)
        state.speech(16_050, active = true)
        state.buttonDown(16_060)
        state.enableWake(false)
        assertNull(state.buttonUp(16_070))
        assertFalse(state.speaking)
        assertFalse(state.active)
        assertFalse(state.standby)
        assertFalse(state.begin(16_100, keyword = true))
    }

    @Test fun flappingBleBacksOffWithoutRestartingVoice() {
        val state = Conversation()
        for (seconds in listOf(1, 2, 4, 8, 16, 20, 20)) {
            state.connected()
            assertFalse(state.active)
            state.disconnected(userStopped = false)
            assertEquals(seconds * 1_000L, state.reconnectDelayMs())
        }
        state.connected()
        state.stable()
        state.disconnected(userStopped = false)
        assertEquals(1_000L, state.reconnectDelayMs())
    }

    @Test fun retriesShareOneFiniteWakeWindowUntilTheLinkIsStable() {
        val state = Conversation()
        state.connected()
        state.disconnected(userStopped = false)
        val window = state.retryAwakeMs(5_000)
        assertTrue(window > 20_000)
        state.connected()
        state.disconnected(userStopped = false)
        assertEquals(1L, state.retryAwakeMs(5_000 + window - 1))
        assertEquals(0L, state.retryAwakeMs(5_000 + window))
        assertEquals(0L, state.retryAwakeMs(5_000 + window * 2))
        state.connected()
        state.stable()
        state.disconnected(userStopped = false)
        assertEquals(window, state.retryAwakeMs(5_000 + window * 3))
    }

    @Test fun onlyKnownModelsAndMatchingPcmRatesAreAccepted() {
        assertTrue(validVoiceFormat("gpt-live-1.2", 16_000))
        assertTrue(validVoiceFormat("gpt-realtime", 24_000))
        assertTrue(validVoiceFormat("gpt-realtime-2.1", 24_000))
        assertTrue(validVoiceFormat("chatgpt-realtime", 24_000))
        assertFalse(validVoiceFormat("chatgpt-realtime", 16_000))
        assertFalse(validVoiceFormat("gpt-live-1.2", 24_000))
        assertFalse(validVoiceFormat("gpt-realtime-2.1", 16_000))
        assertFalse(validVoiceFormat("other", 16_000))
    }

    @Test fun pairingIsBoundToOneHostAndNeverUsesAProjectKey() {
        val token = "a".repeat(40)
        assertEquals("ws://127.0.0.1:8791/voice", VoicePairing.parse(token).url)
        val pair = VoicePairing.parse("wss://gateway.example:9443/voice#$token")
        assertEquals("wss://gateway.example:9443/voice", pair.url)
        assertEquals(token, pair.token)
        assertFalse(pair.toString().contains(token))
        for (bad in listOf("short", "sk-$token", "ws://remote.example/voice#$token", "https://host/voice#$token",
            "wss://name@host/voice#$token", "wss://host/voice?q=yes#$token", "wss://host/other#$token",
            "wss://host/voice#sk-proj-$token", "wss://host/voice#$token\r\nOther: header")) {
            assertThrows(IllegalArgumentException::class.java) { VoicePairing.parse(bad) }
        }
    }
}
