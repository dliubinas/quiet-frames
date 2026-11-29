package com.cy01.link.media

import com.cy01.link.media.AndroidTransferNetwork.InterfaceResolution
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * These offline JUnit tests determine which local address a transfer can bind
 * to using the interface's addresses and the framework's group-owner report.
 * A phone-only bind probe measures source-address availability. Verifying
 * routing to the glasses requires a live transfer.
 */
class InterfaceBindingResolutionTest {

    @Test fun `binds a peer inside the group owner's own prefix`() {
        val resolution = resolve(peer = "192.168.49.79")

        assertTrue("expected Bound, got $resolution", resolution is InterfaceResolution.Bound)
        assertEquals(ipv4("192.168.49.1"), (resolution as InterfaceResolution.Bound).local.address)
        assertEquals(24, resolution.local.prefixLength)
    }

    @Test fun `refuses a private address outside the interface prefix`() {
        // A private IPv4 address can belong to the phone's ordinary LAN.
        // The transfer also requires the address to be in the group prefix.
        assertEquals(ipv4("172.20.40.23"), AndroidTransferNetwork.parsePeerIpv4("172.20.40.23"))

        assertRefused(
            resolve(peer = "172.20.40.23"),
            "Peer IPv4 172.20.40.23 is outside the Wi-Fi Direct interface " +
                "prefix 192.168.49.1/24, so it is not a peer on p2p0",
        )
    }

    @Test fun `refuses this phone's own address as the peer`() {
        assertRefused(
            resolve(peer = "192.168.49.1"),
            "Peer IPv4 192.168.49.1 is this phone's own address on p2p0",
        )
    }

    @Test fun `refuses the network and broadcast addresses`() {
        listOf("192.168.49.0", "192.168.49.255").forEach { address ->
            assertRefused(
                resolve(peer = address),
                "Peer IPv4 $address is the network or broadcast address of 192.168.49.1/24",
            )
        }
    }

    @Test fun `refuses an interface with no IPv4 address`() {
        assertRefused(
            resolve(addresses = emptyList()),
            "Wi-Fi Direct interface p2p0 has no IPv4 address",
        )
    }

    @Test fun `refuses rather than choosing when the interface carries two addresses`() {
        assertRefused(
            resolve(addresses = listOf(address("192.168.49.1", 24), address("10.0.0.1", 24))),
            "2 IPv4 addresses are configured on Wi-Fi Direct interface p2p0; " +
                "refusing to guess which one carries the group",
        )
    }

    @Test fun `refuses a prefix with no room for a peer`() {
        listOf(0, 31, 32).forEach { prefix ->
            val resolution = resolve(addresses = listOf(address("192.168.49.1", prefix)))
            assertRefused(
                resolution,
                "Wi-Fi Direct interface p2p0 has prefix /$prefix, " +
                    "which cannot hold a separate peer address",
            )
        }
    }

    @Test fun `refuses when the framework's group owner address contradicts the interface`() {
        assertRefused(
            resolve(owner = GroupOwner(ipv4("192.168.49.2"), isThisDevice = true)),
            "Wi-Fi Direct reports this phone as group owner at 192.168.49.2, " +
                "but p2p0 carries 192.168.49.1/24",
        )
    }

    @Test fun `accepts a group owner address the framework declines to report`() {
        // Declining to report is not a contradiction; the interface address
        // stands on its own.
        val resolution = resolve(owner = GroupOwner(null, isThisDevice = true))

        assertTrue("expected Bound, got $resolution", resolution is InterfaceResolution.Bound)
    }

    @Test fun `binds when the glasses are the group owner and this phone is a client`() {
        val resolution = resolve(
            addresses = listOf(address("192.168.49.79", 24)),
            peer = "192.168.49.1",
            owner = GroupOwner(ipv4("192.168.49.1"), isThisDevice = false),
        )

        assertTrue("expected Bound, got $resolution", resolution is InterfaceResolution.Bound)
        assertEquals(ipv4("192.168.49.79"), (resolution as InterfaceResolution.Bound).local.address)
    }

    @Test fun `refuses a client with no reported group owner`() {
        assertRefused(
            resolve(
                addresses = listOf(address("192.168.49.79", 24)),
                peer = "192.168.49.1",
                owner = GroupOwner(null, isThisDevice = false),
            ),
            "Wi-Fi Direct reports no group-owner address for p2p0 while this phone is a client",
        )
    }

    @Test fun `refuses a client whose group owner is outside the interface prefix`() {
        assertRefused(
            resolve(
                addresses = listOf(address("192.168.49.79", 24)),
                peer = "192.168.49.5",
                owner = GroupOwner(ipv4("10.1.2.3"), isThisDevice = false),
            ),
            "Wi-Fi Direct group owner 10.1.2.3 is not a separate host inside " +
                "p2p0's prefix 192.168.49.79/24",
        )
    }

    @Test fun `re-resolving an unchanged interface binds the same address`() {
        val acquired = address("192.168.49.1", 24)

        val resolution = AndroidTransferNetwork.resolveInterfaceBinding(
            interfaceName = "p2p0",
            addresses = listOf(acquired),
            peer = ipv4("192.168.49.79"),
            expected = acquired,
        )

        assertEquals(InterfaceResolution.Bound(acquired), resolution)
    }

    @Test fun `refuses to rebind when the interface was readdressed after acquire`() {
        // The group came down and another one formed while a session was open:
        // a refusal, never a silent rebind to whatever is there now.
        val resolution = AndroidTransferNetwork.resolveInterfaceBinding(
            interfaceName = "p2p0",
            addresses = listOf(address("192.168.49.5", 24)),
            peer = ipv4("192.168.49.79"),
            expected = address("192.168.49.1", 24),
        )

        assertRefused(
            resolution,
            "Wi-Fi Direct interface p2p0 is now 192.168.49.5/24, " +
                "not the acquired 192.168.49.1/24",
        )
    }

    @Test fun `prefix arithmetic holds outside the framework's own 24`() {
        val local = address("10.4.0.1", 20)

        assertTrue(AndroidTransferNetwork.inPrefix(local, ipv4("10.4.15.254")))
        assertTrue(!AndroidTransferNetwork.inPrefix(local, ipv4("10.4.16.1")))
        assertTrue(AndroidTransferNetwork.isNetworkOrBroadcast(local, ipv4("10.4.0.0")))
        assertTrue(AndroidTransferNetwork.isNetworkOrBroadcast(local, ipv4("10.4.15.255")))
        assertTrue(!AndroidTransferNetwork.isNetworkOrBroadcast(local, ipv4("10.4.15.254")))
    }

    private fun resolve(
        addresses: List<InterfaceIpv4> = listOf(address("192.168.49.1", 24)),
        peer: String = "192.168.49.79",
        owner: GroupOwner = GroupOwner(ipv4("192.168.49.1"), isThisDevice = true),
    ): InterfaceResolution = AndroidTransferNetwork.resolveInterfaceBinding(
        interfaceName = "p2p0",
        addresses = addresses,
        peer = ipv4(peer),
        groupOwner = owner,
    )

    private fun assertRefused(resolution: InterfaceResolution, reason: String) {
        assertTrue("expected Unusable, got $resolution", resolution is InterfaceResolution.Unusable)
        assertEquals(reason, (resolution as InterfaceResolution.Unusable).reason)
    }

    private fun address(value: String, prefixLength: Int) = InterfaceIpv4(ipv4(value), prefixLength)

    private fun ipv4(value: String) = InetAddress.getByName(value) as Inet4Address
}
