package com.cy01.companion.events

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.cy01.companion.R
import com.cy01.link.Cy01DomainEvent

/**
 * Renders one domain event as a human-readable line, shared by every screen
 * that shows events (the hub's recent-events list and the diagnostics
 * trace). Extracted from the hub so the second consumer does not fork a
 * private copy that then drifts.
 */
@Composable
fun eventDescription(event: Cy01DomainEvent): String = when (event) {
    is Cy01DomainEvent.BatteryReport -> stringResource(
        R.string.event_battery_report,
        event.percent,
        if (event.charging) {
            stringResource(R.string.telemetry_charging)
        } else {
            stringResource(R.string.telemetry_on_battery)
        },
    )

    is Cy01DomainEvent.MediaCounts -> stringResource(
        R.string.event_media_counts,
        event.photos,
        event.videos,
        event.recordings,
    )

    Cy01DomainEvent.MicrophoneStarted -> stringResource(R.string.event_microphone_started)
    Cy01DomainEvent.MicrophoneStopped -> stringResource(R.string.event_microphone_stopped)
    is Cy01DomainEvent.RecognitionPhotoReady ->
        stringResource(R.string.event_recognition_photo_ready, event.photoId)

    is Cy01DomainEvent.DeviceInfo -> stringResource(
        R.string.event_device_info,
        event.mainFirmware,
        event.hardware,
        event.wifiFirmware,
        event.wifiHardware,
    )

    is Cy01DomainEvent.VolumeReport -> stringResource(
        R.string.event_volume_report,
        event.music,
        event.call,
        event.system,
        event.activeMode,
    )

    is Cy01DomainEvent.OpaqueStatus -> stringResource(R.string.event_opaque_status, event.code)

    is Cy01DomainEvent.Unknown -> stringResource(
        R.string.event_unknown,
        String.format("%02X", event.command),
        event.rawPayload.size,
    )
}
