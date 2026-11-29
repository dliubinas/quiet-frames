package com.cy01.companion.glasses

import com.cy01.audio.*
import com.cy01.companion.fake.FakeCy01Session
import com.cy01.link.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GlassesViewModelTest {
    @Test fun `A checked to B unchecked to A unchecked requires new observations in the new epoch`() = runTest {
        val session = FakeCy01Session(Cy01ConnectionState.Ready(517, 0))
        val context = MutableStateFlow(AudioDeviceContext("A", 1))
        val audio = FakeAudioRouteReadiness()
        val vm = GlassesViewModel(session, context, audio, scope = backgroundScope)
        runCurrent()
        audio.observations.value = checkedAudio(context.value, 100)
        session.emitEvent(Cy01DomainEvent.BatteryReport(80, false))
        session.emitEvent(Cy01DomainEvent.MediaCounts(3, 1, 0, 1))
        runCurrent()
        assertEquals(100L, vm.uiState.value.audio.input.observedAtEpochMs)
        assertEquals(100L, vm.uiState.value.audio.output.observedAtEpochMs)
        context.value = AudioDeviceContext("B", 2)
        runCurrent()
        assertEquals(AudioReadinessState(), vm.uiState.value.audio)
        assertNull(vm.uiState.value.telemetry.batteryAt)
        assertNull(vm.uiState.value.telemetry.countsAt)
        context.value = AudioDeviceContext("A", 3)
        runCurrent()
        assertEquals(com.cy01.companion.R.string.input_unchecked, inputLabel(vm.uiState.value.audio.input))
        assertEquals(com.cy01.companion.R.string.input_unchecked, outputLabel(vm.uiState.value.audio.output))
        assertNull(vm.uiState.value.audio.input.observedAtEpochMs)
        assertNull(vm.uiState.value.audio.output.observedAtEpochMs)
        assertNull(vm.uiState.value.telemetry.batteryAt)
        assertNull(vm.uiState.value.telemetry.countsAt)
        // A late callback from A's earlier capture remains invalid even with a newer wall-clock time.
        audio.observations.value = checkedAudio(AudioDeviceContext("A", 1), 200)
        runCurrent()
        assertEquals(AudioReadinessState(), vm.uiState.value.audio)
        audio.observations.value = checkedAudio(context.value, 300)
        runCurrent()
        assertEquals(300L, vm.uiState.value.audio.input.observedAtEpochMs)
        assertEquals(300L, vm.uiState.value.audio.output.observedAtEpochMs)
        assertTrue(session.sentCommands.value.isEmpty())
    }

    @Test fun `disconnect and reconnect to the same device cannot restore audio or fresh telemetry`() = runTest {
        val session = FakeCy01Session(Cy01ConnectionState.Ready(517, 0))
        val context = MutableStateFlow(AudioDeviceContext("A", 1))
        val audio = FakeAudioRouteReadiness()
        val vm = GlassesViewModel(session, context, audio, { 1_000 }, backgroundScope)
        runCurrent()
        audio.observations.value = checkedAudio(context.value, 100)
        session.emitEvent(Cy01DomainEvent.BatteryReport(80, false))
        session.emitEvent(Cy01DomainEvent.MediaCounts(3, 1, 0, 1))
        runCurrent()
        context.value = AudioDeviceContext("A", 2)
        session.emitState(Cy01ConnectionState.Idle)
        runCurrent()
        assertEquals(AudioReadinessState(), vm.uiState.value.audio)
        assertEquals("Last read 4 min ago, may be stale", freshness(vm.uiState.value.telemetry.countsAt,
            vm.uiState.value.telemetry.countsStale, 241_000))
        context.value = AudioDeviceContext("A", 3)
        session.emitState(Cy01ConnectionState.Ready(517, 0))
        runCurrent()
        assertEquals(AudioReadinessState(), vm.uiState.value.audio)
        assertTrue(vm.uiState.value.telemetry.batteryStale)
        assertTrue(vm.uiState.value.telemetry.countsStale)
        audio.observations.value = checkedAudio(context.value, 300)
        session.emitEvent(Cy01DomainEvent.MediaCounts(3, 1, 0, 1))
        runCurrent()
        assertEquals(300L, vm.uiState.value.audio.output.observedAtEpochMs)
        assertFalse(vm.uiState.value.telemetry.countsStale)
        assertTrue(vm.uiState.value.telemetry.batteryStale)
    }

    @Test fun `same-address re-association invalidates checks and freshness even without a state emission`() = runTest {
        val session = FakeCy01Session(Cy01ConnectionState.Ready(517, 0))
        val context = MutableStateFlow(AudioDeviceContext("A", 1))
        val audio = FakeAudioRouteReadiness()
        val vm = GlassesViewModel(session, context, audio, scope = backgroundScope)
        runCurrent()
        audio.observations.value = checkedAudio(context.value, 100)
        session.emitEvent(Cy01DomainEvent.BatteryReport(80, false))
        runCurrent()
        context.value = context.value.copy(epoch = 2)
        runCurrent()
        assertEquals(AudioReadinessState(), vm.uiState.value.audio)
        assertTrue(vm.uiState.value.telemetry.batteryStale)
    }

    private fun checkedAudio(context: AudioDeviceContext, at: Long) = AudioReadinessState(
        SpeechInputObservation(SpeechInputAvailability.AVAILABLE, at, context.selectedAddress, contextEpoch = context.epoch),
        AudioOutputObservation(AudioOutputRoute.A2DP, at, context.selectedAddress, contextEpoch = context.epoch),
    )

    @Test fun `BLE alone leaves audio unchecked and fake available lost transitions remain dated`() = runTest {
        val session = FakeCy01Session(Cy01ConnectionState.Ready(517, 0))
        val selected = MutableStateFlow(AudioDeviceContext("first"))
        val audio = FakeAudioRouteReadiness()
        val vm = GlassesViewModel(session, selected, audio, scope = backgroundScope)
        runCurrent()
        assertEquals(com.cy01.companion.R.string.input_unchecked, inputLabel(vm.uiState.value.audio.input))
        assertEquals(com.cy01.companion.R.string.input_unchecked, outputLabel(vm.uiState.value.audio.output))
        audio.observations.value = AudioReadinessState(
            SpeechInputObservation(SpeechInputAvailability.AVAILABLE, 100L, "first", true),
            AudioOutputObservation(AudioOutputRoute.A2DP, 101L, "first", true))
        runCurrent()
        assertEquals(com.cy01.companion.R.string.input_observed, inputLabel(vm.uiState.value.audio.input))
        assertEquals(com.cy01.companion.R.string.output_active, outputLabel(vm.uiState.value.audio.output))
        audio.observations.value = audio.observations.value.copy(input = SpeechInputObservation(SpeechInputAvailability.NOT_AVAILABLE, 200L, "first"))
        runCurrent()
        assertEquals(com.cy01.companion.R.string.input_unavailable, inputLabel(vm.uiState.value.audio.input))
        session.emitState(Cy01ConnectionState.Idle)
        runCurrent()
        assertTrue(vm.uiState.value.audioStale)
        selected.value = AudioDeviceContext("second", selected.value.epoch + 1)
        runCurrent()
        assertEquals(AudioReadinessState(), vm.uiState.value.audio)
        assertTrue(session.sentCommands.value.isEmpty())
    }

    @Test fun `arrival timestamps update even for repeated values and disconnect stays stale on reconnect`() = runTest {
        var now = 1_000L
        val session = FakeCy01Session(Cy01ConnectionState.Ready(517, 0))
        val selected = MutableStateFlow(AudioDeviceContext("first"))
        val vm = GlassesViewModel(session, selected, FakeAudioRouteReadiness(), { now }, backgroundScope)
        runCurrent()
        assertNull(vm.uiState.value.telemetry.photos)
        assertEquals("Freshness unknown", freshness(null, false, now))
        session.emitEvent(Cy01DomainEvent.BatteryReport(75, false))
        session.emitEvent(Cy01DomainEvent.MediaCounts(3, 1, 0, 1))
        runCurrent()
        assertEquals(1_000L, vm.uiState.value.telemetry.batteryAt)
        now = 241_000L
        assertEquals("Read 4 min ago", freshness(vm.uiState.value.telemetry.countsAt, false, now))
        session.emitState(Cy01ConnectionState.Idle)
        runCurrent()
        assertEquals("Last read 4 min ago, may be stale", freshness(vm.uiState.value.telemetry.countsAt, vm.uiState.value.telemetry.countsStale, now))
        session.emitState(Cy01ConnectionState.Ready(517, 0))
        runCurrent()
        assertTrue(vm.uiState.value.telemetry.countsStale)
        session.emitEvent(Cy01DomainEvent.MediaCounts(3, 1, 0, 1))
        runCurrent()
        assertEquals(now, vm.uiState.value.telemetry.countsAt)
        assertFalse(vm.uiState.value.telemetry.countsStale)
        assertTrue(vm.uiState.value.telemetry.batteryStale)
        selected.value = AudioDeviceContext("second", selected.value.epoch + 1)
        runCurrent()
        assertNull(vm.uiState.value.telemetry.photos)
        assertNull(vm.uiState.value.telemetry.battery)
    }

    @Test fun `initial snapshots have unknown age and late reports while disconnected do not refresh`() = runTest {
        val session = FakeCy01Session(initialTelemetry = Cy01Telemetry.Empty.copy(batteryPercent = 70, photos = 3))
        val vm = GlassesViewModel(session, MutableStateFlow(AudioDeviceContext("first")), FakeAudioRouteReadiness(), scope = backgroundScope)
        runCurrent()
        assertEquals(3, vm.uiState.value.telemetry.photos)
        assertNull(vm.uiState.value.telemetry.countsAt)
        session.emitEvent(Cy01DomainEvent.MediaCounts(0, 0, 0, 1))
        runCurrent()
        assertEquals(3, vm.uiState.value.telemetry.photos)
        assertNull(vm.uiState.value.telemetry.countsAt)
    }
}
