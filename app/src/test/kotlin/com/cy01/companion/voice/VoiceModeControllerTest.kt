package com.cy01.companion.voice

import com.cy01.ai.AsrCapabilities
import com.cy01.ai.AiProvenance
import com.cy01.ai.SpeechRecognizer
import com.cy01.ai.TranscriptChunk
import com.cy01.companion.fake.FakeMicrophoneSource
import com.cy01.companion.fake.FakeSpeechRecognizer
import com.cy01.data.db.FakeUtteranceDao
import com.cy01.data.db.UtteranceDao
import com.cy01.data.db.UtteranceEntity
import com.cy01.link.MicrophoneSource
import com.cy01.link.MicQuality
import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import com.cy01.model.Residency
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives the voice state machine on virtual time only — no Android, no real
 * audio.
 *
 * The coroutine test harness relies on scheduler sharing, bounded time
 * advancement and background collector cleanup.
 *
 *  - One scheduler drives everything: the controller runs on this test's
 *    `backgroundScope`, so virtual time advances the microphone, the
 *    recogniser and the controller together.
 *  - The fake microphone never idles (it emits forever), so stepping is done
 *    with `advanceTimeBy` + `runCurrent`, never an open-ended
 *    `advanceUntilIdle` — and every test that starts capture stops it in a
 *    `finally`, so an assertion failure cannot leak the never-idling flow
 *    into `runTest`'s epilogue. That hang is uncatchable by the timeout
 *    watchdog: each virtual dispatch resets it.
 *  - `backgroundScope` is what makes leaving a collector running survivable
 *    at all — runTest never waits on it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceModeControllerTest {
    @Test
    fun `failed capture and route records are visible in voice state`() = runTest {
        val controller = VoiceModeController(
            microphone = object : MicrophoneSource {
                override val quality = MicQuality.FIXTURE
                override val requiresForegroundMicType = false
                override fun open(): Flow<PcmChunk> = flow {
                    throw com.cy01.audio.ScoMicrophoneException.InputRouteChanged("BLUETOOTH_SCO", "OTHER")
                }
            },
            recognizer = FakeSpeechRecognizer(),
            captureTrace = { throw IllegalStateException("trace disk full") },
            scope = backgroundScope,
        )
        controller.setVoiceMode(true)
        testScheduler.runCurrent()
        assertTrue(controller.uiState.value.traceFailure?.contains("trace disk full") == true)
        assertTrue(controller.uiState.value.traceFailure?.contains("routeChanged") == true)
        controller.close()
    }

    @Test
    fun `input route change writes capture start route change and stop to parsed trace`() = runTest {
        val events = mutableListOf<com.cy01.fixtures.RecordedEntry.Capture>()
        val controller = VoiceModeController(
            microphone = object : MicrophoneSource {
                override val quality = MicQuality.FIXTURE
                override val requiresForegroundMicType = false
                override fun open(): Flow<PcmChunk> = flow {
                    emit(PcmChunk(ShortArray(320), provenance = Provenance(CaptureOrigin.USER_INITIATED, 1000L)))
                    throw com.cy01.audio.ScoMicrophoneException.InputRouteChanged("BLUETOOTH_SCO", "OTHER")
                }
            },
            recognizer = FakeSpeechRecognizer(audioChunksPerTranscript = 2),
            clock = { 1000L },
            captureTrace = { events += it },
            scope = backgroundScope,
        )
        controller.setVoiceMode(true)
        testScheduler.runCurrent()
        val meta = com.cy01.fixtures.SessionMeta(1, "session", "2026-09-25T00:00:00Z",
            com.cy01.fixtures.DeviceInfo("fixture", "unknown"), com.cy01.fixtures.PhoneInfo("JVM", 35),
            "test", 517, com.cy01.fixtures.Provenance.SYNTHETIC)
        val lines = listOf(com.cy01.fixtures.RecordedSessionEncoder.metaLine(meta)) +
            events.map { com.cy01.fixtures.RecordedSessionEncoder.captureLine(it) }
        val parsed = com.cy01.fixtures.RecordedSession.parse(lines.joinToString("\n"))
        assertEquals(listOf("start", "routeChanged", "stop"),
            parsed.entries.filterIsInstance<com.cy01.fixtures.RecordedEntry.Capture>().map { it.event })
        assertEquals("inputRouteChanged", events.last().cause)
        assertEquals("BLUETOOTH_SCO -> OTHER", events[1].route)
        assertEquals(events.first().captureId, events.last().captureId)
        controller.close()
    }

    @Test
    fun `owner stop and other error have distinct trace causes`() = runTest {
        val ownerEvents = mutableListOf<com.cy01.fixtures.RecordedEntry.Capture>()
        val owner = VoiceModeController(
            microphone = FakeMicrophoneSource(intervalMs = 100, clock = { 0L }),
            recognizer = FakeSpeechRecognizer(audioChunksPerTranscript = 1),
            captureTrace = { ownerEvents += it }, scope = backgroundScope)
        owner.setVoiceMode(true)
        testScheduler.runCurrent()
        owner.stopAndJoin()
        assertEquals(listOf("start", "stop"), ownerEvents.map { it.event })
        assertEquals("ownerStop", ownerEvents.last().cause)

        val errorEvents = mutableListOf<com.cy01.fixtures.RecordedEntry.Capture>()
        val error = VoiceModeController(
            microphone = ExplodingMicrophone(), recognizer = FakeSpeechRecognizer(audioChunksPerTranscript = 1),
            captureTrace = { errorEvents += it }, scope = backgroundScope)
        error.setVoiceMode(true)
        testScheduler.runCurrent()
        assertEquals(listOf("start", "stop"), errorEvents.map { it.event })
        assertEquals("otherError", errorEvents.last().cause)
        owner.close()
        error.close()
    }

    @Test
    fun `startup failure prevents source collection`() = runTest {
        var opened = false
        val mic = object : MicrophoneSource {
            override val quality = MicQuality.FIXTURE
            override val requiresForegroundMicType = true
            override fun open(): Flow<PcmChunk> = flow { opened = true }
        }
        val controller = VoiceModeController(mic, FakeSpeechRecognizer(),
            startupFailure = { "Encrypted history unavailable" }, scope = backgroundScope)
        controller.setVoiceMode(true)
        testScheduler.runCurrent()
        assertFalse(opened)
        assertFalse(controller.uiState.value.capturing)
        assertEquals("Encrypted history unavailable", controller.uiState.value.failure)
        controller.close()
    }

    @Test
    fun `service failure awaits capture cleanup and reports failure`() = runTest {
        var cleanedUp = false
        val events = mutableListOf<com.cy01.fixtures.RecordedEntry.Capture>()
        val mic = object : MicrophoneSource {
            override val quality = MicQuality.FIXTURE
            override val requiresForegroundMicType = true
            override fun open(): Flow<PcmChunk> = flow {
                try { kotlinx.coroutines.awaitCancellation() } finally { cleanedUp = true }
            }
        }
        val controller = VoiceModeController(mic, FakeSpeechRecognizer(),
            clock = { testScheduler.currentTime }, captureTrace = { events += it }, scope = backgroundScope)
        controller.setVoiceMode(true)
        testScheduler.runCurrent()
        controller.stopForServiceFailure("Microphone permission denied")
        assertTrue(cleanedUp)
        assertFalse(controller.uiState.value.capturing)
        assertEquals("Microphone permission denied", controller.uiState.value.failure)
        assertEquals("otherError", events.last().cause)
    }

    @Test
    fun `voice mode on captures and shows partial then final transcript`() = runTest {
        val clock = { testScheduler.currentTime }
        val controller = controller(
            mic = FakeMicrophoneSource(intervalMs = 100, clock = clock),
            asr = FakeSpeechRecognizer(
                script = listOf(
                    TranscriptChunk("hel", isFinal = false, startMs = 0, endMs = 0),
                    TranscriptChunk("hello", isFinal = true, startMs = 0, endMs = 0),
                ),
                audioChunksPerTranscript = 1,
            ),
            clock = clock,
        )

        controller.setVoiceMode(true)
        try {
            // The launch is queued on the scheduler; run it so the microphone
            // emits its first chunk (at t=0, before its first delay).
            testScheduler.runCurrent()

            val capturing = controller.uiState.value
            assertTrue("the indicator flag must be on while collecting", capturing.capturing)
            assertEquals(MicQuality.FIXTURE, capturing.micQuality)
            assertEquals("started at the injected clock's now", 0L, capturing.startedAtEpochMs)
            assertEquals("hel", capturing.partial)
            assertTrue(capturing.transcripts.isEmpty())
            assertTrue("the on-device promise derives from the recogniser", capturing.onDeviceOnly)

            testScheduler.advanceTimeBy(100)
            testScheduler.runCurrent()

            val afterFinal = controller.uiState.value
            assertTrue(afterFinal.capturing)
            assertNull("the partial clears when its final arrives", afterFinal.partial)
            assertEquals(listOf("hello"), afterFinal.transcripts)
        } finally {
            controller.setVoiceMode(false)
            testScheduler.runCurrent()
        }
    }

    @Test
    fun `turning voice mode off stops capture and clears the partial but keeps finals`() =
        runTest {
            val clock = { testScheduler.currentTime }
            val controller = controller(
                mic = FakeMicrophoneSource(intervalMs = 100, clock = clock),
                asr = FakeSpeechRecognizer(
                    script = listOf(
                        TranscriptChunk("a partial", isFinal = false, startMs = 0, endMs = 0),
                        TranscriptChunk("a final", isFinal = true, startMs = 0, endMs = 0),
                    ),
                    audioChunksPerTranscript = 1,
                ),
                clock = clock,
            )

            controller.setVoiceMode(true)
            try {
                testScheduler.runCurrent() // partial arrives
                assertEquals("a partial", controller.uiState.value.partial)

                controller.setVoiceMode(false)
                testScheduler.runCurrent()

                val stopped = controller.uiState.value
                assertFalse("the indicator flag must be off after stopping", stopped.capturing)
                assertNull(
                    "a partial from a stopped capture never becomes final - drop it",
                    stopped.partial,
                )
                // No further audio flows: advancing time changes nothing, so the
                // partial stays dropped and no final ever arrives.
                testScheduler.advanceTimeBy(1_000)
                testScheduler.runCurrent()
                assertNull(controller.uiState.value.partial)
                assertTrue(
                    "the stopped capture's final never arrived and must not appear",
                    controller.uiState.value.transcripts.isEmpty(),
                )
            } finally {
                controller.setVoiceMode(false)
                testScheduler.runCurrent()
            }
        }

    @Test
    fun `a microphone that ends its stream ends capture without failure`() = runTest {
        val clock = { testScheduler.currentTime }
        val controller = controller(
            mic = FiniteMicrophoneSource(chunks = 2),
            asr = FakeSpeechRecognizer(
                script = listOf(
                    TranscriptChunk("one", isFinal = true, startMs = 0, endMs = 0),
                    TranscriptChunk("two", isFinal = true, startMs = 0, endMs = 0),
                ),
                audioChunksPerTranscript = 1,
            ),
            clock = clock,
        )

        controller.setVoiceMode(true)
        try {
            // Two chunks, then the microphone completes: the device ended the
            // capture (the firmware's silence timeout, once the BLE path
            // lands), which is a normal end — not a failure.
            testScheduler.runCurrent()

            val ended = controller.uiState.value
            assertFalse("a completed stream must turn the indicator off", ended.capturing)
            assertNull("and must not report a failure", ended.failure)
            assertEquals(listOf("two", "one"), ended.transcripts)
        } finally {
            controller.setVoiceMode(false)
            testScheduler.runCurrent()
        }
    }

    @Test
    fun `a microphone failure stops capture and surfaces the reason`() = runTest {
        val controller = controller(
            mic = ExplodingMicrophone(),
            asr = FakeSpeechRecognizer(audioChunksPerTranscript = 1),
            clock = { testScheduler.currentTime },
        )

        controller.setVoiceMode(true)
        try {
            testScheduler.runCurrent()

            val failed = controller.uiState.value
            assertFalse(failed.capturing)
            assertEquals("microphone exploded", failed.failure)
        } finally {
            controller.setVoiceMode(false)
            testScheduler.runCurrent()
        }
    }

    @Test
    fun `transcripts are capped newest first`() = runTest {
        val clock = { testScheduler.currentTime }
        val controller = controller(
            mic = FakeMicrophoneSource(intervalMs = 100, clock = clock),
            asr = FakeSpeechRecognizer(
                script = listOf(
                    TranscriptChunk("first", isFinal = true, startMs = 0, endMs = 0),
                    TranscriptChunk("second", isFinal = true, startMs = 0, endMs = 0),
                    TranscriptChunk("third", isFinal = true, startMs = 0, endMs = 0),
                ),
                audioChunksPerTranscript = 1,
            ),
            clock = clock,
            maxTranscripts = 2,
        )

        controller.setVoiceMode(true)
        try {
            // runCurrent delivers chunk 1 ("first"); two more 100 ms steps
            // deliver "second" and "third". The cap keeps the two newest.
            testScheduler.runCurrent()
            repeat(2) {
                testScheduler.advanceTimeBy(100)
                testScheduler.runCurrent()
            }

            assertEquals(listOf("third", "second"), controller.uiState.value.transcripts)
        } finally {
            controller.setVoiceMode(false)
            testScheduler.runCurrent()
        }
    }

    @Test
    fun `restarting voice mode starts a fresh capture session`() = runTest {
        val clock = { testScheduler.currentTime }
        val controller = controller(
            mic = FakeMicrophoneSource(intervalMs = 100, clock = clock),
            asr = FakeSpeechRecognizer(
                script = listOf(
                    TranscriptChunk("first", isFinal = true, startMs = 0, endMs = 0),
                    TranscriptChunk("second", isFinal = true, startMs = 0, endMs = 0),
                ),
                audioChunksPerTranscript = 1,
            ),
            clock = clock,
        )

        controller.setVoiceMode(true)
        try {
            // Session one runs two chunks: "first", then "second".
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(100)
            testScheduler.runCurrent()
            assertEquals(listOf("second", "first"), controller.uiState.value.transcripts)

            controller.setVoiceMode(false)
            testScheduler.runCurrent()

            controller.setVoiceMode(true)
            testScheduler.runCurrent()

            val restarted = controller.uiState.value
            assertTrue(restarted.capturing)
            assertEquals(
                "a new session starts the script from the beginning and the old list is gone",
                listOf("first"),
                restarted.transcripts,
            )
            assertNull(restarted.failure)
        } finally {
            controller.setVoiceMode(false)
            testScheduler.runCurrent()
        }
    }

    @Test
    fun `a recogniser that is not on-device drops the on-device-only claim`() = runTest {
        val controller = controller(
            mic = FakeMicrophoneSource(intervalMs = 100),
            asr = NotOnDeviceRecognizer(FakeSpeechRecognizer(audioChunksPerTranscript = 1)),
            clock = { testScheduler.currentTime },
        )

        controller.setVoiceMode(true)
        try {
            testScheduler.runCurrent()

            assertFalse(
                "the privacy note must not be shown from a recogniser that does not promise it",
                controller.uiState.value.onDeviceOnly,
            )
        } finally {
            controller.setVoiceMode(false)
            testScheduler.runCurrent()
        }
    }

    @Test
    fun `fake microphone chunks carry user-initiated on-device-only provenance`() =
        runTest {
            val captured = mutableListOf<Provenance>()
            val mic = FakeMicrophoneSource(intervalMs = 100, clock = { 0L })
            // Subscribe directly, not through the controller: provenance is the
            // microphone's contract, not the controller's.
            backgroundScope.launch { mic.open().collect { captured.add(it.provenance) } }

            testScheduler.runCurrent()

            assertEquals(CaptureOrigin.USER_INITIATED, captured.first().origin)
        }

    @Test
    fun `final transcripts are persisted to UtteranceDao with on-device provenance`() = runTest {
        val fakeDao = FakeUtteranceDao()
        val clock = { 10_000L }
        val controller = controller(
            mic = FakeMicrophoneSource(intervalMs = 100, clock = clock),
            asr = FakeSpeechRecognizer(
                script = listOf(
                    TranscriptChunk("partial text", isFinal = false, startMs = 0, endMs = 0),
                    TranscriptChunk("final transcribed text", isFinal = true, startMs = 10_000, endMs = 10_500,
                        provenance = AiProvenance("sherpa-onnx", "parakeet-tdt-ctc-110m-int8", 7,
                            Residency.ON_DEVICE_ONLY)),
                ),
                audioChunksPerTranscript = 1,
            ),
            utteranceDao = fakeDao,
            clock = clock,
        )

        controller.setVoiceMode(true)
        try {
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(100)
            testScheduler.runCurrent()

            val stored = fakeDao.entities.first()
            assertEquals(1, stored.size)
            val utterance = stored.single()
            assertEquals("final transcribed text", utterance.text)
            assertEquals("USER_INITIATED", utterance.captureOrigin)
            assertEquals("ON_DEVICE_ONLY", utterance.residency)
            assertEquals("sherpa-onnx", utterance.asrProviderId)
            assertEquals("parakeet-tdt-ctc-110m-int8", utterance.asrModelId)
            assertEquals(20_000L, utterance.startedAtEpochMs)
            assertEquals(20_500L, utterance.endedAtEpochMs)
        } finally {
            controller.setVoiceMode(false)
            testScheduler.runCurrent()
        }
    }

    @Test
    fun `blank finals are ignored`() = runTest {
        val dao = FakeUtteranceDao()
        val controller = controller(
            mic = FiniteMicrophoneSource(chunks = 1),
            asr = FakeSpeechRecognizer(
                script = listOf(TranscriptChunk("  ", isFinal = true, startMs = 0, endMs = 0)),
                audioChunksPerTranscript = 1,
            ),
            utteranceDao = dao,
            clock = { 1_000L },
        )
        controller.setVoiceMode(true)
        try {
            testScheduler.runCurrent()
            assertTrue(dao.entities.first().isEmpty())
            assertTrue(controller.uiState.value.transcripts.isEmpty())
        } finally { controller.stopAndJoin() }
    }

    @Test
    fun `changing provenance fails capture without persisting a transcript`() = runTest {
        val dao = FakeUtteranceDao()
        val controller = controller(
            mic = ProvenanceChangingMicrophone(),
            asr = FakeSpeechRecognizer(
                script = listOf(TranscriptChunk("should not persist", isFinal = true, startMs = 0, endMs = 1)),
                audioChunksPerTranscript = 3,
            ),
            utteranceDao = dao,
            clock = { 10_000L },
        )
        controller.setVoiceMode(true)
        try {
            testScheduler.runCurrent()
            assertFalse(controller.uiState.value.capturing)
            assertTrue(controller.uiState.value.failure!!.contains("provenance"))
            assertTrue(dao.entities.first().isEmpty())
        } finally { controller.stopAndJoin() }
    }

    @Test
    fun `setSearchQuery queries UtteranceDao and updates searchResults`() = runTest {
        val fakeDao = FakeUtteranceDao()
        val controller = controller(
            mic = FakeMicrophoneSource(intervalMs = 100, clock = { 0L }),
            asr = FakeSpeechRecognizer(audioChunksPerTranscript = 1),
            utteranceDao = fakeDao,
            clock = { 0L },
        )

        fakeDao.insert(
            UtteranceEntity.captured(
                sessionId = null,
                startedAtEpochMs = 1_000L,
                endedAtEpochMs = 1_500L,
                text = "meet me at the coffee shop",
                provenance = Provenance(CaptureOrigin.AMBIENT, 1_000L),
            ),
        )
        fakeDao.insert(
            UtteranceEntity.captured(
                sessionId = null,
                startedAtEpochMs = 2_000L,
                endedAtEpochMs = 2_500L,
                text = "boarding train to Chicago",
                provenance = Provenance(CaptureOrigin.AMBIENT, 2_000L),
            ),
        )

        controller.setSearchQuery("coffee")
        testScheduler.runCurrent()

        val state = controller.uiState.value
        assertEquals("coffee", state.searchQuery)
        val results = state.searchResults
        assertTrue("searchResults must not be null when searching", results != null)
        assertEquals(1, results!!.size)
        assertEquals("meet me at the coffee shop", results.single().text)

        // Clear search
        controller.setSearchQuery("")
        testScheduler.runCurrent()

        assertNull("clearing search query resets searchResults to null", controller.uiState.value.searchResults)
        assertEquals("", controller.uiState.value.searchQuery)
    }

    // --- harness -----------------------------------------------------------

    private fun TestScope.controller(
        mic: MicrophoneSource,
        asr: SpeechRecognizer,
        utteranceDao: UtteranceDao? = null,
        clock: () -> Long,
        maxTranscripts: Int = VoiceModeController.MAX_TRANSCRIPTS,
    ) = VoiceModeController(
        microphone = mic,
        recognizer = asr,
        utteranceDao = utteranceDao,
        clock = clock,
        maxTranscripts = maxTranscripts,
        // backgroundScope: same scheduler, and runTest never waits on it —
        // which is what lets these tests own capture lifetimes explicitly.
        scope = backgroundScope,
    )

    /** A microphone that emits a fixed number of chunks, then completes. */
    private class FiniteMicrophoneSource(private val chunks: Int) : MicrophoneSource {
        override val quality = MicQuality.FIXTURE
        override val requiresForegroundMicType = false
        override fun open(): Flow<PcmChunk> = flow {
            repeat(chunks) {
                emit(
                    PcmChunk(
                        samples = ShortArray(1_600),
                        provenance = Provenance(CaptureOrigin.USER_INITIATED, 0L),
                    ),
                )
            }
        }
    }

    /** A microphone whose stream fails immediately, to exercise the failure path. */
    private class ExplodingMicrophone : MicrophoneSource {
        override val quality = MicQuality.FIXTURE
        override val requiresForegroundMicType = false
        override fun open(): Flow<PcmChunk> = flow { throw IllegalStateException("microphone exploded") }
    }

    private class ProvenanceChangingMicrophone : MicrophoneSource {
        override val quality = MicQuality.FIXTURE
        override val requiresForegroundMicType = false
        override fun open(): Flow<PcmChunk> = flow {
            emit(PcmChunk(ShortArray(1), provenance = Provenance(CaptureOrigin.USER_INITIATED, 42_000L)))
            emit(PcmChunk(ShortArray(1), provenance = Provenance(CaptureOrigin.AMBIENT, 42_001L)))
        }
    }

    /**
     * Wraps a recogniser and retracts its on-device promise, to prove the
     * controller derives the privacy claim rather than asserting it.
     */
    private class NotOnDeviceRecognizer(private val delegate: SpeechRecognizer) : SpeechRecognizer {
        override fun transcribe(audio: Flow<PcmChunk>) = delegate.transcribe(audio)
        override val capabilities =
            AsrCapabilities(languages = setOf("en"), streaming = true, diarization = false, onDevice = false)
    }
}
