package com.cy01.audio

/**
 * A recorder's reported input, not its requested communication output.
 * Port IDs are session-local; this does not identify the CY01 Bluetooth peer.
 * No device name, address or audio is included. A revision change invalidates
 * the current capture even if the same port is reported again.
 */
data class RecordingInput(
    val deviceId: Int,
    val type: RouteDeviceType,
    val isSource: Boolean,
    val routingRevision: Long = 0,
)
