package com.cy01.companion.vision

import com.cy01.ai.AiProvenance
import com.cy01.ai.ImageUnderstanding
import com.cy01.ai.SpeechPreflight
import com.cy01.ai.SpeechSynthesizer
import com.cy01.ai.VisionResponse
import com.cy01.ai.VoiceSpec
import com.cy01.companion.fake.FakeCy01Session
import com.cy01.link.DefaultGestureRouter
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.GlassesGesture
import com.cy01.link.SendResult
import com.cy01.link.SpeakerSink
import com.cy01.model.CaptureOrigin
import com.cy01.model.ImageRef
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import com.cy01.model.Residency
import com.cy01.protocol.Cy01CommandRisk
import com.cy01.protocol.Cy01Frame
import com.cy01.protocol.Cy01FrameCodec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(ExperimentalCoroutinesApi::class)
class VisionNarrationPipelineTest {
    @Test fun `photo save freezes returned provenance and exact payload before failed TTS`() = runTest {
        var settings = "old settings"
        var saved = false
        lateinit var frozen: VisionResponse
        val f = fixture(tts = FakeSpeechSynthesizer(synthesisFailure = IllegalStateException("TTS failed")),
            save = { _, image, prompt, response, requested, completed ->
                assertEquals(VisionNarrationPipeline.DEFAULT_SCENE_NARRATION_PROMPT, prompt)
                assertArrayEquals(byteArrayOf(-1, -40, -1, -39), image.bytes)
                settings = "new settings"
                frozen = response
                assertEquals(456L, requested); assertEquals(456L, completed)
                saved = true; 72L
            })
        f.pipeline.handlePhotoCaptureIntent(42)
        f.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()
        assertTrue(saved); assertEquals("new settings", settings)
        assertEquals("fake-provider", frozen.provenance.providerId)
        assertEquals("fake-model", frozen.provenance.modelId)
        assertTrue(f.pipeline.state.value is VisionNarrationState.Failed)
        assertEquals(com.cy01.companion.assistant.AnswerSave.Saved, f.pipeline.answer.value!!.save)
        assertEquals(72L, f.pipeline.answer.value!!.turnId)
        assertEquals(1, f.vision.callCount)
    }

    @Test fun `speech cannot begin before save and canceled speech retains completed save`() = runTest {
        val stored = kotlinx.coroutines.CompletableDeferred<Long?>()
        val f = fixture(save = { _, _, _, _, _, _ -> stored.await() },
            speaker = FakeSpeakerSink(suspendForever = true))
        f.pipeline.handlePhotoCaptureIntent(42)
        f.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()
        assertTrue(f.tts.synthesizedTexts.isEmpty())
        assertEquals(com.cy01.companion.assistant.AnswerSave.Saving, f.pipeline.answer.value!!.save)
        stored.complete(7L); runCurrent()
        assertEquals(listOf("A red coffee mug on a desk."), f.tts.synthesizedTexts)
        f.pipeline.cancelAndJoin()
        assertEquals(com.cy01.companion.assistant.AnswerSave.Saved, f.pipeline.answer.value!!.save)
        assertEquals(1, f.vision.callCount)
    }

    @Test fun `failed save stays Not saved and never repeats upload`() = runTest {
        var attempts = 0
        val f = fixture(save = { _, _, _, _, _, _ -> attempts++; throw java.io.IOException("disk") })
        f.pipeline.handlePhotoCaptureIntent(42)
        f.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()
        assertEquals(com.cy01.companion.assistant.AnswerSave.NotSaved, f.pipeline.answer.value!!.save)
        assertEquals(1, attempts); assertEquals(1, f.vision.callCount)
        f.pipeline.cancel(); runCurrent()
        assertEquals(1, attempts); assertEquals(1, f.vision.callCount)
    }

    @Test fun `failed and canceled responses invoke no save`() = runTest {
        for (vision in listOf(FakeImageUnderstanding(shouldThrow = true), FakeImageUnderstanding(suspendForever = true))) {
            var saves = 0
            val f = fixture(vision = vision, save = { _, _, _, _, _, _ -> saves++; 1L })
            f.pipeline.handlePhotoCaptureIntent(42)
            f.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
            runCurrent(); f.pipeline.cancelAndJoin()
            assertEquals(0, saves); assertEquals(null, f.pipeline.answer.value)
        }
    }

