package com.cy01.audio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/** Mirrors `AudioManager.MODE_NORMAL` / `MODE_IN_COMMUNICATION` without leaking the `Int` constants. */
enum class SystemAudioMode { NORMAL, IN_COMMUNICATION }

/**
 * The slice of [AudioManager] that [AndroidAudioRouteArbiter] needs to open
 * and close the SCO communication route.
 *
 * This is the seam that keeps `AudioManager` itself from ever appearing in a
 * test: [AndroidAudioRouteArbiter] is unit-tested entirely against a fake of
 * this interface, on the host JVM, with no `Context` and no Robolectric.
 */
interface SystemAudioGateway {
    fun availableCommunicationDevices(): List<RouteDevice>

    /** Whether audio policy exposes any Bluetooth SCO recording input. */
    fun hasBluetoothScoInput(): Boolean

    /** Connected HFP device addresses, or null while the headset proxy is unavailable. */
    fun connectedHeadsetAddresses(): List<String>?

    fun setMode(mode: SystemAudioMode)

    fun currentMode(): SystemAudioMode

    /** Returns whether the platform accepted the request. */
    fun setCommunicationDevice(device: RouteDevice): Boolean

    fun clearCommunicationDevice()
}

/** [SystemAudioGateway] over a real [AudioManager]. Thin and deliberately untested — see [AndroidAudioRouteArbiter]. */
class AndroidSystemAudioGateway(
    private val audioManager: AudioManager,
    context: Context,
) : SystemAudioGateway {
    private val headsetConnection = AndroidHeadsetConnection(context.applicationContext)

    init {
        // Warm the asynchronous profile proxy while the owner is still on the UI.
        // If runtime permission has not been granted yet, capture will retry later.
        headsetConnection.connectedAddresses()
    }

    override fun availableCommunicationDevices(): List<RouteDevice> =
        audioManager.availableCommunicationDevices.map { it.toRouteDevice() }

    override fun hasBluetoothScoInput(): Boolean =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }

    override fun connectedHeadsetAddresses(): List<String>? = headsetConnection.connectedAddresses()

    override fun setMode(mode: SystemAudioMode) {
        audioManager.mode = when (mode) {
            SystemAudioMode.NORMAL -> AudioManager.MODE_NORMAL
            SystemAudioMode.IN_COMMUNICATION -> AudioManager.MODE_IN_COMMUNICATION
        }
    }

    override fun currentMode(): SystemAudioMode = when (audioManager.mode) {
        AudioManager.MODE_IN_COMMUNICATION -> SystemAudioMode.IN_COMMUNICATION
        else -> SystemAudioMode.NORMAL
    }

    override fun setCommunicationDevice(device: RouteDevice): Boolean {
        // AudioDeviceInfo has no public constructor, so the RouteDevice we were
        // handed can't be turned back into one -- look the live instance back up
        // by id instead. A device that vanished between selection and this call
        // (glasses dropped out of range) correctly falls through to `false`.
        val platformDevice = audioManager.availableCommunicationDevices
            .firstOrNull { it.id == device.id }
            ?: return false
        return audioManager.setCommunicationDevice(platformDevice)
    }

    override fun clearCommunicationDevice() {
        audioManager.clearCommunicationDevice()
    }

    private fun AudioDeviceInfo.toRouteDevice(): RouteDevice = RouteDevice(
        id = id,
        type = when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> RouteDeviceType.BLUETOOTH_SCO
            AudioDeviceInfo.TYPE_BLE_HEADSET -> RouteDeviceType.BLE_HEADSET
            else -> RouteDeviceType.OTHER
        },
        label = productName?.toString().orEmpty(),
    )
}

/** A cached, asynchronous HEADSET proxy. An unavailable proxy never delays capture start. */
private class AndroidHeadsetConnection(private val context: Context) {
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
    @Volatile private var headset: BluetoothHeadset? = null
    @Volatile private var requested = false

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
            if (profile == BluetoothProfile.HEADSET) headset = service as? BluetoothHeadset
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HEADSET) {
                headset = null
                requested = false
            }
        }
    }

    @SuppressLint("MissingPermission") // The app already requests BLUETOOTH_CONNECT; failure stays unknown.
    fun connectedAddresses(): List<String>? {
        val current = headset
        if (current != null) {
            return try { current.connectedDevices.map { it.address } } catch (_: RuntimeException) { null }
        }
        if (!requested) {
            requested = true
            try {
                if (adapter?.getProfileProxy(context, listener, BluetoothProfile.HEADSET) != true) {
                    requested = false
                }
            } catch (_: RuntimeException) {
                requested = false
            }
        }
        return null
    }
}
