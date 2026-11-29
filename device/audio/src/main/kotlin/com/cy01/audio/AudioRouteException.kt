package com.cy01.audio

/**
 * Everything that can go wrong acquiring the SCO communication route.
 *
 * Thrown from inside [AndroidAudioRouteArbiter.withCommunication], never as an
 * unchecked platform crash — callers (e.g. [ScoMicrophoneSource]) are expected
 * to catch these and surface a "check your glasses' Bluetooth connection"
 * message rather than crash.
 */
sealed class AudioRouteException(message: String) : Exception(message) {

    /** No Bluetooth SCO or BLE-headset communication device was offered by the platform. */
    class NoCommunicationDeviceAvailable(reason: String) : AudioRouteException(
        "No Bluetooth SCO or BLE-headset communication device is available for " +
            "'$reason'. Confirm the glasses are connected and the Calls/HFP profile is enabled.",
    )

    /** HFP is attached to the selected glasses, but Android exposes no SCO microphone input. */
    class HeadsetConnectedWithoutScoInput : AudioRouteException(
        "Your glasses are connected for calls, but Android hasn't made their microphone available. " +
            "Turn the glasses off and on again, then try again. If that doesn't work, turn " +
            "Bluetooth off and on in Android settings.",
    )

    /** A device was offered, but `AudioManager.setCommunicationDevice` refused it. */
    class CommunicationDeviceRejected(reason: String, device: RouteDevice) : AudioRouteException(
        "The platform rejected communication device '${device.label}' (id=${device.id}) for '$reason'.",
    )
}
