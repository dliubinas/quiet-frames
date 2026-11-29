package com.cy01.audio

/** Records every call so tests can assert both behaviour and ordering, without a real `AudioManager`. */
class FakeSystemAudioGateway(
    private var devices: List<RouteDevice> = emptyList(),
    private val connectedHeadsetAddresses: List<String>? = null,
    private val scoInputAvailable: Boolean = false,
) : SystemAudioGateway {

    val calls = mutableListOf<String>()

    private var mode = SystemAudioMode.NORMAL
    private var acceptSetCommunicationDevice = true

    var communicationDevice: RouteDevice? = null
        private set

    override fun availableCommunicationDevices(): List<RouteDevice> = devices

    override fun hasBluetoothScoInput(): Boolean = scoInputAvailable

    override fun connectedHeadsetAddresses(): List<String>? = connectedHeadsetAddresses

    override fun setMode(mode: SystemAudioMode) {
        calls += "setMode($mode)"
        this.mode = mode
    }

    override fun currentMode(): SystemAudioMode = mode

    override fun setCommunicationDevice(device: RouteDevice): Boolean {
        calls += "setCommunicationDevice(${device.id})"
        if (!acceptSetCommunicationDevice) return false
        communicationDevice = device
        return true
    }

    override fun clearCommunicationDevice() {
        calls += "clearCommunicationDevice"
        communicationDevice = null
    }

    fun setDevices(newDevices: List<RouteDevice>) {
        devices = newDevices
    }

    fun rejectNextSetCommunicationDevice() {
        acceptSetCommunicationDevice = false
    }
}
