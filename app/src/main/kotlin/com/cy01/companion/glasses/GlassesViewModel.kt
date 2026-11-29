package com.cy01.companion.glasses

import com.cy01.companion.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cy01.audio.*
import com.cy01.link.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

data class DatedTelemetry(
    val battery: Int? = null, val charging: Boolean? = null,
    val photos: Int? = null, val videos: Int? = null, val recordings: Int? = null,
    val batteryAt: Long? = null, val countsAt: Long? = null,
    val batteryStale: Boolean = false, val countsStale: Boolean = false,
)
data class GlassesUiState(
    val connection: Cy01ConnectionState = Cy01ConnectionState.Idle,
    val telemetry: DatedTelemetry = DatedTelemetry(),
    val audio: AudioReadinessState = AudioReadinessState(),
    val audioStale: Boolean = false,
)

private data class ContextTelemetry(val value: DatedTelemetry, val context: AudioDeviceContext)

private fun ContextTelemetry.inContext(next: AudioDeviceContext): ContextTelemetry = when {
    context == next -> this
    !context.selectedAddress.equals(next.selectedAddress, true) -> ContextTelemetry(DatedTelemetry(), next)
    else -> ContextTelemetry(value.copy(batteryStale = true, countsStale = true), next)
}

/** Process-owned projection: collects actual arrivals even before Glasses is opened. */
class GlassesViewModel(
    session: Cy01Session,
    deviceContext: StateFlow<AudioDeviceContext>,
    readiness: AudioRouteReadiness,
    clock: () -> Long = System::currentTimeMillis,
    scope: CoroutineScope? = null,
) : ViewModel() {
    private val ownerScope = scope ?: viewModelScope
    private val facts = MutableStateFlow(ContextTelemetry(DatedTelemetry(
        battery = session.telemetry.value.batteryPercent, charging = session.telemetry.value.charging,
        photos = session.telemetry.value.photos, videos = session.telemetry.value.videos,
        recordings = session.telemetry.value.recordings,
    ), deviceContext.value))
    init {
        ownerScope.launch {
            deviceContext.collect { next ->
                facts.update { it.inContext(next) }
            }
        }
        ownerScope.launch {
            session.state.collect { state ->
                if (state !is Cy01ConnectionState.Ready) {
                    facts.update { it.copy(value = it.value.copy(batteryStale = true, countsStale = true)) }
                }
            }
        }
        ownerScope.launch {
            session.events.collect { event ->
                // Ignore late notifications after transport loss; old values stay visibly stale.
                if (session.state.value !is Cy01ConnectionState.Ready) return@collect
                when (event) {
                    is Cy01DomainEvent.BatteryReport -> facts.update { previous ->
                        val current = previous.inContext(deviceContext.value)
                        current.copy(value = current.value.copy(
                            battery = event.percent, charging = event.charging,
                            batteryAt = clock(), batteryStale = false,
                        ))
                    }
                    is Cy01DomainEvent.MediaCounts -> facts.update { previous ->
                        val current = previous.inContext(deviceContext.value)
                        current.copy(value = current.value.copy(
                            photos = event.photos, videos = event.videos, recordings = event.recordings,
                            countsAt = clock(), countsStale = false,
                        ))
                    }
                    else -> Unit
                }
            }
        }
    }
    val uiState: StateFlow<GlassesUiState> = combine(
        session.state, facts, readiness.observations, deviceContext,
    ) { state, telemetry, audio, selected ->
        GlassesUiState(state, telemetry.inContext(selected).value, AudioReadinessState(
            input = audio.input.takeIf { state is Cy01ConnectionState.Ready && selected.selectedAddress != null &&
                it.contextEpoch == selected.epoch }
                ?: SpeechInputObservation(),
            output = audio.output.takeIf { state is Cy01ConnectionState.Ready && selected.selectedAddress != null &&
                it.contextEpoch == selected.epoch }
                ?: AudioOutputObservation(),
        ), audioStale = state !is Cy01ConnectionState.Ready)
    }.stateIn(ownerScope, SharingStarted.Eagerly, GlassesUiState(session.state.value, facts.value.value))
}

internal fun freshness(at: Long?, stale: Boolean, now: Long): String {
    if (at == null) return "Freshness unknown"
    val minutes = ((now - at).coerceAtLeast(0) / 60_000)
    val age = if (minutes == 0L) "just now" else "$minutes min ago"
    return if (stale) "Last read $age, may be stale" else "Read $age"
}

internal fun inputLabel(input: SpeechInputObservation): Int = when (input.availability) {
    SpeechInputAvailability.UNKNOWN -> R.string.input_unchecked
    SpeechInputAvailability.NOT_AVAILABLE -> R.string.input_unavailable
    SpeechInputAvailability.AVAILABLE -> if (input.active) R.string.input_observed else R.string.input_last_observed
}
internal fun outputLabel(output: AudioOutputObservation): Int = when (output.route) {
    AudioOutputRoute.UNKNOWN -> if (output.observedAtEpochMs == null) R.string.input_unchecked else R.string.output_unknown
    AudioOutputRoute.A2DP -> if (output.active) R.string.output_active else R.string.output_last
    AudioOutputRoute.OTHER -> R.string.output_other
}
