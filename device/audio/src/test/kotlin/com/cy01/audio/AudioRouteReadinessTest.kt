package com.cy01.audio

import com.cy01.model.CaptureOrigin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AudioRouteReadinessTest {
    @Test fun `SCO cleanup keeps its starting epoch after the selected context changes during capture`() = runTest {
        var context = AudioDeviceContext("A", 1)
        val readiness = ObservedAudioRouteReadiness({ context }, { 100L })
        val source = ScoMicrophoneSource(CaptureOrigin.USER_INITIATED, FakeAudioRouteArbiter(),
            FakeAudioFocusGateway(), MicRecorderFactory { FakeMicRecorder(chunks = listOf(shortArrayOf(1))) },
            dispatcher = UnconfinedTestDispatcher(testScheduler), readiness = readiness)
        source.open().take(1).collect {
            context = AudioDeviceContext("B", 2)
            readiness.input(SpeechInputAvailability.AVAILABLE, true, context)
        }
        assertEquals(2L, readiness.observations.value.input.contextEpoch)
        assertTrue(readiness.observations.value.input.active)
    }

    @Test fun `callbacks retain their operation epoch and cannot relabel old checks after A B A`() {
        var context = AudioDeviceContext("A", 1)
        val observed = ObservedAudioRouteReadiness({ context }, { 100L })
        val oldCapture = observed.captureContext()
        observed.input(SpeechInputAvailability.AVAILABLE, false, oldCapture)
        observed.output(AudioOutputRoute.A2DP, false, oldCapture)
        context = AudioDeviceContext("B", 2)
        context = AudioDeviceContext("A", 3)
        observed.input(SpeechInputAvailability.AVAILABLE, false, oldCapture)
        observed.output(AudioOutputRoute.A2DP, false, oldCapture)
        assertEquals(1L, observed.observations.value.input.contextEpoch)
        assertEquals(1L, observed.observations.value.output.contextEpoch)
        observed.input(SpeechInputAvailability.AVAILABLE, true, context)
        observed.output(AudioOutputRoute.A2DP, true, context)
        // Older teardown callbacks also must not overwrite the new operation's observations.
        observed.input(SpeechInputAvailability.NOT_AVAILABLE, false, oldCapture)
        observed.output(AudioOutputRoute.OTHER, false, oldCapture)
        assertEquals(3L, observed.observations.value.input.contextEpoch)
        assertEquals(3L, observed.observations.value.output.contextEpoch)
        assertTrue(observed.observations.value.input.active)
        assertTrue(observed.observations.value.output.active)
    }

    @Test fun `observation contract starts unknown and dates independent input and output`() {
        var now = 10L
        var address = "first"
        val observed = ObservedAudioRouteReadiness({ AudioDeviceContext(address) }, { now })
        val readOnly: AudioRouteReadiness = observed
        assertEquals(AudioReadinessState(), readOnly.observations.value)
        observed.input(SpeechInputAvailability.AVAILABLE, true)
        assertEquals(SpeechInputObservation(SpeechInputAvailability.AVAILABLE, 10L, "first", true), readOnly.observations.value.input)
        assertNull(readOnly.observations.value.output.observedAtEpochMs)
        now = 20
        observed.input(SpeechInputAvailability.NOT_AVAILABLE, false)
        address = "second"
        observed.output(AudioOutputRoute.OTHER, true)
        assertEquals(20L, readOnly.observations.value.input.observedAtEpochMs)
        assertEquals("first", readOnly.observations.value.input.selectedAddress)
        assertEquals("second", readOnly.observations.value.output.selectedAddress)
    }

    @Test fun `real SCO implementation observes accepted input and dates cleanup without keeping it active`() = runTest {
        val readiness = ObservedAudioRouteReadiness({ AudioDeviceContext("selected") }, { 100L })
        val recorder = FakeMicRecorder(chunks = listOf(shortArrayOf(1)))
        val source = ScoMicrophoneSource(CaptureOrigin.USER_INITIATED, FakeAudioRouteArbiter(),
            FakeAudioFocusGateway(), MicRecorderFactory { recorder },
            dispatcher = UnconfinedTestDispatcher(testScheduler), readiness = readiness)
        source.open().take(1).collect {
            assertEquals(SpeechInputAvailability.AVAILABLE, readiness.observations.value.input.availability)
            assertTrue(readiness.observations.value.input.active)
        }
        assertFalse(readiness.observations.value.input.active)
        assertEquals(SpeechInputAvailability.AVAILABLE, readiness.observations.value.input.availability)
        assertEquals(1, recorder.releaseCount)
    }

    @Test fun `lost input produces not available and never reports output from a SCO lease`() = runTest {
        val readiness = ObservedAudioRouteReadiness({ AudioDeviceContext("selected") }, { 100L })
        val recorder = FakeMicRecorder(chunks = listOf(shortArrayOf(1)), afterRead = {})
        recorder.afterRead = { recorder.input = null }
        val source = ScoMicrophoneSource(CaptureOrigin.USER_INITIATED, FakeAudioRouteArbiter(),
            FakeAudioFocusGateway(), MicRecorderFactory { recorder },
            dispatcher = UnconfinedTestDispatcher(testScheduler), readiness = readiness)
        assertTrue(runCatching { source.open().collect {} }.exceptionOrNull() is ScoMicrophoneException.InputRouteChanged)
        assertEquals(SpeechInputAvailability.NOT_AVAILABLE, readiness.observations.value.input.availability)
        assertFalse(readiness.observations.value.input.active)
        assertEquals(AudioOutputObservation(), readiness.observations.value.output)
    }
}
