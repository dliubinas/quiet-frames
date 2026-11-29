package com.cy01.link.media

import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic tests exercise the two-input address gate and both callback orders. */
class TransferRendezvousTest {

    private fun ipv4(value: String) = InetAddress.getByName(value) as Inet4Address

    @Test
    fun `nothing is ready before either arrival`() {
        val state = TransferRendezvous().state() as RendezvousState.Waiting

        assertEquals(
            setOf(RendezvousArrival.P2P_CONNECTION, RendezvousArrival.BLE_ADDRESS_REPORT),
            state.missing,
        )
    }

    @Test
    fun `the P2P connection alone is not enough`() {
        val rendezvous = TransferRendezvous()

        rendezvous.p2pConnected(ipv4("192.168.49.1"), isGroupOwner = false)

        val state = rendezvous.state() as RendezvousState.Waiting
        assertEquals(setOf(RendezvousArrival.BLE_ADDRESS_REPORT), state.missing)
    }

    @Test
    fun `the BLE address report alone is not enough`() {
        val rendezvous = TransferRendezvous()

        rendezvous.bleAddressReported("192.168.49.1")

        val state = rendezvous.state() as RendezvousState.Waiting
        assertEquals(setOf(RendezvousArrival.P2P_CONNECTION), state.missing)
    }

    @Test
    fun `P2P first then BLE is ready`() {
        val rendezvous = TransferRendezvous()

        rendezvous.p2pConnected(ipv4("192.168.49.1"), isGroupOwner = false)
        rendezvous.bleAddressReported("192.168.49.1")

        val ready = rendezvous.state() as RendezvousState.Ready
        assertEquals(ipv4("192.168.49.1"), ready.peer)
    }

    /** The same rendezvous, arriving the other way round. Neither ordering is privileged. */
    @Test
    fun `BLE first then P2P is ready`() {
        val rendezvous = TransferRendezvous()

        rendezvous.bleAddressReported("192.168.49.1")
        rendezvous.p2pConnected(ipv4("192.168.49.1"), isGroupOwner = false)

        val ready = rendezvous.state() as RendezvousState.Ready
        assertEquals(ipv4("192.168.49.1"), ready.peer)
    }

    /**
     * The corroboration the two sources exist to provide. One of them is
     * describing a different group or a stale session, and picking either would
     * be a guess — so the transfer is refused rather than ranked.
     */
    @Test
    fun `two sources that disagree are refused, not ranked`() {
        val rendezvous = TransferRendezvous()

        rendezvous.bleAddressReported("192.168.49.1")
        rendezvous.p2pConnected(ipv4("192.168.49.8"), isGroupOwner = false)

        val refused = rendezvous.state() as RendezvousState.Refused
        assertTrue(refused.reason.contains("192.168.49.1"))
        assertTrue(refused.reason.contains("192.168.49.8"))
        assertTrue(refused.reason.contains("refusing to guess"))
    }

    /**
     * In the live phone-owned topology, `groupOwnerAddress` identifies the
     * phone itself. The BLE report identifies the glasses.
     */
    @Test
    fun `with the phone as owner the BLE address is the peer`() {
        val rendezvous = TransferRendezvous()

        rendezvous.bleAddressReported("192.168.49.42")
        rendezvous.p2pConnected(ipv4("192.168.49.1"), isGroupOwner = true)

        val ready = rendezvous.state() as RendezvousState.Ready
        assertEquals("192.168.49.42", ready.peer.hostAddress)
    }

    /** Owner mode still needs the BLE report: our own address names no peer. */
    @Test
    fun `with the phone as owner and no BLE report the rendezvous waits`() {
        val rendezvous = TransferRendezvous()

        rendezvous.p2pConnected(ipv4("192.168.49.1"), isGroupOwner = true)

        val waiting = rendezvous.state() as RendezvousState.Waiting
        assertEquals(setOf(RendezvousArrival.BLE_ADDRESS_REPORT), waiting.missing)
    }

    /**
     * The address-class rule is the one [AndroidTransferNetwork] already
     * enforces, reached through the same function rather than restated here.
     * A public address is not a glasses endpoint however it arrived.
     */
    @Test
    fun `an address outside the private ranges is refused`() {
        val rendezvous = TransferRendezvous()

        rendezvous.bleAddressReported("8.8.8.8")
        rendezvous.p2pConnected(ipv4("192.168.49.1"), isGroupOwner = false)

        assertTrue(rendezvous.state() is RendezvousState.Refused)
    }

    /**
     * A manual address must not be able to paper over a disagreement between the
     * two authoritative sources, so the rendezvous never consults one. This pins
     * that: with only the BLE half in, the rendezvous still waits rather than
     * resolving from anything else.
     */
    @Test
    fun `no owner-provided fallback can complete a half-finished rendezvous`() {
        val rendezvous = TransferRendezvous()

        rendezvous.bleAddressReported("192.168.49.1")

        assertTrue(rendezvous.state() is RendezvousState.Waiting)
    }

    /** A blank report is absence, not a value, and must not complete the rendezvous. */
    @Test
    fun `a blank BLE report is treated as absent`() {
        val rendezvous = TransferRendezvous()

        rendezvous.bleAddressReported("   ")
        rendezvous.p2pConnected(ipv4("192.168.49.1"), isGroupOwner = false)

        val state = rendezvous.state() as RendezvousState.Waiting
        assertEquals(setOf(RendezvousArrival.BLE_ADDRESS_REPORT), state.missing)
    }

    /**
     * The framework does sometimes report a null group-owner address. Both
     * arrivals have landed, so this is a decision rather than a wait, and the
     * rendezvous resolves from the one address it has.
     *
     * That is deliberately **not** the end of the checking. The rendezvous
     * answers "have both halves arrived, and do the addresses they carry
     * agree?"; whether a client association with no reported owner may be bound
     * is `crossCheckGroupOwner`'s question, and it already refuses that case with
     * its own test. Restating it here would be a second copy of a rule that must
     * not drift.
     */
    @Test
    fun `a nameless association still resolves here and is refused at the binding`() {
        val rendezvous = TransferRendezvous()

        rendezvous.bleAddressReported("192.168.49.1")
        rendezvous.p2pConnected(null, isGroupOwner = false)

        val ready = rendezvous.state() as RendezvousState.Ready
        assertEquals(PeerSource.BLE_REPORT, ready.source)

        // The binding layer, reached through the same function the adapter uses.
        val binding = AndroidTransferNetwork.resolveInterfaceBinding(
            interfaceName = "p2p0",
            addresses = listOf(InterfaceIpv4(ipv4("192.168.49.20"), 24)),
            peer = ready.peer,
            groupOwner = GroupOwner(address = null, isThisDevice = false),
        )
        assertTrue(
            "a client with no reported group owner must not be bindable",
            binding is AndroidTransferNetwork.InterfaceResolution.Unusable,
        )
    }
}
