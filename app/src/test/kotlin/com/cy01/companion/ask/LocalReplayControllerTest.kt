package com.cy01.companion.ask

import com.cy01.ai.SpeechSynthesizer
import com.cy01.ai.VoiceSpec
import com.cy01.companion.shell.AppOperationCoordinator
import com.cy01.companion.shell.StopOperation
import com.cy01.link.SpeakerSink
import com.cy01.model.PcmChunk
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalReplayControllerTest {
    @Test fun `Stop waits for replay cleanup and rejects new playback until idle`() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        var plays = 0
        val replay = LocalReplayController(backgroundScope, Silent, object : SpeakerSink {
            override suspend fun play(audio: Flow<PcmChunk>) {
                plays++
                try { awaitCancellation() }
                finally { withContext(NonCancellable) { cleanup.await() } }
            }
        })
        val coordinator = AppOperationCoordinator(backgroundScope, listOf(StopOperation(replay.busy, replay::cancelAndJoin)))
        replay.startsAllowed = { coordinator.startsAllowed }
        replay.replay("already delivered answer")
        runCurrent()
        assertTrue(coordinator.busy.value)
        coordinator.stop()
        runCurrent()
        assertTrue(coordinator.stopping.value)
        assertTrue(replay.busy.value)
        replay.replay("must be rejected")
        runCurrent()
        assertEquals(1, plays)
        cleanup.complete(Unit)
        runCurrent()
        assertFalse(coordinator.stopping.value)
        assertFalse(coordinator.busy.value)
    }

    @Test fun `repeated replay joins canceled playback before starting another`() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        var plays = 0
        val replay = LocalReplayController(backgroundScope, Silent, object : SpeakerSink {
            override suspend fun play(audio: Flow<PcmChunk>) {
                plays++
                if (plays == 1) {
                    try { awaitCancellation() }
                    finally { withContext(NonCancellable) { cleanup.await() } }
                }
            }
        })
        replay.replay("first")
        runCurrent()
        replay.replay("second")
        runCurrent()
        assertEquals(1, plays)
        cleanup.complete(Unit)
        runCurrent()
        assertEquals(2, plays)
        assertFalse(replay.busy.value)
    }

    @Test fun `answer speech and replay serialize synthesis and release the speaker after cancellation`() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        val synthesized = mutableListOf<String>()
        val synthesizer = object : SpeechSynthesizer {
            override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> = flow { synthesized += text }
        }
        var plays = 0
        val shared = SerializedSpeaker(object : SpeakerSink {
            override suspend fun play(audio: Flow<PcmChunk>) {
                audio.collect {}
                plays++
                if (plays == 1) {
                    try { awaitCancellation() }
                    finally { withContext(NonCancellable) { cleanup.await() } }
                }
            }
        })
        val answer = backgroundScope.launch { shared.play(synthesizer.synthesize("answer speech", VoiceSpec("en-US"))) }
        runCurrent()
        val replay = LocalReplayController(backgroundScope, synthesizer, shared)
        replay.replay("replay")
        runCurrent()
        assertEquals(listOf("answer speech"), synthesized)
        answer.cancel()
        runCurrent()
        assertEquals(1, plays)
        cleanup.complete(Unit)
        runCurrent()
        assertEquals(listOf("answer speech", "replay"), synthesized)
        assertEquals(2, plays)
        assertFalse(replay.busy.value)
    }

    private object Silent : SpeechSynthesizer {
        override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> = emptyFlow()
    }
}
