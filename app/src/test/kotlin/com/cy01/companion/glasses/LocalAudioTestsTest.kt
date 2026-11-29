package com.cy01.companion.glasses

import com.cy01.ai.*
import com.cy01.companion.ask.LocalReplayController
import com.cy01.companion.fake.*
import com.cy01.companion.shell.*
import com.cy01.companion.voice.VoiceModeController
import com.cy01.data.db.FakeUtteranceDao
import com.cy01.link.SpeakerSink
import com.cy01.model.PcmChunk
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalAudioTestsTest {
    @Test fun `bounded mic test receives finals without touching history and next capture persists normally`() = runTest {
        var historyReads = 0
        val history = FakeUtteranceDao()
        val voice = VoiceModeController(FakeMicrophoneSource(), FakeSpeechRecognizer(
            script = listOf(TranscriptChunk("local test words", true, 0, 1)), audioChunksPerTranscript = 2),
            utteranceDaoProvider = { historyReads++; history }, scope = backgroundScope)
        val playback = LocalReplayController(backgroundScope, Silent, Discard)
        val tests = LocalAudioTests(backgroundScope, voice, playback,
            { voice.setVoiceMode(true, persistTranscripts = false) }, { voice.stopAndJoin() }, { testScheduler.currentTime })
        tests.startMicTest()
        runCurrent()
        assertTrue(voice.uiState.value.transientCapture)
        advanceTimeBy(8_001)
        runCurrent()
        assertFalse(tests.micBusy.value)
        assertFalse(voice.uiState.value.capturing)
        assertTrue(tests.micResult.value!!.words.contains("local test words"))
        assertEquals(0, historyReads)
        assertTrue(history.observeAll().first().isEmpty())
        voice.setVoiceMode(true)
        advanceTimeBy(501)
        runCurrent()
        voice.stopAndJoin()
        assertTrue(historyReads > 0)
        assertTrue(history.observeAll().first().isNotEmpty())
    }

    @Test fun `coordinator cancels pending service start and waits for mic cleanup`() = runTest {
        val voice = VoiceModeController(FakeMicrophoneSource(), FakeSpeechRecognizer(), scope = backgroundScope)
        var requested = 0
        var stopped = 0
        val cleanup = CompletableDeferred<Unit>()
        val tests = LocalAudioTests(backgroundScope, voice,
            LocalReplayController(backgroundScope, Silent, Discard), { requested++ }, { stopped++; cleanup.await() })
        val coordinator = AppOperationCoordinator(backgroundScope, listOf(StopOperation(tests.micBusy, tests::cancelAndJoin)))
        tests.startsAllowed = { coordinator.startsAllowed }
        tests.startMicTest()
        runCurrent()
        assertTrue(coordinator.busy.value)
        coordinator.stop()
        runCurrent()
        assertTrue(coordinator.stopping.value)
        tests.startMicTest()
        assertEquals(1, requested)
        assertEquals(1, stopped)
        cleanup.complete(Unit)
        runCurrent()
        assertFalse(coordinator.busy.value)
        assertFalse(coordinator.stopping.value)
        assertNull(tests.micResult.value)
    }

    @Test fun `test answer uses only local synthesis and coordinator joins playback cancellation`() = runTest {
        var synthesized = ""
        var cleaned = false
        val synthesizer = object : SpeechSynthesizer {
            override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> = flow { synthesized = text }
        }
        val playback = LocalReplayController(backgroundScope, synthesizer, object : SpeakerSink {
            override suspend fun play(audio: Flow<PcmChunk>) {
                audio.collect {}
                try { awaitCancellation() } finally { cleaned = true }
            }
        })
        val voice = VoiceModeController(FakeMicrophoneSource(), FakeSpeechRecognizer(), scope = backgroundScope)
        val tests = LocalAudioTests(backgroundScope, voice, playback, { error("must not capture") }, {})
        val coordinator = AppOperationCoordinator(backgroundScope, listOf(StopOperation(playback.busy, playback::cancelAndJoin)))
        tests.startsAllowed = { coordinator.startsAllowed }
        tests.playTestAnswer()
        runCurrent()
        assertTrue(synthesized.contains("local test answer"))
        assertFalse(voice.uiState.value.capturing)
        coordinator.stop()
        runCurrent()
        assertTrue(cleaned)
        assertFalse(coordinator.busy.value)
    }

    @Test fun `failed start is bounded and cleaned without a transcript result`() = runTest {
        val voice = VoiceModeController(FakeMicrophoneSource(), FakeSpeechRecognizer(), scope = backgroundScope)
        var stopped = false
        val tests = LocalAudioTests(backgroundScope, voice, LocalReplayController(backgroundScope, Silent, Discard),
            { voice.reportFailure("Import a model first") }, { stopped = true })
        tests.startMicTest()
        advanceTimeBy(10_001)
        runCurrent()
        assertFalse(tests.micBusy.value)
        assertTrue(stopped)
        assertEquals("Import a model first", tests.micResult.value!!.failure)
        assertEquals("", tests.micResult.value!!.words)
    }

    private object Silent : SpeechSynthesizer {
        override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> = emptyFlow()
    }
    private object Discard : SpeakerSink { override suspend fun play(audio: Flow<PcmChunk>) { audio.collect {} } }
}
