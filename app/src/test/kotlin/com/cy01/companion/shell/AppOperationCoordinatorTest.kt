package com.cy01.companion.shell

import com.cy01.ai.*
import com.cy01.companion.assistant.*
import com.cy01.companion.fake.*
import com.cy01.companion.vision.*
import com.cy01.companion.voice.VoiceModeController
import com.cy01.link.*
import com.cy01.model.*
import com.cy01.protocol.Cy01Command
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppOperationCoordinatorTest {
    @Test fun `SCO stop waits for source cleanup`() = runTest { exercise(setOf("voice")) }
    @Test fun `assistant stop waits for speech cleanup`() = runTest { exercise(setOf("assistant")) }
    @Test fun `vision stop joins outstanding fragment send`() = runTest { exercise(setOf("vision")) }
    @Test fun `combined stop waits for every owner and rejects new starts`() = runTest {
        exercise(setOf("voice", "assistant", "vision"))
    }

    private suspend fun TestScope.exercise(active: Set<String>) {
        val gates = active.associateWith { CompletableDeferred<Unit>() }
        suspend fun hold(name: String): Nothing {
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { gates.getValue(name).await() } }
        }
        var asks = 0
        val assistant = AssistantPipeline(object : TextGenerator {
            override val capabilities = LlmCapabilities(false, false, 1024)
            override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
            override suspend fun complete(request: LlmRequest): LlmResponse {
                asks++
                return LlmResponse("reply", AiProvenance(providerId = "fake", modelId = "test", latencyMs = 0, residency = Residency.CLOUD_ALLOWED))
            }
        }, backgroundScope, Silent, object : SpeakerSink {
            override suspend fun play(audio: Flow<PcmChunk>) { hold("assistant") }
        })
        val microphone = object : MicrophoneSource {
            override val quality = MicQuality.NARROWBAND_SCO
            override val requiresForegroundMicType = true
            override fun open(): Flow<PcmChunk> = flow { hold("voice") }
        }
        val voice = VoiceModeController(microphone, FakeSpeechRecognizer(), scope = backgroundScope)
        val fake = FakeCy01Session(Cy01ConnectionState.Ready(517, 0))
        var blockSend = false
        var sends = 0
        val session = object : Cy01Session by fake {
            override suspend fun send(command: Cy01Command): SendResult {
                sends++
                if (blockSend) hold("vision")
                return SendResult.Sent
            }
        }
        val vision = VisionNarrationPipeline(DefaultGestureRouter(), session,
            object : ImageUnderstanding {
                override suspend fun describe(image: ImageRef, prompt: String): VisionResponse = error("No completed vision image")
            }, { Result.success(Unit) }, Silent, Silent, scope = backgroundScope)
        var stopRequests = 0
        val coordinator = AppOperationCoordinator.forControllers(backgroundScope, voice, assistant, vision,
            stopVoiceRequest = { stopRequests++ })
        runCurrent()
        if ("voice" in active) voice.setVoiceMode(true)
        if ("assistant" in active) assistant.ask("explicit question")
        if ("vision" in active) {
            blockSend = true
            vision.handlePhotoCaptureIntent(2)
        }
        runCurrent()
        assertTrue(coordinator.busy.value)
        val previousAsks = asks
        val previousSends = sends
        coordinator.stop()
        assertFalse(coordinator.startsAllowed)
        coordinator.stop() // Repeated taps cannot launch a second stop.
        runCurrent()
        assertTrue(coordinator.stopping.value)
        voice.setVoiceMode(true)
        assistant.ask("must be rejected")
        vision.armLocalPreview()
        vision.handlePhotoCaptureIntent(3)
        runCurrent()
        assertEquals(previousAsks, asks)
        assertEquals(previousSends, sends)
        for ((index, gate) in gates.values.withIndex()) {
            gate.complete(Unit)
            runCurrent()
            if (index != gates.size - 1) assertTrue(coordinator.stopping.value)
        }
        assertFalse(coordinator.stopping.value)
        assertFalse(coordinator.busy.value)
        assertTrue(coordinator.startsAllowed)
        assertEquals(1, stopRequests)
        assertFalse(voice.uiState.value.capturing)
    }

    @Test fun `observed import and experiments never receive a cancel`() = runTest {
        val coordinator = AppOperationCoordinator(backgroundScope, emptyList())
        val running = MutableStateFlow(true)
        coordinator.observe("Import", running)
        coordinator.observe("P2P experiment", running)
        runCurrent()
        coordinator.stop()
        runCurrent()
        assertTrue(running.value)
        assertEquals(setOf("Import", "P2P experiment"), coordinator.observed.value)
        assertFalse(coordinator.busy.value)
        assertFalse(coordinator.stopping.value)
        assertTrue(com.cy01.companion.footerSummary(false, false, coordinator.observed.value, false, null)
            .contains("Stop can't interrupt it safely"))
    }

    @Test fun `stop waits for jobs canceled before Stop was pressed`() = runTest {
        val tracker = OperationJobs()
        val cleanup = CompletableDeferred<Unit>()
        val job = tracker.launch(backgroundScope) {
            try { awaitCancellation() } finally { withContext(NonCancellable) { cleanup.await() } }
        }
        runCurrent()
        job.cancel()
        runCurrent()
        val coordinator = AppOperationCoordinator(backgroundScope, listOf(StopOperation(tracker.busy, tracker::cancelAndJoin)))
        coordinator.stop()
        runCurrent()
        assertTrue(coordinator.stopping.value)
        cleanup.complete(Unit)
        runCurrent()
        assertFalse(coordinator.stopping.value)
    }

    @Test fun `pending service capture is stopped without starting a microphone`() = runTest {
        val pending = MutableStateFlow(true)
        val voice = VoiceModeController(FakeMicrophoneSource(), FakeSpeechRecognizer(), scope = backgroundScope)
        val tracker = OperationJobs()
        val coordinator = AppOperationCoordinator(backgroundScope, listOf(StopOperation(
            pending, { pending.value = false; voice.stopAndJoin(); tracker.cancelAndJoin() },
        )))
        runCurrent()
        assertTrue(coordinator.busy.value)
        val generation = coordinator.startGeneration
        coordinator.stop()
        runCurrent()
        assertFalse(pending.value)
        assertFalse(voice.uiState.value.capturing)
        assertEquals(generation + 1, coordinator.startGeneration)
    }

    @Test fun `upload provider stays frozen through canceled transport cleanup`() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        val pipeline = AssistantPipeline(object : TextGenerator {
            override val capabilities = LlmCapabilities(false, false, 1024)
            override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
            override suspend fun complete(request: LlmRequest): LlmResponse {
                try { awaitCancellation() } finally { withContext(NonCancellable) { cleanup.await() } }
            }
        }, backgroundScope)
        pipeline.providerName = { "OpenRouter" }
        pipeline.ask("explicit question")
        runCurrent()
        pipeline.providerName = { "another provider" }
        val coordinator = AppOperationCoordinator(backgroundScope, listOf(StopOperation(pipeline.busy, pipeline::cancelAndJoin)))
        coordinator.stop()
        runCurrent()
        assertTrue(coordinator.stopping.value)
        assertEquals(listOf("OpenRouter"), pipeline.uploads.value.values.toList())
        cleanup.complete(Unit)
        runCurrent()
        assertFalse(coordinator.stopping.value)
        assertTrue(pipeline.uploads.value.isEmpty())
    }

    private object Silent : SpeechSynthesizer, SpeakerSink {
        override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> = emptyFlow()
        override suspend fun play(audio: Flow<PcmChunk>) = Unit
    }
}