    @Test
    fun `local preview consumes one opt in and never calls cloud or speech`() = runTest {
        val f = fixture(allowed = false)
        f.pipeline.armLocalPreview()
        runCurrent()
        assertTrue(f.session.sentCommands.value.isEmpty())
        f.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = 42))
        runCurrent()
        f.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = 43))
        runCurrent()
        assertEquals(1, f.session.sentCommands.value.size)
        val jpeg = byteArrayOf(-1, -40, -1, -39)
        f.session.emitThumbnailFrame(fragment(42, 0, jpeg))
        runCurrent()
        val preview = f.pipeline.state.value as VisionNarrationState.LocalPreview
        assertEquals(42, preview.photoId)
        assertArrayEquals(jpeg, preview.jpeg)
        assertEquals(null, f.vision.lastImage)
        assertTrue(f.tts.synthesizedTexts.isEmpty())
        assertTrue(f.speaker.played.isEmpty())
        f.pipeline.handlePhotoCaptureIntent(43)
        runCurrent()
        assertEquals(1, f.session.sentCommands.value.size)
    }

    @Test
    fun `local preview expires and cancel removes consent`() = runTest {
        val f = fixture(allowed = false)
        f.pipeline.armLocalPreview()
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        f.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        assertTrue(f.session.sentCommands.value.isEmpty())
        f.pipeline.armLocalPreview()
        f.pipeline.cancel()
        f.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        assertTrue(f.session.sentCommands.value.isEmpty())
    }

    @Test
    fun `local preview shares retrieval deadline and non advancing stop`() = runTest {
        val f = fixture(allowed = false)
        f.pipeline.armLocalPreview()
        f.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        val first = fragment(42, 0, byteArrayOf(-1, -40, 0, 0))
        f.session.emitThumbnailFrame(first)
        runCurrent()
        f.session.emitThumbnailFrame(first)
        runCurrent()
        assertEquals(2, f.session.sentCommands.value.size)
        assertTrue(f.pipeline.state.value is VisionNarrationState.Failed)
        f.pipeline.armLocalPreview()
        f.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        advanceTimeBy(VisionNarrationPipeline.THUMBNAIL_TIMEOUT_MS)
        runCurrent()
        assertTrue(f.pipeline.state.value is VisionNarrationState.Failed)
        assertEquals(3, f.session.sentCommands.value.size)
        assertEquals(null, f.vision.lastImage)
    }

    private class FakeImageUnderstanding(
        var responseText: String = "A red coffee mug on a desk.",
        var shouldThrow: Boolean = false,
        var suspendForever: Boolean = false,
    ) : ImageUnderstanding {
        var lastImage: ImageRef? = null
        var cancelled = false
        var callCount = 0

        override suspend fun describe(image: ImageRef, prompt: String): VisionResponse {
            callCount++
            if (shouldThrow) throw IllegalStateException("Cloud vision network timeout")
            lastImage = image
            if (suspendForever) {
                try { awaitCancellation() } finally { cancelled = true }
            }
            return VisionResponse(
                description = responseText,
                provenance = AiProvenance(
                    providerId = "fake-provider",
                    modelId = "fake-model",
                    latencyMs = 150L,
                    residency = image.provenance.residency,
                ),
            )
        }
    }

    private class FakeSpeechSynthesizer(
        private val preflightResult: Result<Unit> = Result.success(Unit),
        private val synthesisFailure: Exception? = null,
    ) : SpeechSynthesizer, SpeechPreflight {
        val synthesizedTexts = mutableListOf<String>()
        var preflightCalls = 0
        val pcm = PcmChunk(
            samples = shortArrayOf(1, 2, 3),
            sampleRateHz = 16_000,
            provenance = Provenance(CaptureOrigin.USER_INITIATED, 123L),
        )

        override suspend fun check(voice: VoiceSpec): Result<Unit> {
            preflightCalls++
            return preflightResult
        }

        override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> {
            synthesizedTexts += text
            return synthesisFailure?.let { failure -> flow { throw failure } } ?: flowOf(pcm)
        }
    }

    private class FakeSpeakerSink(
        private val playbackFailure: Exception? = null,
        private val suspendForever: Boolean = false,
    ) : SpeakerSink {
        val played = mutableListOf<PcmChunk>()

        override suspend fun play(audio: Flow<PcmChunk>) {
            playbackFailure?.let { throw it }
            if (suspendForever) awaitCancellation()
            audio.toList(played)
        }
    }

    @Test
    fun `double press uses typed requests and plays synthesized narration`() = runTest {
        val fixture = fixture()
        fixture.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = 42))
        fixture.scope.runCurrent()

        assertEquals(1, fixture.session.sentCommands.value.size)
        assertEquals(Cy01CommandRisk.READ_ONLY, fixture.session.sentCommands.value.single().risk())

        val chunk0 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val chunk1 = byteArrayOf(0x00, 0x10, 0x4A, 0x46)
        val chunk2 = byteArrayOf(0x49, 0x46, 0xFF.toByte(), 0xD9.toByte())
        fixture.session.emitThumbnailFrame(fragment(42, 0, chunk0))
        fixture.scope.runCurrent()
        fixture.session.emitThumbnailFrame(fragment(42, 1, chunk1))
        fixture.scope.runCurrent()
        fixture.session.emitThumbnailFrame(fragment(42, 2, chunk2))
        fixture.scope.runCurrent()

        val completed = fixture.pipeline.state.value as VisionNarrationState.Completed
        assertEquals(42, completed.photoId)
        assertEquals("A red coffee mug on a desk.", completed.description)
        assertEquals(listOf(fixture.tts.pcm), fixture.speaker.played)
        assertEquals(listOf("A red coffee mug on a desk."), fixture.tts.synthesizedTexts)
        assertEquals(3, fixture.session.sentCommands.value.size)

        val image = requireNotNull(fixture.vision.lastImage)
        assertEquals(Residency.CLOUD_ALLOWED, image.provenance.residency)
        assertEquals(CaptureOrigin.CAPTURED_PHOTO, image.provenance.origin)
        assertArrayEquals(chunk0 + chunk1 + chunk2, image.bytes)
    }

    @Test
    fun `unavailable speech engine fails locally without calling image provider`() = runTest {
        val vision = FakeImageUnderstanding()
        val tts = FakeSpeechSynthesizer(
            preflightResult = Result.failure(
                IllegalStateException("Text-to-speech engine unavailable: init status -1"),
            ),
        )
        val fixture = fixture(vision = vision, tts = tts)

        fixture.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        fixture.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()

        val failed = fixture.pipeline.state.value as VisionNarrationState.Failed
        assertEquals(0, vision.callCount)
        assertEquals(1, tts.preflightCalls)
        assertTrue(failed.reason.contains("Text-to-speech engine unavailable"))
        assertEquals(null, failed.description)
    }

    @Test
    fun `description remains visible when speech synthesis fails`() = runTest {
        val tts = FakeSpeechSynthesizer(
            synthesisFailure = IllegalStateException("Synthesis failed: test failure"),
        )
        val fixture = fixture(tts = tts)

        fixture.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        fixture.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()

        val failed = fixture.pipeline.state.value as VisionNarrationState.Failed
        assertEquals("A red coffee mug on a desk.", failed.description)
        assertTrue(failed.reason.contains("Synthesis failed"))
        assertTrue(visionStatusText(failed).contains("A red coffee mug on a desk."))
        assertTrue(visionStatusText(failed).contains("Synthesis failed"))
    }

    @Test
    fun `description remains visible when playback fails`() = runTest {
        val speaker = FakeSpeakerSink(
            playbackFailure = IllegalStateException("Speaker route unavailable"),
        )
        val fixture = fixture(speaker = speaker)

        fixture.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        fixture.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()

        val failed = fixture.pipeline.state.value as VisionNarrationState.Failed
        assertEquals("A red coffee mug on a desk.", failed.description)
        assertTrue(failed.reason.contains("Speaker route unavailable"))
        assertTrue(visionStatusText(failed).contains("A red coffee mug on a desk."))
        assertTrue(visionStatusText(failed).contains("Speaker route unavailable"))
    }

    @Test
    fun `non advancing response stops without another request`() = runTest {
        val fixture = fixture()
        fixture.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = 42))
        fixture.scope.runCurrent()
        val first = fragment(42, 0, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0))

        fixture.session.emitThumbnailFrame(first)
        fixture.scope.runCurrent()
        assertEquals(2, fixture.session.sentCommands.value.size)
        fixture.session.emitThumbnailFrame(first)
        fixture.scope.runCurrent()

        assertEquals(2, fixture.session.sentCommands.value.size)
        assertTrue(fixture.pipeline.state.value is VisionNarrationState.Failed)
    }

    @Test
    fun `empty no-photo response stops after initial request`() = runTest {
        val fixture = fixture()
        fixture.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = 42))
        fixture.scope.runCurrent()
        fixture.session.emitThumbnailFrame(fragment(0, 0, byteArrayOf()))
        fixture.scope.runCurrent()

        assertEquals(1, fixture.session.sentCommands.value.size)
        assertTrue(fixture.pipeline.state.value is VisionNarrationState.Failed)
    }

    @Test
    fun `missing photo id does not issue a thumbnail request`() = runTest {
        val fixture = fixture()
        fixture.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = null))
        fixture.scope.runCurrent()

        assertTrue(fixture.session.sentCommands.value.isEmpty())
        assertTrue(fixture.pipeline.state.value is VisionNarrationState.Failed)
    }

    @Test
    fun `late frame from prior photo is ignored before binding new assembler`() = runTest {
        val fixture = fixture()
        fixture.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = 42))
        fixture.scope.runCurrent()
        fixture.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = 43))
        fixture.scope.runCurrent()

        fixture.session.emitThumbnailFrame(
            fragment(42, 0, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0)),
        )
        fixture.scope.runCurrent()
        assertEquals(2, fixture.session.sentCommands.value.size)
        assertTrue(fixture.pipeline.state.value is VisionNarrationState.AssemblingThumbnail)

        fixture.session.emitThumbnailFrame(
            fragment(43, 0, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())),
        )
        fixture.scope.runCurrent()
        assertTrue(fixture.pipeline.state.value is VisionNarrationState.Completed)
    }

    @Test
    fun `typed send rejection fails visibly`() = runTest {
        val fixture = fixture()
        fixture.session.sendResult = SendResult.Rejected("not connected")
        fixture.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = 9))
        fixture.scope.runCurrent()

        val failed = fixture.pipeline.state.value as VisionNarrationState.Failed
        assertTrue(failed.reason.contains("not connected"))
    }

    @Test
    fun `fragment chase stops at local request limit`() = runTest {
        val fixture = fixture()
        fixture.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = 42))
        fixture.scope.runCurrent()

        repeat(VisionNarrationPipeline.MAX_FRAGMENT_REQUESTS) { index ->
            fixture.session.emitThumbnailFrame(
                fragment(
                    photoId = 42,
                    index = index,
                    chunk = if (index == 0) {
                        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0)
                    } else {
                        byteArrayOf(index.toByte())
                    },
                ),
            )
            fixture.scope.runCurrent()
        }

        assertEquals(VisionNarrationPipeline.MAX_FRAGMENT_REQUESTS, fixture.session.sentCommands.value.size)
        assertTrue(fixture.pipeline.state.value is VisionNarrationState.Failed)
    }

    @Test
    fun `vision failure transitions to failed`() = runTest {
        val fixture = fixture(vision = FakeImageUnderstanding(shouldThrow = true))
        fixture.router.routeGesture(GlassesGesture.TopButtonDoublePress(photoId = 99))
        fixture.scope.runCurrent()
        fixture.session.emitThumbnailFrame(
            fragment(99, 0, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())),
        )
        fixture.scope.runCurrent()

        val failed = fixture.pipeline.state.value as VisionNarrationState.Failed
        assertEquals(99, failed.photoId)
        assertTrue(failed.reason.contains("Cloud vision network timeout"))
    }

    @Test
    fun `disabled cloud permission prevents thumbnail writes`() = runTest {
        val fixture = fixture(allowed = false)
        fixture.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        assertTrue(fixture.session.sentCommands.value.isEmpty())
        assertTrue(fixture.pipeline.state.value is VisionNarrationState.Failed)
    }

    @Test
    fun `silent thumbnail times out and late frame cannot restart narration`() = runTest {
        val fixture = fixture()
        fixture.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        advanceTimeBy(VisionNarrationPipeline.THUMBNAIL_TIMEOUT_MS)
        runCurrent()
        assertTrue((fixture.pipeline.state.value as VisionNarrationState.Failed).reason.contains("timed out"))
        fixture.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()
        assertTrue(fixture.speaker.played.isEmpty())
        assertEquals(1, fixture.session.sentCommands.value.size)
    }

    @Test
    fun `disconnect cancels active capture`() = runTest {
        val fixture = fixture()
        fixture.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        fixture.session.emitState(Cy01ConnectionState.Idle)
        runCurrent()
        assertTrue((fixture.pipeline.state.value as VisionNarrationState.Failed).reason.contains("disconnected"))
        fixture.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()
        assertTrue(fixture.speaker.played.isEmpty())
    }

    @Test
    fun `empty description is a failure not successful silence`() = runTest {
        val fixture = fixture(vision = FakeImageUnderstanding(responseText = ""))
        fixture.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        fixture.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()
        assertTrue(fixture.pipeline.state.value is VisionNarrationState.Failed)
        assertTrue(fixture.speaker.played.isEmpty())
    }

    @Test
    fun `stalled provider times out and is cancelled`() = runTest {
        val vision = FakeImageUnderstanding(suspendForever = true)
        val fixture = fixture(vision)
        fixture.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        fixture.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()
        assertTrue(fixture.pipeline.state.value is VisionNarrationState.AnalyzingScene)
        advanceTimeBy(VisionNarrationPipeline.NARRATION_TIMEOUT_MS)
        runCurrent()
        assertTrue(vision.cancelled)
        assertTrue((fixture.pipeline.state.value as VisionNarrationState.Failed).reason.contains("timed out"))
        assertTrue(fixture.speaker.played.isEmpty())
    }

    @Test
    fun `user cancellation stops in flight provider without narration`() = runTest {
        val vision = FakeImageUnderstanding(suspendForever = true)
        val fixture = fixture(vision)
        fixture.pipeline.handlePhotoCaptureIntent(42)
        runCurrent()
        fixture.session.emitThumbnailFrame(fragment(42, 0, byteArrayOf(-1, -40, -1, -39)))
        runCurrent()
        fixture.pipeline.cancel()
        runCurrent()
        assertTrue(vision.cancelled)
        assertTrue(fixture.pipeline.state.value is VisionNarrationState.Failed)
        assertTrue(fixture.speaker.played.isEmpty())
    }

    private fun TestScope.fixture(
        vision: FakeImageUnderstanding = FakeImageUnderstanding(),
        allowed: Boolean = true,
        tts: FakeSpeechSynthesizer = FakeSpeechSynthesizer(),
        speaker: FakeSpeakerSink = FakeSpeakerSink(),
        save: suspend (Int, ImageRef, String, VisionResponse, Long, Long) -> Long? = { _, _, _, _, _, _ -> null },
    ): Fixture {
        val scope = this
        val router = DefaultGestureRouter()
        val session = FakeCy01Session(initialState = Cy01ConnectionState.Ready(517, 0))
        val pipeline = VisionNarrationPipeline(
            gestureRouter = router,
            session = session,
            imageUnderstanding = vision,
            speechPreflight = tts,
            speechSynthesizer = tts,
            speakerSink = speaker,
            scope = backgroundScope,
            timeProvider = { 456L },
            captureAllowed = { allowed },
            saveAnswer = save,
        )
        scope.runCurrent()
        return Fixture(
            scope = scope,
            router = router,
            session = session,
            vision = vision,
            tts = tts,
            speaker = speaker,
            pipeline = pipeline,
        )
    }

    private data class Fixture(
        val scope: TestScope,
        val router: DefaultGestureRouter,
        val session: FakeCy01Session,
        val vision: FakeImageUnderstanding,
        val tts: FakeSpeechSynthesizer,
        val speaker: FakeSpeakerSink,
        val pipeline: VisionNarrationPipeline,
    )

    private fun fragment(photoId: Int, index: Int, chunk: ByteArray): Cy01Frame {
        val payload = ByteBuffer.allocate(5 + chunk.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x01.toByte())
            .putShort(photoId.toShort())
            .putShort(index.toShort())
            .put(chunk)
            .array()
        return Cy01FrameCodec.decode(Cy01FrameCodec.encode(0xFD, payload))
    }
}
