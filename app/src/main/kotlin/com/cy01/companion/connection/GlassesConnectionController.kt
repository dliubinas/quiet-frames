package com.cy01.companion.connection

import com.cy01.audio.AudioDeviceContext
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.GattLink
import com.cy01.link.session.Cy01SessionImpl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ConnectionControlsState(
    val requested: Boolean = false,
    val stopping: Boolean = false,
    val bleCapturing: Boolean = false,
    val message: String? = null,
)

/** One process-owned session. Only a foreground service acknowledgement starts its transport. */
class GlassesConnectionController(
    private val scope: CoroutineScope,
    connect: suspend (address: String, autoConnect: Boolean) -> Result<GattLink>,
    private val startService: (bleCapturing: Boolean) -> Unit,
    private val stopService: () -> Unit,
    private val onDisconnect: () -> Unit = {},
    private val beforeDisconnect: suspend () -> Unit = {},
) {
    private var address: String? = null
    // Retain the last selection for stale telemetry, but never reuse its audio-check epoch.
    // The live address above is still cleared by transport cleanup, exactly as before.
    private val _deviceContext = MutableStateFlow(AudioDeviceContext())
    val deviceContext = _deviceContext.asStateFlow()

    /** The glasses selected for this process, used to match their Wi-Fi Direct name during peer selection. */
    val selectedAddress: String?
        get() = address
    private var serviceRequested = false
    private var cleanupInProgress = false
    private val _controls = MutableStateFlow(ConnectionControlsState())
    val controls = _controls.asStateFlow()
    val session = Cy01SessionImpl(scope = scope, connect = { autoConnect ->
        val selected = checkNotNull(address) { "Select glasses before connecting." }
        connect(selected, autoConnect)
    })

    init {
        scope.launch {
            session.events.collect { event ->
                when (event) {
                    is Cy01DomainEvent.MicrophoneStarted -> setBleCapturing(true)
                    is Cy01DomainEvent.MicrophoneStopped -> setBleCapturing(false)
                    else -> Unit
                }
            }
        }
        scope.launch {
            var wasReady = false
            session.state.collect { state ->
                val ready = state is Cy01ConnectionState.Ready
                if (ready != wasReady) {
                    invalidateAudioContext()
                    wasReady = ready
                }
                if (state !is Cy01ConnectionState.Ready) setBleCapturing(false)
                if (state is Cy01ConnectionState.Failed && _controls.value.requested) {
                    disconnect("Connection ended: ${state.cause}. Check Bluetooth and permissions, then reconnect.")
                }
            }
        }
    }

    fun connectTo(selectedAddress: String) {
        if (_controls.value.requested || _controls.value.stopping) return
        address = selectedAddress
        _deviceContext.update { AudioDeviceContext(selectedAddress, it.epoch + 1) }
        _controls.value = ConnectionControlsState(requested = true)
        try {
            serviceRequested = true
            startService(false)
        } catch (failure: Exception) {
            serviceRequested = false
            disconnect(failure.message ?: "Android could not start the connection service.")
        }
    }

    fun serviceReady() {
        if (_controls.value.requested && !_controls.value.stopping) session.start()
    }

    fun report(message: String) { _controls.update { it.copy(message = message) } }

    fun serviceStopped(message: String?) {
        serviceRequested = false
        if (_controls.value.requested) disconnect(message ?: "Connection service stopped.")
        else if (_controls.value.stopping && !cleanupInProgress) {
            _controls.update { it.copy(stopping = false, bleCapturing = false) }
        }
    }

    /** Blocks new starts until the old coroutine has released its transport. */
    fun disconnect(message: String? = null) {
        if (_controls.value.stopping) return
        invalidateAudioContext()
        onDisconnect()
        _controls.update { it.copy(requested = false, stopping = true, message = message) }
        cleanupInProgress = true
        scope.launch {
            beforeDisconnect()
            session.stopAndJoin()
            address = null
            cleanupInProgress = false
            _controls.value = ConnectionControlsState(stopping = serviceRequested, message = message)
            if (serviceRequested) stopService()
        }
    }

    private fun invalidateAudioContext() {
        _deviceContext.update { it.copy(epoch = it.epoch + 1) }
    }

    private fun setBleCapturing(active: Boolean) {
        if (!_controls.value.requested || _controls.value.bleCapturing == active) return
        _controls.update { it.copy(bleCapturing = active) }
        try {
            startService(active)
        } catch (failure: Exception) {
            disconnect(failure.message ?: "Could not update the capture notification.")
        }
    }
}
