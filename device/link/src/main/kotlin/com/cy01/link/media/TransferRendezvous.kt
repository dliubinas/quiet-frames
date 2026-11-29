package com.cy01.link.media

import com.cy01.link.media.AndroidTransferNetwork.Companion.resolvePeerAddress
import java.net.Inet4Address

/** Where a rendezvous currently stands. */
internal sealed interface RendezvousState {
    /**
     * At least one of the two arrivals is still outstanding. [missing] names
     * what, so a transfer screen can say which half is late rather than showing
     * an undifferentiated spinner.
     */
    data class Waiting(val missing: Set<RendezvousArrival>) : RendezvousState

    /** Both arrivals are in and they agree. [peer] is the glasses' HTTP host. */
    data class Ready(val peer: Inet4Address, val source: PeerSource) : RendezvousState

    /** Both arrivals are in and the transfer must not proceed. */
    data class Refused(val reason: String) : RendezvousState
}

/** The two things that must both land before anything is downloaded. */
internal enum class RendezvousArrival {
    /** The Wi-Fi Direct connection, which supplies `groupOwnerAddress`. */
    P2P_CONNECTION,

    /** The glasses' own address, reported over BLE on `0x73` / `08`. */
    BLE_ADDRESS_REPORT,
}

/**
 * Require both a current Wi-Fi Direct association and a BLE peer address before binding.
 * Either callback can be processed first. In the observed phone-owner runs, the framework's
 * group-owner address identified the phone itself. For a client, the framework owner's address
 * must agree with the BLE report before binding.
 */
internal class TransferRendezvous {
    private val lock = Any()

    private var p2pArrived = false
    private var groupOwnerAddress: Inet4Address? = null
    private var thisPhoneOwnsGroup = false

    private var bleAddress: String? = null

    /**
     * The Wi-Fi Direct connection landed.
     *
     * @param groupOwnerAddress `WifiP2pInfo.groupOwnerAddress`, verbatim — including
     *   null, which the framework does report, and including this phone's own
     *   address when [isGroupOwner] is true. Nothing is filtered on the way in, so
     *   the refusal below can name what it actually saw.
     */
    fun p2pConnected(groupOwnerAddress: Inet4Address?, isGroupOwner: Boolean) {
        synchronized(lock) {
            p2pArrived = true
            this.groupOwnerAddress = groupOwnerAddress
            this.thisPhoneOwnsGroup = isGroupOwner
        }
    }

    /** The glasses reported their address over BLE (`0x73` / `08`). */
    fun bleAddressReported(ipv4: String) {
        synchronized(lock) { bleAddress = ipv4 }
    }

    /** Safe to call at any time and as often as you like; it decides nothing by itself. */
    fun state(): RendezvousState = synchronized(lock) {
        val missing = buildSet {
            if (!p2pArrived) add(RendezvousArrival.P2P_CONNECTION)
            if (bleAddress.isNullOrBlank()) add(RendezvousArrival.BLE_ADDRESS_REPORT)
        }
        if (missing.isNotEmpty()) return RendezvousState.Waiting(missing)

        // Withhold manual input from this path. Binding also checks the current group owner and prefix.
        return when (
            val resolution = resolvePeerAddress(
                reported = bleAddress,
                // When this phone owns the group, groupOwnerAddress identifies the phone.
                // The BLE report supplies the glasses' address.
                groupOwnerAddress = groupOwnerAddress.takeUnless { thisPhoneOwnsGroup },
                ownerProvided = null,
            )
        ) {
            is PeerResolution.Resolved -> RendezvousState.Ready(resolution.peer, resolution.source)
            is PeerResolution.Unusable -> RendezvousState.Refused(resolution.reason)
        }
    }
}
