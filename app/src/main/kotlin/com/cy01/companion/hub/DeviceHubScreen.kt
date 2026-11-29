package com.cy01.companion.hub

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import com.cy01.companion.R
import com.cy01.companion.events.eventDescription
import com.cy01.companion.fake.FakeCy01Session
import com.cy01.companion.theme.Cy01Theme
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Telemetry
import com.cy01.link.DisconnectCause
import kotlinx.coroutines.delay

/**
 * The device hub: connection status, telemetry and a recent-events log.
 *
 * A single [LazyColumn] holds every section, including the events list —
 * deliberately, so the whole screen scrolls as one unit. An earlier
 * diagnostic probe nested a second scrollable list inside a fixed-height
 * column; on a tall log the outer content was pushed off-screen with no way
 * to reach it. One scroll container avoids that shape entirely.
 */
@Composable
fun DeviceHubScreen(uiState: DeviceHubUiState, modifier: Modifier = Modifier) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item(key = "connection") { ConnectionCard(uiState.connectionState) }
        item(key = "telemetry") { TelemetryCard(uiState.telemetry) }
        item(key = "events_header") {
            Text(
                text = stringResource(R.string.hub_section_events),
                style = MaterialTheme.typography.titleMedium,
            )
        }
        if (uiState.recentEvents.isEmpty()) {
            item(key = "events_empty") {
                Text(
                    text = stringResource(R.string.hub_events_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            // No custom `key`: two events can legitimately carry identical
            // fields (the same battery percentage reported twice in a row),
            // and a content-derived key would collide and crash. Position is
            // the only thing guaranteed unique here.
            items(uiState.recentEvents) { event ->
                EventRow(event)
            }
        }
    }
}

@Composable
internal fun ConnectionCard(state: Cy01ConnectionState, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = connectionContainerColor(state),
            contentColor = connectionContentColor(state),
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.hub_section_connection),
                style = MaterialTheme.typography.labelLarge,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.isInProgress) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .size(20.dp),
                        strokeWidth = 2.dp,
                        color = connectionContentColor(state),
                    )
                }
                Text(text = connectionHeadline(state), style = MaterialTheme.typography.titleLarge)
            }
            Text(text = connectionDetail(state), style = MaterialTheme.typography.bodyMedium)
            Text(
                text = connectionActionHint(state),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (state is Cy01ConnectionState.Reconnecting) {
                ReconnectCountdown(nextAttemptAtEpochMs = state.nextAttemptAtEpochMs)
            }
        }
    }
}

