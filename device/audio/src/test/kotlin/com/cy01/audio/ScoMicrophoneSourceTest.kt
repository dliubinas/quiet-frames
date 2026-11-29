package com.cy01.audio

import com.cy01.link.MicQuality
import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Residency
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoMicrophoneSourceTest {

    private fun TestScope.source(
        origin: CaptureOrigin = CaptureOrigin.AMBIENT,
        routeArbiter: FakeAudioRouteArbiter = FakeAudioRouteArbiter(),
        focusGateway: FakeAudioFocusGateway = FakeAudioFocusGateway(),
        recorder: MicRecorder = FakeMicRecorder(chunks = listOf(shortArrayOf(1, 2, 3))),
    ) = ScoMicrophoneSource(
        origin = origin,
        routeArbiter = routeArbiter,
        focusGateway = focusGateway,
        recorderFactory = MicRecorderFactory { recorder },
        // The whole point of flowOn(Dispatchers.IO) in production is to move a
        // *blocking* read call off the caller's dispatcher. Tests don't need
        // that hop -- FakeMicRecorder.read never blocks -- so running
        // unconfined keeps these tests fast and deterministic under runTest's
        // virtual time instead of racing against a real IO dispatcher.
        // Must share runTest's scheduler: an UnconfinedTestDispatcher built with
        // no argument creates its own, and mixing the two is rejected outright.
        dispatcher = UnconfinedTestDispatcher(testScheduler),
        nowEpochMs = { 1_000L },
    )

    @Test
    fun `unknown actual input never reaches the PCM consumer`() = runTest {
        val recorder = FakeMicRecorder(chunks = listOf(shortArrayOf(10, 20)), input = null)
        val arbiter = FakeAudioRouteArbiter()
        val focus = FakeAudioFocusGateway()
        val received = mutableListOf<PcmChunk>()

        val failure = runCatching {
            source(recorder = recorder, routeArbiter = arbiter, focusGateway = focus)
                .open().take(1).collect { received += it }
        }.exceptionOrNull()

        assertTrue(failure is ScoMicrophoneException.InputRouteUnverified)
        assertTrue(received.isEmpty())
        assertEquals(0, recorder.chunksServed)
        assertEquals(1, recorder.stopCount)
        assertEquals(1, recorder.releaseCount)
        assertEquals(1, arbiter.releaseCount)
        assertEquals(1, focus.abandonCount)
    }

    @Test
    fun `phone BLE and output-only routes are refused before reading`() = runTest {
        val invalidInputs = listOf(
            RecordingInput(18, RouteDeviceType.OTHER, isSource = true),
            RecordingInput(42, RouteDeviceType.BLE_HEADSET, isSource = true),
            RecordingInput(37, RouteDeviceType.BLUETOOTH_SCO, isSource = false),
        )
        for (input in invalidInputs) {
            val recorder = FakeMicRecorder(chunks = listOf(shortArrayOf(10)), input = input)
            val received = mutableListOf<PcmChunk>()
            val failure = runCatching {
                source(recorder = recorder).open().take(1).collect { received += it }
            }.exceptionOrNull()

            assertTrue("Refuse $input", failure is ScoMicrophoneException.InputRouteUnverified)
            assertTrue(received.isEmpty())
            assertEquals(0, recorder.chunksServed)
            assertEquals(1, recorder.releaseCount)
        }
    }

    @Test
    fun `input changes during a read discard that read and release all resources`() = runTest {
        val changedInputs = listOf(
            null,
            RecordingInput(18, RouteDeviceType.OTHER, isSource = true),
            FakeMicRecorder.SCO_INPUT.copy(deviceId = 99),
            FakeMicRecorder.SCO_INPUT.copy(routingRevision = 2),
        )
        for (changedInput in changedInputs) {
            val recorder = FakeMicRecorder(chunks = listOf(shortArrayOf(10, 20)))
            recorder.afterRead = { recorder.input = changedInput }
            val arbiter = FakeAudioRouteArbiter()
            val focus = FakeAudioFocusGateway()
            val received = mutableListOf<PcmChunk>()
            val failure = runCatching {
                source(recorder = recorder, routeArbiter = arbiter, focusGateway = focus)
                    .open().take(1).collect { received += it }
            }.exceptionOrNull()

            assertTrue(failure is ScoMicrophoneException.InputRouteChanged)
            failure as ScoMicrophoneException.InputRouteChanged
            assertEquals("BLUETOOTH_SCO(id=41,revision=0)", failure.expectedRoute)
            assertEquals(changedInput?.let { "${it.type.name}(id=${it.deviceId},revision=${it.routingRevision})" } ?: "unknown", failure.observedRoute)
            assertTrue("The affected read must not reach ASR", received.isEmpty())
            assertEquals(1, recorder.chunksServed)
            assertEquals(1, recorder.stopCount)
            assertEquals(1, recorder.releaseCount)
            assertEquals(1, arbiter.releaseCount)
            assertEquals(1, focus.abandonCount)
        }
    }

    @Test
    fun `an input lost before the read is not read at all`() = runTest {
        val native = FakeMicRecorder(chunks = listOf(shortArrayOf(10)))
        val recorder = object : MicRecorder by native {
            override fun routedInput(): RecordingInput? {
                val observed = native.input
                native.input = null // routing notification arrives after the initial observation
                return observed
            }
        }
        val received = mutableListOf<PcmChunk>()
        val failure = runCatching {
            source(recorder = recorder).open().take(1).collect { received += it }
        }.exceptionOrNull()

        assertTrue(failure is ScoMicrophoneException.InputRouteChanged)
        failure as ScoMicrophoneException.InputRouteChanged
        assertEquals("unknown", failure.observedRoute)
        assertTrue(received.isEmpty())
        assertEquals(0, native.chunksServed)
        assertEquals(1, native.releaseCount)
    }

    @Test
    fun `reports the fixed narrowband SCO contract`() = runTest {
        val source = source()

        assertEquals(MicQuality.NARROWBAND_SCO, source.quality)
        assertTrue(source.requiresForegroundMicType)
    }

    @Test
    fun `every emitted chunk is 16 kHz mono regardless of recorder buffer size`() = runTest {
        val recorder = FakeMicRecorder(chunks = listOf(shortArrayOf(1, 2, 3, 4, 5)))
        val chunks = source(recorder = recorder).open().take(1).toList()

        val chunkOut = chunks.single()
        assertEquals(PcmChunk.SAMPLE_RATE_HZ, chunkOut.sampleRateHz)
        assertEquals(1, chunkOut.channels)
        assertEquals(listOf<Short>(1, 2, 3, 4, 5), chunkOut.samples.toList())
    }

    @Test
    fun `tags chunks with the caller-supplied origin, not an assumed one`() = runTest {
        val ambientChunk = source(origin = CaptureOrigin.AMBIENT).open().take(1).toList().single()
        assertEquals(CaptureOrigin.AMBIENT, ambientChunk.provenance.origin)
        assertEquals(Residency.ON_DEVICE_ONLY, ambientChunk.provenance.residency)

        val userInitiatedChunk = source(origin = CaptureOrigin.USER_INITIATED).open().take(1).toList().single()
        assertEquals(CaptureOrigin.USER_INITIATED, userInitiatedChunk.provenance.origin)
    }

    @Test
    fun `stamps the capture time supplied by the clock`() = runTest {
        val chunk = source().open().take(1).toList().single()
        assertEquals(1_000L, chunk.provenance.capturedAtEpochMs)
    }

    @Test
    fun `acquires the communication route with a stable reason and releases it after collection`() = runTest {
        val arbiter = FakeAudioRouteArbiter()
        // Two chunks for take(2): the default fake serves one, so asking for two
        // would wait forever for an element the recorder never produces.
        val recorder = FakeMicRecorder(chunks = listOf(shortArrayOf(1), shortArrayOf(2)))
        source(routeArbiter = arbiter, recorder = recorder).open().take(2).toList()
        advanceUntilIdle()

        assertEquals(1, arbiter.acquireCount)
        assertEquals(1, arbiter.releaseCount)
        assertEquals("sco-microphone-capture", arbiter.lastReason)
    }

    @Test
    fun `requests audio focus before capturing and abandons it after`() = runTest {
        val focus = FakeAudioFocusGateway()
        val recorder = FakeMicRecorder(chunks = listOf(shortArrayOf(1), shortArrayOf(2)))
        source(focusGateway = focus, recorder = recorder).open().take(2).toList()
        advanceUntilIdle()

        assertEquals(1, focus.requestCount)
        assertEquals(1, focus.abandonCount)
    }

    @Test
    fun `starts and releases the recorder around collection`() = runTest {
        val recorder = FakeMicRecorder(chunks = listOf(shortArrayOf(1), shortArrayOf(2)))
        source(recorder = recorder).open().take(2).toList()
        advanceUntilIdle()

        assertEquals(1, recorder.startCount)
        assertEquals(1, recorder.stopCount)
        assertEquals(1, recorder.releaseCount)
    }

    @Test
    fun `denied audio focus fails typed without ever touching the route or recorder`() = runTest {
        val arbiter = FakeAudioRouteArbiter()
        val recorder = FakeMicRecorder(chunks = listOf(shortArrayOf(1)))
        val focus = FakeAudioFocusGateway(grantFocus = false)

        val failure = runCatching {
            source(routeArbiter = arbiter, focusGateway = focus, recorder = recorder).open().toList()
        }.exceptionOrNull()

        assertTrue(failure is ScoMicrophoneException.AudioFocusDenied)
        assertEquals(0, arbiter.acquireCount)
        assertEquals(0, recorder.startCount)
    }

    @Test
    fun `a recorder that fails to initialise fails typed and still releases focus and the route`() = runTest {
        val arbiter = FakeAudioRouteArbiter()
        val focus = FakeAudioFocusGateway()
        val recorder = FakeMicRecorder(initializes = false)

        val failure = runCatching {
            source(routeArbiter = arbiter, focusGateway = focus, recorder = recorder).open().toList()
        }.exceptionOrNull()

        assertTrue(failure is ScoMicrophoneException.RecorderFailedToInitialize)
        assertEquals(1, arbiter.releaseCount)
        assertEquals(1, focus.abandonCount)
        assertEquals(1, recorder.releaseCount)
    }

    /**
     * `take(n)` stops a cold flow's collector by throwing a `CancellationException`
     * subtype back into the producer at exactly the point the nth item was
     * emitted -- the same unwind path an external `job.cancel()` on the
     * collecting coroutine would take. It is the deterministic way to exercise
     * "stop collecting mid-stream" without racing a real dispatcher.
     */
    @Test
    fun `cancellation mid-capture still releases the recorder, focus and route`() = runTest {
        val arbiter = FakeAudioRouteArbiter()
        val focus = FakeAudioFocusGateway()
        val recorder = FakeMicRecorder(
            chunks = listOf(shortArrayOf(1), shortArrayOf(2), shortArrayOf(3)),
        )

        val collected = source(routeArbiter = arbiter, focusGateway = focus, recorder = recorder)
            .open()
            .take(2)
            .toList()
        // The producer unwinds its finally blocks as cancellation propagates;
        // let that settle before asserting the teardown happened.
        advanceUntilIdle()

        assertEquals(2, collected.size)
        assertEquals(1, recorder.stopCount)
        assertEquals(1, recorder.releaseCount)
        assertEquals(1, focus.abandonCount)
        assertEquals(1, arbiter.releaseCount)
        // flowOn puts a buffer between producer and collector, so the recorder can
        // legitimately be one read ahead when cancellation lands. That read is
        // discarded and never emitted, which is the property that matters. The
        // buffer is deliberate rather than incidental: with a rendezvous channel a
        // momentarily slow consumer would stall the read loop and let AudioRecord's
        // own buffer overrun, dropping real speech. What must not happen is the
        // producer running away, so bound it rather than forbidding it outright.
        assertTrue(
            "the recorder must stop within one buffered read of the collector, " +
                "was ${recorder.chunksServed}",
            recorder.chunksServed <= collected.size + 1,
        )
    }

    @Test
    fun `a failure inside the capture loop still releases focus and the route`() = runTest {
        val arbiter = FakeAudioRouteArbiter()
        val focus = FakeAudioFocusGateway()
        // No chunks and a recorder that reports a hard error on every read.
        val recorder = object : MicRecorder {
            override suspend fun start() = true
            override fun routedInput() = FakeMicRecorder.SCO_INPUT
            override fun read(buffer: ShortArray): Int = throw IllegalStateException("hardware went away")
            override fun stop() {}
            override fun release() {}
        }

        val failure = runCatching {
            source(routeArbiter = arbiter, focusGateway = focus, recorder = recorder).open().toList()
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(1, arbiter.releaseCount)
        assertEquals(1, focus.abandonCount)
    }

    @Test
    fun `negative recorder read fails and releases recorder`() = runTest {
        var released = false
        val recorder = object : MicRecorder {
            override suspend fun start() = true
            override fun routedInput() = FakeMicRecorder.SCO_INPUT
            override fun read(buffer: ShortArray) = -6
            override fun stop() {}
            override fun release() { released = true }
        }
        val failure = runCatching { source(recorder = recorder).open().toList() }.exceptionOrNull()
        assertTrue(failure is ScoMicrophoneException.RecorderReadFailed)
        assertTrue(released)
    }
}
