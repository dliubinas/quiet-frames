package com.cy01.companion.vision

import com.cy01.ai.AiProvenance
import com.cy01.ai.ImageUnderstanding
import com.cy01.ai.SpeechPreflight
import com.cy01.ai.SpeechSynthesizer
import com.cy01.ai.VisionResponse
import com.cy01.ai.VoiceSpec
import com.cy01.fixtures.RecordedSession
import com.cy01.link.DefaultGestureRouter
import com.cy01.link.GattLink
import com.cy01.link.SpeakerSink
import com.cy01.link.WriteResult
import com.cy01.link.session.Cy01LinkException
import com.cy01.link.session.Cy01SessionImpl
import com.cy01.link.session.ReconnectPolicy
import com.cy01.model.CaptureOrigin
import com.cy01.model.ImageRef
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import com.cy01.model.Residency
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01CommandRisk
import com.cy01.protocol.Cy01Frame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline integration of the production session, gesture router and vision path.
 * The generated thumbnail follows the observed BLE layout. Vision and PCM are scripted test doubles.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VisionFixtureIntegrationTest {
    @Test
    fun `generated thumbnail fixture narrates through bounded read-only path`() = runTest {
        val recording = RecordedSession.loadResource(THUMBNAIL_FIXTURE)
        val fixture = CausalFixtureLink(recording)
        val session = Cy01SessionImpl(
            scope = backgroundScope,
            connect = connectOnce { fixture },
            policy = ReconnectPolicy(),
            clock = { testScheduler.currentTime },
            pause = {},
        )
        val router = DefaultGestureRouter(bleEvents = session.events)
        val observedFrames = mutableListOf<Cy01Frame>()
        backgroundScope.launch { session.thumbnailFrames.collect { observedFrames += it } }
        val vision = ScriptedVision()
        val synthesizer = ScriptedSynthesizer()
        val speaker = RecordingSpeakerSink()
        val pipeline = VisionNarrationPipeline(
            gestureRouter = router,
            session = session,
            imageUnderstanding = vision,
            speechPreflight = SpeechPreflight { Result.success(Unit) },
            speechSynthesizer = synthesizer,
            speakerSink = speaker,
            scope = backgroundScope,
            timeProvider = { 1_000L },
        )

        try {
            runCurrent() // Subscribe non-replaying gesture collectors before the first notification.
            session.start()
            runCurrent()

            assertEquals(
                VisionNarrationState.Completed(photoId = 66, description = SCRIPTED_TEXT),
                pipeline.state.value,
            )
            val image = requireNotNull(vision.image)
            assertEquals(24_984, image.bytes.size)
            assertEquals("image/jpeg", image.mimeType)
            assertEquals(CaptureOrigin.CAPTURED_PHOTO, image.provenance.origin)
            assertEquals(Residency.CLOUD_ALLOWED, image.provenance.residency)
            assertEquals(0xFF.toByte(), image.bytes.first())
            assertEquals(0xD8.toByte(), image.bytes[1])
            assertEquals(0xFF.toByte(), image.bytes[image.bytes.lastIndex - 1])
            assertEquals(0xD9.toByte(), image.bytes.last())
            assertEquals(25, observedFrames.size)
            val expectedJpeg = observedFrames
                .sortedBy { fragmentIndex(it) }
                .flatMap { it.payload().drop(5) }
                .toByteArray()
            assertArrayEquals(expectedJpeg, image.bytes)
            val decoded = requireNotNull(ImageIO.read(ByteArrayInputStream(image.bytes)))
            assertEquals(384 to 288, decoded.width to decoded.height)
            assertEquals(listOf(SCRIPTED_TEXT), synthesizer.texts)
            assertEquals(listOf(synthesizer.pcm), speaker.played)

            // CausalFixtureLink checks byte equality; this additionally proves the
            // complete typed command sequence and the local 64-request bound.
            assertEquals(25, recording.writes.size)
            recording.writes.forEachIndexed { index, write ->
                val command = Cy01CommandFactory.thumbnailFragmentQueryCommand(index)
                assertEquals(Cy01CommandRisk.READ_ONLY, command.risk())
                assertArrayEquals(
                    command.frame(),
                    write.bytes(),
                )
            }
            assertTrue(fixture.allRecordedWritesConsumed())
            assertTrue(25 <= VisionNarrationPipeline.MAX_FRAGMENT_REQUESTS)
        } finally {
            session.stop()
        }
    }

    private fun fragmentIndex(frame: Cy01Frame): Int =
        (frame.payload()[3].toInt() and 0xFF) or
            ((frame.payload()[4].toInt() and 0xFF) shl 8)

    /** Releases each recorded response only after its causally preceding query write. */
    private class CausalFixtureLink(private val recording: RecordedSession) : GattLink {
        private val replies = MutableSharedFlow<List<ByteArray>>(extraBufferCapacity = 1)
        private var writeIndex = 0
        private val responseChunks = recording.notifies.drop(1).fold(mutableListOf<MutableList<ByteArray>>()) { groups, notify ->
            if (notify.bytes().firstOrNull() == 0xBC.toByte()) groups.add(mutableListOf())
            groups.last().add(notify.bytes())
            groups
        }

        init { require(responseChunks.size == recording.writes.size) }

        override val mtu = kotlinx.coroutines.flow.MutableStateFlow(recording.meta.mtu)
        override val notifications: Flow<ByteArray> = flow {
            emit(recording.notifies.first().bytes())
            replies.collect { chunks -> chunks.forEach { emit(it) } }
        }

        override suspend fun write(bytes: ByteArray): WriteResult {
            val expected = recording.writes.getOrNull(writeIndex)
                ?: throw AssertionError("unexpected extra thumbnail query at index $writeIndex")
            assertArrayEquals(expected.bytes(), bytes)
            replies.emit(responseChunks[writeIndex])
            writeIndex++
            return WriteResult.Success
        }

        override fun close() = Unit
        fun allRecordedWritesConsumed() = writeIndex == recording.writes.size
    }

    private fun connectOnce(link: () -> GattLink): suspend (Boolean) -> Result<GattLink> {
        var served = false
        return {
            if (served) Result.failure(Cy01LinkException(com.cy01.link.DisconnectCause.LocalRequest))
            else { served = true; Result.success(link()) }
        }
    }

    private class ScriptedVision : ImageUnderstanding {
        var image: ImageRef? = null
        override suspend fun describe(image: ImageRef, prompt: String): VisionResponse {
            this.image = image
            return VisionResponse(
                SCRIPTED_TEXT,
                AiProvenance("scripted-offline", "fixture", 0, image.provenance.residency),
            )
        }
    }

    private class ScriptedSynthesizer : SpeechSynthesizer {
        val texts = mutableListOf<String>()
        val pcm = PcmChunk(shortArrayOf(7, -3, 11), provenance = Provenance(CaptureOrigin.USER_INITIATED, 2L))
        override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> {
            texts += text
            return flowOf(pcm)
        }
    }

    private class RecordingSpeakerSink : SpeakerSink {
        val played = mutableListOf<PcmChunk>()
        override suspend fun play(audio: Flow<PcmChunk>) { audio.toList(played) }
    }

    private companion object {
        const val THUMBNAIL_FIXTURE = "fixtures/recognition-photo-thumbnail-384x288.ndjson"
        const val SCRIPTED_TEXT = "A scripted offline scene description."
    }
}