@Composable
private fun ReconnectCountdown(nextAttemptAtEpochMs: Long, modifier: Modifier = Modifier) {
    var nowEpochMs by remember(nextAttemptAtEpochMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(nextAttemptAtEpochMs) {
        while (true) {
            nowEpochMs = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val remainingSeconds = ((nextAttemptAtEpochMs - nowEpochMs) / 1_000).coerceAtLeast(0)
    Text(
        text = if (remainingSeconds > 0) {
            stringResource(R.string.conn_reconnecting_next_attempt, remainingSeconds)
        } else {
            stringResource(R.string.conn_reconnecting_next_attempt_now)
        },
        style = MaterialTheme.typography.bodySmall,
        modifier = modifier,
    )
}

private val Cy01ConnectionState.isInProgress: Boolean
    get() = when (this) {
        Cy01ConnectionState.Associating,
        is Cy01ConnectionState.Connecting,
        Cy01ConnectionState.Discovering,
        is Cy01ConnectionState.NegotiatingMtu,
        Cy01ConnectionState.Subscribing,
        is Cy01ConnectionState.Reconnecting,
        -> true

        Cy01ConnectionState.Idle,
        is Cy01ConnectionState.Ready,
        is Cy01ConnectionState.Failed,
        Cy01ConnectionState.Disabled,
        -> false
    }

@Composable
private fun connectionContainerColor(state: Cy01ConnectionState): Color = when (state) {
    Cy01ConnectionState.Idle, Cy01ConnectionState.Disabled -> MaterialTheme.colorScheme.surfaceVariant
    Cy01ConnectionState.Associating,
    is Cy01ConnectionState.Connecting,
    Cy01ConnectionState.Discovering,
    is Cy01ConnectionState.NegotiatingMtu,
    Cy01ConnectionState.Subscribing,
    -> MaterialTheme.colorScheme.secondaryContainer

    is Cy01ConnectionState.Ready -> MaterialTheme.colorScheme.primaryContainer
    is Cy01ConnectionState.Reconnecting -> MaterialTheme.colorScheme.tertiaryContainer
    is Cy01ConnectionState.Failed -> MaterialTheme.colorScheme.errorContainer
}

@Composable
private fun connectionContentColor(state: Cy01ConnectionState): Color = when (state) {
    Cy01ConnectionState.Idle, Cy01ConnectionState.Disabled -> MaterialTheme.colorScheme.onSurfaceVariant
    Cy01ConnectionState.Associating,
    is Cy01ConnectionState.Connecting,
    Cy01ConnectionState.Discovering,
    is Cy01ConnectionState.NegotiatingMtu,
    Cy01ConnectionState.Subscribing,
    -> MaterialTheme.colorScheme.onSecondaryContainer

    is Cy01ConnectionState.Ready -> MaterialTheme.colorScheme.onPrimaryContainer
    is Cy01ConnectionState.Reconnecting -> MaterialTheme.colorScheme.onTertiaryContainer
    is Cy01ConnectionState.Failed -> MaterialTheme.colorScheme.onErrorContainer
}

@Composable
private fun connectionHeadline(state: Cy01ConnectionState): String = when (state) {
    Cy01ConnectionState.Idle -> stringResource(R.string.conn_idle_headline)
    Cy01ConnectionState.Associating -> stringResource(R.string.conn_associating_headline)
    is Cy01ConnectionState.Connecting -> stringResource(R.string.conn_connecting_headline, state.attempt)
    Cy01ConnectionState.Discovering -> stringResource(R.string.conn_discovering_headline)
    is Cy01ConnectionState.NegotiatingMtu -> stringResource(R.string.conn_negotiating_mtu_headline)
    Cy01ConnectionState.Subscribing -> stringResource(R.string.conn_subscribing_headline)
    is Cy01ConnectionState.Ready -> stringResource(R.string.conn_ready_headline)
    is Cy01ConnectionState.Reconnecting -> stringResource(R.string.conn_reconnecting_headline, state.attempt)
    is Cy01ConnectionState.Failed -> stringResource(R.string.conn_failed_headline)
    Cy01ConnectionState.Disabled -> stringResource(R.string.conn_disabled_headline)
}

@Composable
private fun connectionDetail(state: Cy01ConnectionState): String = when (state) {
    Cy01ConnectionState.Idle -> stringResource(R.string.conn_idle_detail)
    Cy01ConnectionState.Associating -> stringResource(R.string.conn_associating_detail)
    is Cy01ConnectionState.Connecting -> stringResource(R.string.conn_connecting_detail)
    Cy01ConnectionState.Discovering -> stringResource(R.string.conn_discovering_detail)
    is Cy01ConnectionState.NegotiatingMtu -> stringResource(R.string.conn_negotiating_mtu_detail, state.requested)
    Cy01ConnectionState.Subscribing -> stringResource(R.string.conn_subscribing_detail)
    is Cy01ConnectionState.Ready -> stringResource(R.string.conn_ready_detail, state.mtu)
    is Cy01ConnectionState.Reconnecting -> causeMessage(state.cause)
    is Cy01ConnectionState.Failed -> causeMessage(state.cause)
    Cy01ConnectionState.Disabled -> stringResource(R.string.conn_disabled_detail)
}

@Composable
private fun connectionActionHint(state: Cy01ConnectionState): String = when (state) {
    Cy01ConnectionState.Idle -> stringResource(R.string.conn_idle_action)
    Cy01ConnectionState.Associating -> stringResource(R.string.conn_associating_action)
    is Cy01ConnectionState.Connecting -> stringResource(R.string.conn_connecting_action)
    Cy01ConnectionState.Discovering -> stringResource(R.string.conn_discovering_action)
    is Cy01ConnectionState.NegotiatingMtu -> stringResource(R.string.conn_negotiating_mtu_action)
    Cy01ConnectionState.Subscribing -> stringResource(R.string.conn_subscribing_action)
    is Cy01ConnectionState.Ready -> stringResource(R.string.conn_ready_action)
    is Cy01ConnectionState.Reconnecting -> causeActionHint(state.cause)
    is Cy01ConnectionState.Failed -> {
        val note = if (state.retryable) {
            stringResource(R.string.failed_retryable_note)
        } else {
            stringResource(R.string.failed_not_retryable_note)
        }
        stringResource(R.string.conn_failed_action, causeActionHint(state.cause), note)
    }
    Cy01ConnectionState.Disabled -> stringResource(R.string.conn_disabled_action)
}

@Composable
private fun causeMessage(cause: DisconnectCause): String = when (cause) {
    DisconnectCause.LocalRequest -> stringResource(R.string.cause_local_request)
    DisconnectCause.RemoteDisconnect -> stringResource(R.string.cause_remote_disconnect)
    DisconnectCause.LinkLoss -> stringResource(R.string.cause_link_loss)
    DisconnectCause.Gatt133 -> stringResource(R.string.cause_gatt_133)
    is DisconnectCause.GattError -> stringResource(R.string.cause_gatt_error, cause.status)
    DisconnectCause.BluetoothOff -> stringResource(R.string.cause_bluetooth_off)
    DisconnectCause.PermissionLost -> stringResource(R.string.cause_permission_lost)
    DisconnectCause.SubscriptionFailed -> stringResource(R.string.cause_subscription_failed)
    DisconnectCause.Timeout -> stringResource(R.string.cause_timeout)
    DisconnectCause.ContendedByOtherApp -> stringResource(R.string.cause_contended)
}

@Composable
private fun causeActionHint(cause: DisconnectCause): String = when (cause) {
    DisconnectCause.LocalRequest -> stringResource(R.string.cause_local_request_action)
    DisconnectCause.RemoteDisconnect -> stringResource(R.string.cause_remote_disconnect_action)
    DisconnectCause.LinkLoss -> stringResource(R.string.cause_link_loss_action)
    DisconnectCause.Gatt133 -> stringResource(R.string.cause_gatt_133_action)
    is DisconnectCause.GattError -> stringResource(R.string.cause_gatt_error_action)
    DisconnectCause.BluetoothOff -> stringResource(R.string.cause_bluetooth_off_action)
    DisconnectCause.PermissionLost -> stringResource(R.string.cause_permission_lost_action)
    DisconnectCause.SubscriptionFailed -> stringResource(R.string.cause_subscription_failed_action)
    DisconnectCause.Timeout -> stringResource(R.string.cause_timeout_action)
    DisconnectCause.ContendedByOtherApp -> stringResource(R.string.cause_contended_action)
}

@Composable
private fun TelemetryCard(telemetry: Cy01Telemetry, modifier: Modifier = Modifier) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.hub_section_telemetry),
                style = MaterialTheme.typography.labelLarge,
            )
            TelemetryRow(
                label = stringResource(R.string.telemetry_battery),
                value = telemetry.batteryPercent?.let { stringResource(R.string.telemetry_battery_value, it) }
                    ?: stringResource(R.string.telemetry_unknown),
            )
            TelemetryRow(
                label = stringResource(R.string.telemetry_charging),
                value = when (telemetry.charging) {
                    true -> stringResource(R.string.telemetry_charging)
                    false -> stringResource(R.string.telemetry_on_battery)
                    null -> stringResource(R.string.telemetry_unknown)
                },
            )
            TelemetryRow(
                label = stringResource(R.string.telemetry_photos),
                value = telemetry.photos?.let { stringResource(R.string.telemetry_count_value, it) }
                    ?: stringResource(R.string.telemetry_unknown),
            )
            TelemetryRow(
                label = stringResource(R.string.telemetry_videos),
                value = telemetry.videos?.let { stringResource(R.string.telemetry_count_value, it) }
                    ?: stringResource(R.string.telemetry_unknown),
            )
            TelemetryRow(
                label = stringResource(R.string.telemetry_recordings),
                value = telemetry.recordings?.let { stringResource(R.string.telemetry_count_value, it) }
                    ?: stringResource(R.string.telemetry_unknown),
            )
            TelemetryRow(
                label = stringResource(R.string.telemetry_volume),
                value = telemetry.musicVolume?.let { stringResource(R.string.telemetry_count_value, it) }
                    ?: stringResource(R.string.telemetry_unknown),
            )
        }
    }
}

