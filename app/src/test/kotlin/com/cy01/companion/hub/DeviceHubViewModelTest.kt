package com.cy01.companion.hub

import com.cy01.companion.fake.FakeCy01Session
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Telemetry
import com.cy01.link.DisconnectCause
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * These assert on the *mapping*, not on rendering: [DeviceHubViewModel]
 * carries the raw [Cy01ConnectionState]/[Cy01DomainEvent] types through
 * untouched, so a screen change can never silently break what the ViewModel
 * combines from the session.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceHubViewModelTest {

    // runTest builds its own scheduler unless one is supplied, which would leave
    // advanceUntilIdle() here driving a different virtual clock from the one the
    // ViewModel's collectors run on. Every test below passes this dispatcher into
    // runTest so both share a single scheduler.
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `initial uiState mirrors the session`() {
        val session = FakeCy01Session(
            initialState = Cy01ConnectionState.Ready(mtu = 517, sinceEpochMs = 0L),
            initialTelemetry = Cy01Telemetry(batteryPercent = 55, charging = true),
        )

        val viewModel = DeviceHubViewModel(session)

        val state = viewModel.uiState.value
        assertEquals(Cy01ConnectionState.Ready(mtu = 517, sinceEpochMs = 0L), state.connectionState)
        assertEquals(55, state.telemetry.batteryPercent)
        assertEquals(true, state.telemetry.charging)
        assertEquals(emptyList<Cy01DomainEvent>(), state.recentEvents)
    }

    @Test
    fun `connection state changes flow through to uiState`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val viewModel = DeviceHubViewModel(session)
        val reconnecting = Cy01ConnectionState.Reconnecting(
            attempt = 1,
            nextAttemptAtEpochMs = 1_000L,
            cause = DisconnectCause.LinkLoss,
        )

        session.emitState(reconnecting)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(reconnecting, viewModel.uiState.value.connectionState)
    }

    @Test
    fun `telemetry changes flow through to uiState`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val viewModel = DeviceHubViewModel(session)

        session.emitTelemetry(Cy01Telemetry(batteryPercent = 12, charging = false, photos = 3))
        dispatcher.scheduler.advanceUntilIdle()

        val telemetry = viewModel.uiState.value.telemetry
        assertEquals(12, telemetry.batteryPercent)
        assertEquals(false, telemetry.charging)
        assertEquals(3, telemetry.photos)
    }

    @Test
    fun `recent events accumulate newest first`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val viewModel = DeviceHubViewModel(session)
        // The event flow has replay = 0 by design — a replayed RecognitionPhotoReady
        // would double-fire a thumbnail request. So the collector has to be
        // subscribed before anything is emitted, or the emission is simply dropped.
        // StandardTestDispatcher does not start the ViewModel's collector until the
        // scheduler runs, hence this advance before the first emit.
        dispatcher.scheduler.advanceUntilIdle()

        session.emitEvent(Cy01DomainEvent.MicrophoneStarted)
        dispatcher.scheduler.advanceUntilIdle()
        session.emitEvent(Cy01DomainEvent.RecognitionPhotoReady(photoId = 15))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            listOf(Cy01DomainEvent.RecognitionPhotoReady(photoId = 15), Cy01DomainEvent.MicrophoneStarted),
            viewModel.uiState.value.recentEvents,
        )
    }

    @Test
    fun `recent events are capped at the configured maximum`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val viewModel = DeviceHubViewModel(session, maxRecentEvents = 2)

        session.emitEvent(Cy01DomainEvent.MicrophoneStarted)
        dispatcher.scheduler.advanceUntilIdle()
        session.emitEvent(Cy01DomainEvent.RecognitionPhotoReady(photoId = 15))
        dispatcher.scheduler.advanceUntilIdle()
        session.emitEvent(Cy01DomainEvent.MicrophoneStarted)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.recentEvents.size)
        assertEquals(Cy01DomainEvent.MicrophoneStarted, viewModel.uiState.value.recentEvents.first())
    }
}
