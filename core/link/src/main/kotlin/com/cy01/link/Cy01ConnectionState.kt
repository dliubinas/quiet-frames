package com.cy01.link

/**
 * Why a connection ended.
 *
 * Each cause maps to a different thing the owner should do — turn Bluetooth on,
 * force-stop HeyCyan, grant a permission, move closer, or just wait. The probe
 * collapsed all of this into a single boolean, which is why it could never
 * explain itself.
 */
sealed interface DisconnectCause {
    data object LocalRequest : DisconnectCause
    data object RemoteDisconnect : DisconnectCause
    data object LinkLoss : DisconnectCause

    /**
     * GATT status 133.
     *
     * Note the usual cause is our own leak, not interference: Android has a
     * bounded per-process pool of GATT client interfaces, and failing to
     * `close()` on disconnect exhausts it. Suspect the leak before suspecting
     * HeyCyan contention.
     */
    data object Gatt133 : DisconnectCause

    data class GattError(val status: Int) : DisconnectCause
    data object BluetoothOff : DisconnectCause
    data object PermissionLost : DisconnectCause
    data object SubscriptionFailed : DisconnectCause
    data object Timeout : DisconnectCause

    /** Another app — in practice HeyCyan — holds the connection. */
    data object ContendedByOtherApp : DisconnectCause
}

sealed interface Cy01ConnectionState {
    data object Idle : Cy01ConnectionState
    data object Associating : Cy01ConnectionState
    data class Connecting(val attempt: Int) : Cy01ConnectionState
    data object Discovering : Cy01ConnectionState
    data class NegotiatingMtu(val requested: Int) : Cy01ConnectionState
    data object Subscribing : Cy01ConnectionState
    data class Ready(val mtu: Int, val sinceEpochMs: Long) : Cy01ConnectionState
    data class Reconnecting(
        val attempt: Int,
        val nextAttemptAtEpochMs: Long,
        val cause: DisconnectCause,
    ) : Cy01ConnectionState
    data class Failed(val cause: DisconnectCause, val retryable: Boolean) : Cy01ConnectionState
    data object Disabled : Cy01ConnectionState
}