@Composable
private fun TelemetryRow(label: String, value: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun EventRow(event: Cy01DomainEvent, modifier: Modifier = Modifier) {
    Card(modifier = modifier.fillMaxWidth()) {
        Text(
            text = eventDescription(event),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(12.dp),
        )
    }
}

// ---- Previews -------------------------------------------------------------

private class ConnectionStatePreviewProvider : PreviewParameterProvider<Cy01ConnectionState> {
    override val values: Sequence<Cy01ConnectionState> = sequenceOf(
        Cy01ConnectionState.Idle,
        Cy01ConnectionState.Associating,
        Cy01ConnectionState.Connecting(attempt = 1),
        Cy01ConnectionState.Discovering,
        Cy01ConnectionState.NegotiatingMtu(requested = 517),
        Cy01ConnectionState.Subscribing,
        Cy01ConnectionState.Ready(mtu = 517, sinceEpochMs = 0L),
        Cy01ConnectionState.Reconnecting(
            attempt = 2,
            nextAttemptAtEpochMs = System.currentTimeMillis() + 8_000,
            cause = DisconnectCause.LinkLoss,
        ),
        Cy01ConnectionState.Reconnecting(
            attempt = 1,
            nextAttemptAtEpochMs = System.currentTimeMillis() + 3_000,
            cause = DisconnectCause.BluetoothOff,
        ),
        Cy01ConnectionState.Failed(cause = DisconnectCause.LocalRequest, retryable = true),
        Cy01ConnectionState.Failed(cause = DisconnectCause.RemoteDisconnect, retryable = true),
        Cy01ConnectionState.Failed(cause = DisconnectCause.LinkLoss, retryable = true),
        Cy01ConnectionState.Failed(cause = DisconnectCause.Gatt133, retryable = true),
        Cy01ConnectionState.Failed(cause = DisconnectCause.GattError(status = 133), retryable = true),
        Cy01ConnectionState.Failed(cause = DisconnectCause.BluetoothOff, retryable = false),
        Cy01ConnectionState.Failed(cause = DisconnectCause.PermissionLost, retryable = false),
        Cy01ConnectionState.Failed(cause = DisconnectCause.SubscriptionFailed, retryable = true),
        Cy01ConnectionState.Failed(cause = DisconnectCause.Timeout, retryable = true),
        Cy01ConnectionState.Failed(cause = DisconnectCause.ContendedByOtherApp, retryable = false),
        Cy01ConnectionState.Disabled,
    )
}

private val samplePreviewEvents = listOf(
    Cy01DomainEvent.VolumeReport(music = 6, call = 4, system = 8, activeMode = 1),
    Cy01DomainEvent.MediaCounts(photos = 14, videos = 2, recordings = 1, reportType = 1),
    Cy01DomainEvent.BatteryReport(percent = 76, charging = false),
    Cy01DomainEvent.RecognitionPhotoReady(photoId = 25),
    Cy01DomainEvent.MicrophoneStarted,
    Cy01DomainEvent.MicrophoneStopped,
)

private val samplePreviewTelemetry = Cy01Telemetry(
    batteryPercent = 76,
    charging = false,
    photos = 14,
    videos = 2,
    recordings = 1,
    musicVolume = 6,
)

/**
 * Every meaningful [Cy01ConnectionState] the fake can script, rendered in
 * both light and dark — this is the acceptance evidence for a screen that
 * cannot yet talk to real hardware.
 */
@Preview(name = "Light", showBackground = true)
@Preview(
    name = "Dark",
    showBackground = true,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun DeviceHubScreenStatesPreview(
    @PreviewParameter(ConnectionStatePreviewProvider::class) connectionState: Cy01ConnectionState,
) {
    // Build the UI state directly rather than routing through a fake session:
    // reading StateFlow.value inside composition does not observe changes, and
    // the preview already knows exactly which state it wants to show.
    Cy01Theme() {
        DeviceHubScreen(
            uiState = DeviceHubUiState(
                connectionState = connectionState,
                telemetry = samplePreviewTelemetry,
                recentEvents = samplePreviewEvents,
            ),
        )
    }
}

@Preview(name = "No events yet", showBackground = true)
@Composable
private fun DeviceHubScreenEmptyEventsPreview() {
    Cy01Theme() {
        DeviceHubScreen(
            uiState = DeviceHubUiState(
                connectionState = Cy01ConnectionState.Ready(mtu = 517, sinceEpochMs = 0L),
                telemetry = Cy01Telemetry.Empty,
                recentEvents = emptyList(),
            ),
        )
    }
}
