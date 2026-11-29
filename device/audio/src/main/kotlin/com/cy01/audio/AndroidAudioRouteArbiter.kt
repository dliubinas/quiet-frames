package com.cy01.audio

import com.cy01.link.AudioMode
import com.cy01.link.AudioRouteArbiter
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [AudioRouteArbiter] over a real [SystemAudioGateway] (in production,
 * `AudioManager`).
 *
 * Three things this class is responsible for getting right, in order of how
 * expensive they are to get wrong:
 *
 *  1. **Serialising claims.** Two callers racing to open SCO (say, a
 *     press-to-talk tap while ambient listening is also trying to start) must
 *     not interleave their `setMode`/`setCommunicationDevice` calls — that is
 *     how you end up with the route silently pointed at neither device. A
 *     [Mutex] — which kotlinx.coroutines documents as FIFO-fair — makes the
 *     second caller wait for the first's full lease (acquire, run, restore)
 *     rather than trampling it.
 *  2. **Settling the route.** The device-verified probe
 *     (`MainActivity#monitorMicrophone`) found that the route needs about
 *     700 ms after `setCommunicationDevice` before it has actually switched in
 *     hardware; starting `AudioRecord` before that risks silently capturing
 *     from the previous route. That wait is preserved here as
 *     [routeSettleDelayMs].
 *  3. **Always restoring.** Whatever the mode was before the lease — normal,
 *     or (in principle) already something else — must come back once the
 *     lease ends, whether it ended normally, by exception, or by the calling
 *     coroutine being cancelled. That is the one thing a `finally` guarantees
 *     that a "restore at the end of the function" call does not.
 *
 * [AudioMode.MEDIA_A2DP] is part of the shared enum for a future A2DP media
 * lease (owned by whatever ends up implementing `SpeakerSink`), which this
 * class does not yet claim on anyone's behalf. Until that exists, [mode] only
 * ever reports [AudioMode.IDLE] or [AudioMode.COMMUNICATION_SCO] — reporting
 * MEDIA_A2DP without a caller that actually holds it would be a guess, not an
 * observation.
 * The selected-glasses no-SCO-input diagnosis runs before route selection because
 * [RouteDevice] has no address to tie an offered route to the glasses.
 */
class AndroidAudioRouteArbiter(
    private val gateway: SystemAudioGateway,
    private val routeSettleDelayMs: Long = ROUTE_SETTLE_DELAY_MS,
    private val selectedGlassesAddress: () -> String? = { null },
) : AudioRouteArbiter {

    private val _mode = MutableStateFlow(AudioMode.IDLE)
    override val mode: StateFlow<AudioMode> = _mode.asStateFlow()

    // Guards the whole acquire-run-restore lease, not just the field writes:
    // the entire body of withCommunication is the critical section, because a
    // second lease must not begin its own acquire until the first has fully
    // restored the route.
    private val leaseLock = Mutex()

    override suspend fun <T> withCommunication(reason: String, block: suspend () -> T): T =
        leaseLock.withLock {
            val previousSystemMode = gateway.currentMode()
            if (selectedGlassesLackScoInput()) {
                throw AudioRouteException.HeadsetConnectedWithoutScoInput()
            }
            val communicationDevice = selectCommunicationDevice()
                ?: throw unavailableRoute(reason)

            var accepted = false
            try {
                gateway.setMode(SystemAudioMode.IN_COMMUNICATION)
                accepted = gateway.setCommunicationDevice(communicationDevice)
                if (!accepted) throw AudioRouteException.CommunicationDeviceRejected(reason, communicationDevice)
                // Keep settling inside the cleanup scope. Cancellation during
                // this delay must still restore the previous route and mode.
                delay(routeSettleDelayMs)
                _mode.value = AudioMode.COMMUNICATION_SCO
                block()
            } finally {
                // Runs on normal return, on a thrown failure inside block(), and
                // on cancellation of the coroutine calling withCommunication --
                // this is the one place that undoes setCommunicationDevice and
                // setMode, so nothing above this class can strand the phone in
                // SCO mode with music unable to play.
                try {
                    if (accepted) gateway.clearCommunicationDevice()
                } finally {
                    gateway.setMode(previousSystemMode)
                    _mode.value = AudioMode.IDLE
                }
            }
        }

    private fun selectCommunicationDevice(): RouteDevice? =
        gateway.availableCommunicationDevices().firstOrNull {
            it.type == RouteDeviceType.BLUETOOTH_SCO || it.type == RouteDeviceType.BLE_HEADSET
        }

    private fun selectedGlassesLackScoInput(): Boolean {
        val address = selectedGlassesAddress()?.trim().orEmpty()
        return address.isNotEmpty() && !gateway.hasBluetoothScoInput() &&
            gateway.connectedHeadsetAddresses()?.any { it.equals(address, ignoreCase = true) } == true
    }

    private fun unavailableRoute(reason: String): AudioRouteException =
        AudioRouteException.NoCommunicationDeviceAvailable(reason)

    companion object {
        private const val ROUTE_SETTLE_DELAY_MS = 700L
    }
}
