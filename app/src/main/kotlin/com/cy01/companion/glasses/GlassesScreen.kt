package com.cy01.companion.glasses

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.cy01.companion.R
import com.cy01.companion.connection.ConnectionControlsState
import com.cy01.companion.hub.ConnectionCard
import com.cy01.companion.ui.components.Disclosure
import com.cy01.companion.ui.components.SettingsRow
import com.cy01.link.Cy01ConnectionState
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

@Composable
fun GlassesScreen(
    state: GlassesUiState, controls: ConnectionControlsState,
    onConnect: () -> Unit, onDisconnect: () -> Unit, onPair: () -> Unit,
    onPrivacy: () -> Unit, onAppSettings: () -> Unit,
    onPlayTest: () -> Unit, onMicTest: () -> Unit,
    testsEnabled: Boolean, micBusy: Boolean, playbackBusy: Boolean,
    micResult: MicTestResult?, playbackFailure: String?,
    voiceFailure: String?,
    setup: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(10_000) } }
    val telemetry = state.telemetry
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { Text(stringResource(R.string.nav_glasses), style = MaterialTheme.typography.headlineLarge)
            Text(stringResource(R.string.ux_connection_voice_and_privacy), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            Text(stringResource(connectionLabel(state.connection)), style = MaterialTheme.typography.titleLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = if (controls.requested) onDisconnect else onConnect, enabled = !controls.stopping) {
                    Text(if (controls.stopping) stringResource(R.string.ux_disconnecting) else stringResource(
                        if (controls.requested) R.string.disconnect_glasses else R.string.connect_glasses))
                }
                TextButton(onClick = onPair, enabled = !controls.requested && !controls.stopping) { Text(stringResource(R.string.choose_glasses)) }
            }
            controls.message?.let {
                Text(stringResource(R.string.connection_message))
            }
            Disclosure(stringResource(R.string.technical_details)) {
                ConnectionCard(state.connection)
                controls.message?.let { Text(it) }
            }
        }
        item {
            SectionCard(stringResource(R.string.ux_microphone_and_sound)) {
                Fact(stringResource(R.string.ux_controls), if (state.connection is Cy01ConnectionState.Ready) stringResource(R.string.conn_ready_headline) else stringResource(R.string.conn_idle_headline))
                Fact(stringResource(R.string.ux_microphone), stringResource(inputLabel(state.audio.input)))
                ObservationTime(state.audio.input.observedAtEpochMs, state.audioStale)
                Fact(stringResource(R.string.ux_sound), stringResource(outputLabel(state.audio.output)))
                ObservationTime(state.audio.output.observedAtEpochMs, state.audioStale)
                Text(stringResource(R.string.ux_audio_observation_limits),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
        item {
            SectionCard(stringResource(R.string.ux_battery_and_album)) {
                Fact(stringResource(R.string.telemetry_battery), telemetry.battery?.let { "$it%" } ?: stringResource(R.string.telemetry_unknown))
                Fact(stringResource(R.string.telemetry_charging), when (telemetry.charging) { true -> stringResource(R.string.ux_yes); false -> stringResource(R.string.ux_no); null -> stringResource(R.string.telemetry_unknown) })
                Text(freshness(telemetry.batteryAt, telemetry.batteryStale, now), style = MaterialTheme.typography.labelMedium)
                Fact(stringResource(R.string.telemetry_photos), telemetry.photos?.toString() ?: stringResource(R.string.telemetry_unknown))
                Fact(stringResource(R.string.telemetry_videos), telemetry.videos?.toString() ?: stringResource(R.string.telemetry_unknown))
                Fact(stringResource(R.string.ux_audio_recordings), telemetry.recordings?.toString() ?: stringResource(R.string.telemetry_unknown))
                Text(freshness(telemetry.countsAt, telemetry.countsStale, now), style = MaterialTheme.typography.labelMedium)
            }
        }
        item { setup() }
        item { SettingsRow(stringResource(R.string.glasses_privacy_title), stringResource(R.string.glasses_privacy_value),
            stringResource(R.string.glasses_privacy_hint),
            stringResource(R.string.glasses_privacy_open), onPrivacy) }
        item {
            SectionCard(stringResource(R.string.ux_local_tests)) {
                Text(stringResource(R.string.ux_local_tests_explanation))
                TextButton(onClick = onPlayTest, enabled = testsEnabled && !micBusy && !playbackBusy) { Text(stringResource(R.string.ux_play_a_test_answer)) }
                TextButton(onClick = onMicTest, enabled = testsEnabled && !micBusy && !playbackBusy && state.connection is Cy01ConnectionState.Ready) { Text(stringResource(R.string.ux_short_mic_test)) }
                if (micBusy) Text(stringResource(R.string.ux_mic_test_running))
                if (playbackBusy) Text(stringResource(R.string.ux_playing_local_test_answer))
                playbackFailure?.let { failure ->
                    Text(stringResource(R.string.sound_failed))
                    Disclosure(stringResource(R.string.technical_details)) { Text(failure) }
                }
                voiceFailure?.let { failure ->
                    Text(stringResource(R.string.microphone_failed))
                    Disclosure(stringResource(R.string.technical_details)) { Text(failure) }
                }
                micResult?.let {
                    Text(stringResource(R.string.glasses_mic_test_date, DateFormat.getDateTimeInstance().format(Date(it.testedAt))), style = MaterialTheme.typography.labelMedium)
                    Text(it.words.ifBlank { stringResource(R.string.ux_no_final_words) })
                    it.failure?.let { failure -> Disclosure(stringResource(R.string.technical_details)) { Text(failure) } }
                    Text(stringResource(R.string.ux_not_saved_to_history), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        item { SectionCard(stringResource(R.string.ux_help)) {
            Text(stringResource(R.string.ux_connection_help))
            Text(stringResource(R.string.ux_phone_stop_help))
        } }
        item { SettingsRow(stringResource(R.string.app_settings), stringResource(R.string.app_preferences),
            stringResource(R.string.app_settings_hint), stringResource(R.string.app_settings), onAppSettings) }
    }
}

@Composable private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            content()
        }
    }
}
@Composable private fun Fact(label: String, value: String) {
    Text(stringResource(R.string.glasses_fact, label, value), style = MaterialTheme.typography.bodyLarge)
}
@Composable private fun ObservationTime(at: Long?, stale: Boolean) {
    if (at != null) Text(stringResource(R.string.glasses_observation, DateFormat.getDateTimeInstance().format(Date(at))) +
        if (stale) stringResource(R.string.glasses_stale) else "", style = MaterialTheme.typography.labelMedium)
}

/** A control link never claims audio readiness. Raw states stay in the disclosure. */
internal fun connectionLabel(state: Cy01ConnectionState): Int = when (state) {
    is Cy01ConnectionState.Ready -> R.string.controls_connected
    Cy01ConnectionState.Idle, Cy01ConnectionState.Disabled -> R.string.controls_disconnected
    is Cy01ConnectionState.Failed -> R.string.controls_failed
    is Cy01ConnectionState.Reconnecting -> R.string.controls_reconnecting
    else -> R.string.controls_connecting
}
