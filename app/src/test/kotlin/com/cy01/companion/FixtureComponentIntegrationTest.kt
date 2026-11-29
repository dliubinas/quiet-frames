package com.cy01.companion

import android.app.Application
import androidx.room.Room
import com.cy01.ai.TranscriptChunk
import com.cy01.companion.fake.FakeSpeechRecognizer
import com.cy01.companion.voice.VoiceModeController
import com.cy01.data.db.Cy01Database
import com.cy01.fixtures.FixtureGattLink
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.DefaultGestureRouter
import com.cy01.link.DisconnectCause
import com.cy01.link.GattLink
import com.cy01.link.MediaControlIntent
import com.cy01.link.OpusMicrophoneSource
import com.cy01.link.SendResult
import com.cy01.link.SilentOpusDecoders
import com.cy01.link.session.Cy01LinkException
import com.cy01.link.session.Cy01SessionImpl
import com.cy01.link.session.ReconnectPolicy
import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Residency
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01CommandRisk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Offline integration of explicitly constructed components using stand-ins for hardware recordings.
 *
 * This bypasses Cy01Application, Android Bluetooth, real Opus decoding and speech recognition.
 * Room uses an unencrypted in-memory database: these tests cover the schema/FTS, not encryption.
 * The input follows layouts observed on hardware. Silence and scripted text are test doubles,
 * not evidence of intelligible audio, successful recognition or the installed app's wiring.
 * Covered paths:
 *   1. [SAFE_QUERIES_FIXTURE] (`safe-query-responses.ndjson`):
 *      GATT link write verification -> GATT notification reassembly -> protocol decoding ->
 *      domain events -> telemetry updates (volume telemetry does not become a gesture).
 *   2. [MIC_BURST_FIXTURE] (`microphone-burst-start-to-stop.ndjson`):
 *      fixture link -> Cy01Session flow split -> silent Opus seam -> scripted recognizer ->
 *      in-memory Room FTS4, plus gesture routing (voice capture intent).
 *   3. [PHOTO_THUMBNAIL_FIXTURE] (`recognition-photo-thumbnail-384x288.ndjson`):
 *      GATT link -> recognition photo report -> gesture routing (photo capture intent with photoId).
 *      This stops at the intent: thumbnail retrieval, vision inference and playback are not covered.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FixtureComponentIntegrationTest {

    private val dispatcher = UnconfinedTestDispatcher()
    lateinit var database: Cy01Database

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            Cy01Database::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `replay safe queries trace through GATT link, telemetry and gesture router`() = runTest(dispatcher) {
        val link = FixtureGattLink.fromResource(SAFE_QUERIES_FIXTURE)
        val persistentLink = PersistentGattLink(link)
        val session = createSession(connectOnce { persistentLink })
        val gestureRouter = DefaultGestureRouter(bleEvents = session.events)

        val collectedEvents = mutableListOf<Cy01DomainEvent>()
        backgroundScope.launch { session.events.collect { collectedEvents.add(it) } }

        val routedIntents = mutableListOf<MediaControlIntent>()
        backgroundScope.launch { gestureRouter.intents.collect { routedIntents.add(it) } }

        try {
            session.start()
            session.state.first { it is Cy01ConnectionState.Ready }

            // Send all 4 safe queries. FixtureGattLink verifies each byte sequence matches the fixture.
            assertEquals(SendResult.Sent, session.send(Cy01CommandFactory.batteryQueryCommand()))
            assertEquals(SendResult.Sent, session.send(Cy01CommandFactory.deviceInfoQueryCommand()))
            assertEquals(SendResult.Sent, session.send(Cy01CommandFactory.mediaCountsQueryCommand()))
            assertEquals(SendResult.Sent, session.send(Cy01CommandFactory.volumeQueryCommand()))

            assertTrue("All recorded writes in safe-queries fixture must be satisfied", link.allRecordedWritesConsumed())

            // Verify telemetry state updated accurately from the stand-in device responses
            val telemetry = session.telemetry.value
            assertEquals(100, telemetry.batteryPercent)
            assertEquals(false, telemetry.charging)
            assertEquals(7, telemetry.photos)
            assertEquals(2, telemetry.videos)
            assertEquals(4, telemetry.recordings)
            assertEquals(11, telemetry.musicVolume)

            // Verify domain events arrived intact
            assertTrue(collectedEvents.any { it is Cy01DomainEvent.BatteryReport && it.percent == 100 })
            assertTrue(collectedEvents.any { it is Cy01DomainEvent.DeviceInfo && it.hardware == "DEMO_HW_1.0" })
            assertTrue(collectedEvents.any { it is Cy01DomainEvent.MediaCounts && it.photos == 7 })
            assertTrue(collectedEvents.any { it is Cy01DomainEvent.VolumeReport && it.music == 11 })

            // VolumeReport is sticky telemetry, not evidence that a person made a gesture.
            assertTrue(routedIntents.none { it is MediaControlIntent.AdjustVolume })
        } finally {
            session.stop()
        }
    }

    @Test
    fun `replay microphone frames through silent decoder, scripted recognizer, Room FTS and gestures`() = runTest(dispatcher) {
        val link = FixtureGattLink.fromResource(MIC_BURST_FIXTURE)
        val session = createSession(connectOnce { link })

        // 1. Silent decoder exercises frame delivery, not Opus decoding quality.
        val opusSource = OpusMicrophoneSource(
            session = session,
            decoders = SilentOpusDecoders,
            origin = CaptureOrigin.AMBIENT,
        )

        // 2. ASR engine: FakeSpeechRecognizer configured to produce transcription upon receiving 20 frames
        val script = listOf(
            TranscriptChunk(
                text = "describe the scene in front of me",
                isFinal = true,
                startMs = 100L,
                endMs = 900L,
            ),
        )
        val recognizer = FakeSpeechRecognizer(
            script = script,
            audioChunksPerTranscript = 20,
        )

        // 3. VoiceModeController wiring Room FTS UtteranceDao
        val utteranceDao = database.utteranceDao()
        val voiceController = VoiceModeController(
            microphone = opusSource,
            recognizer = recognizer,
            utteranceDao = utteranceDao,
            scope = backgroundScope,
        )

        // 4. Gesture router observing session.events
        val gestureRouter = DefaultGestureRouter(bleEvents = session.events)
        val capturedIntents = mutableListOf<MediaControlIntent>()
        backgroundScope.launch { gestureRouter.intents.collect { capturedIntents.add(it) } }

        val collectedPcm = mutableListOf<PcmChunk>()
        backgroundScope.launch { opusSource.open().collect { collectedPcm.add(it) } }

        val collectedDomainEvents = mutableListOf<Cy01DomainEvent>()
        backgroundScope.launch { session.events.collect { collectedDomainEvents.add(it) } }

        try {
            // Start voice mode capture before session starts
            voiceController.setVoiceMode(true)

            // Start session to replay the generated burst
            session.start()

            // A. Verify GATT -> Session domain event sequence
            assertTrue("MicrophoneStarted event should be emitted", collectedDomainEvents.any { it is Cy01DomainEvent.MicrophoneStarted })
            assertTrue("MicrophoneStopped event should be emitted", collectedDomainEvents.any { it is Cy01DomainEvent.MicrophoneStopped })

            // B. Forty generated packets produce forty placeholder PCM chunks, all silent.
            assertEquals("Generated burst carries 40 Opus frames", 40, collectedPcm.size)
            assertTrue(collectedPcm.all { chunk -> chunk.samples.all { it == 0.toShort() } })

            // C. Verify scripted text reached Room FTS; no speech was recognised from the recording.
            // 40 frames at 20 frames per transcript yielded 2 utterances; wait until both are committed.
            val allUtterances = utteranceDao.observeAll().first { it.size == 2 }
            assertEquals(2, allUtterances.size)
            val inserted = allUtterances.first()
            assertEquals("describe the scene in front of me", inserted.text)
            assertEquals(CaptureOrigin.AMBIENT.name, inserted.captureOrigin)
            assertEquals(Residency.ON_DEVICE_ONLY.name, inserted.residency)

            // D. Verify Full-Text Search indexing over SQLite FTS4
            val searchResults = utteranceDao.searchSanitized("scene").first { it.size == 2 }
            assertEquals(2, searchResults.size)
            assertEquals("describe the scene in front of me", searchResults.first().text)

            val prefixResults = utteranceDao.searchSanitized("front*").first { it.size == 2 }
            assertEquals(2, prefixResults.size)
            assertTrue(prefixResults.all { it.text.contains("front") })

            // E. Verify Gesture Router mapped MicrophoneStarted into TriggerVoiceCapture
            assertTrue(
                "TriggerVoiceCapture intent must be routed from top button press",
                capturedIntents.any { it is MediaControlIntent.TriggerVoiceCapture },
            )

        } finally {
            session.stop()
            voiceController.close()
        }
    }

    @Test
    fun `replay recognition photo trace through GATT link and gesture router`() = runTest(dispatcher) {
        val link = FixtureGattLink.fromResource(PHOTO_THUMBNAIL_FIXTURE)
        val session = createSession(connectOnce { link })
        val gestureRouter = DefaultGestureRouter(bleEvents = session.events)

        val capturedIntents = mutableListOf<MediaControlIntent>()
        backgroundScope.launch { gestureRouter.intents.collect { capturedIntents.add(it) } }

        try {
            session.start()

            // Verify RecognitionPhotoReady(66) maps to TriggerPhotoCapture(photoId=66)
            assertTrue(
                "TriggerPhotoCapture intent with photoId=25 must be routed",
                capturedIntents.any { it is MediaControlIntent.TriggerPhotoCapture && it.photoId == 66 },
            )
        } finally {
            session.stop()
        }
    }

    private fun TestScope.createSession(
        connect: suspend (Boolean) -> Result<GattLink>,
    ) = Cy01SessionImpl(
        scope = backgroundScope,
        connect = connect,
        policy = ReconnectPolicy(),
        clock = { testScheduler.currentTime },
        permittedRisks = setOf(Cy01CommandRisk.READ_ONLY),
    )

    private fun connectOnce(link: () -> GattLink): suspend (Boolean) -> Result<GattLink> {
        var served = false
        return {
            if (served) {
                Result.failure(Cy01LinkException(DisconnectCause.LocalRequest))
            } else {
                served = true
                Result.success(link())
            }
        }
    }

    private class PersistentGattLink(private val delegate: GattLink) : GattLink by delegate {
        override val notifications: Flow<ByteArray> = flow {
            emitAll(delegate.notifications)
            awaitCancellation()
        }
    }

    private companion object {
        const val SAFE_QUERIES_FIXTURE = "fixtures/safe-query-responses.ndjson"
        const val MIC_BURST_FIXTURE = "fixtures/microphone-burst-start-to-stop.ndjson"
        const val PHOTO_THUMBNAIL_FIXTURE = "fixtures/recognition-photo-thumbnail-384x288.ndjson"
    }
}
