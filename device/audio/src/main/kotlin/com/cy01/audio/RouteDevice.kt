package com.cy01.audio

/**
 * The one thing the route arbiter actually needs to know about an
 * `android.media.AudioDeviceInfo`: is it a Bluetooth communication device, and
 * which one.
 *
 * Kept as our own tiny value type rather than passing `AudioDeviceInfo`
 * straight through, for one reason: `AudioDeviceInfo` cannot be constructed
 * or faked outside the platform, which would force
 * [AndroidAudioRouteArbiter]'s device-selection and restore logic to run only
 * against a real `AudioManager`. This type is what keeps that logic on the
 * host JVM in unit tests.
 */
enum class RouteDeviceType { BLUETOOTH_SCO, BLE_HEADSET, OTHER }

data class RouteDevice(val id: Int, val type: RouteDeviceType, val label: String)
