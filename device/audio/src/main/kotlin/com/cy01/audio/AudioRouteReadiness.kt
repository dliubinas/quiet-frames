package com.cy01.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class SpeechInputAvailability { UNKNOWN, NOT_AVAILABLE, AVAILABLE }
enum class AudioOutputRoute { UNKNOWN, A2DP, OTHER }

/** A fresh epoch for each selection/connection boundary, including returning to the same address. */
data class AudioDeviceContext(val selectedAddress: String? = null, val epoch: Long = 0)

/** Dated observations, never a promise about the next capture/playback or Bluetooth peer. */
data class SpeechInputObservation(
    val availability: SpeechInputAvailability = SpeechInputAvailability.UNKNOWN,
    val observedAtEpochMs: Long? = null,
    val selectedAddress: String? = null,
    val active: Boolean = false,
    val contextEpoch: Long = 0,
)
data class AudioOutputObservation(
    val route: AudioOutputRoute = AudioOutputRoute.UNKNOWN,
    val observedAtEpochMs: Long? = null,
    val selectedAddress: String? = null,
    val active: Boolean = false,
    val contextEpoch: Long = 0,
)
data class AudioReadinessState(
    val input: SpeechInputObservation = SpeechInputObservation(),
    val output: AudioOutputObservation = AudioOutputObservation(),
)

/** Read-only app seam. Observing this flow cannot acquire or change any audio route. */
interface AudioRouteReadiness { val observations: StateFlow<AudioReadinessState> }

/** Written only by device-layer observations of the existing recorder and player. */
class ObservedAudioRouteReadiness(
    private val deviceContext: () -> AudioDeviceContext,
    private val clock: () -> Long = System::currentTimeMillis,
) : AudioRouteReadiness {
    private val state = MutableStateFlow(AudioReadinessState())
    override val observations = state.asStateFlow()

    internal fun captureContext(): AudioDeviceContext = deviceContext()

    internal fun input(availability: SpeechInputAvailability, active: Boolean, context: AudioDeviceContext = captureContext()) {
        state.update {
            if (context != deviceContext()) it
            else it.copy(input = SpeechInputObservation(availability, clock(), context.selectedAddress, active, context.epoch))
        }
    }
    internal fun output(route: AudioOutputRoute, active: Boolean, context: AudioDeviceContext = captureContext()) {
        state.update {
            val previous = it.output
            if (context != deviceContext() || (previous.observedAtEpochMs != null && previous.route == route &&
                previous.active == active && previous.contextEpoch == context.epoch)) it
            else it.copy(output = AudioOutputObservation(route, clock(), context.selectedAddress, active, context.epoch))
        }
    }
}
