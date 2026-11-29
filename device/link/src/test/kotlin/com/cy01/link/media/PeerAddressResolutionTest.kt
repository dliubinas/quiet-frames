package com.cy01.link.media

import com.cy01.link.media.AndroidTransferNetwork.Companion.resolvePeerAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Synthetic address-policy tests cover BLE, framework and operator inputs.
 * The observed import had the phone as group owner.
 */
class PeerAddressResolutionTest {

    private fun ipv4(value: String) = InetAddress.getByName(value) as Inet4Address

    @Test
    fun `the BLE report is used when it is the only source`() {
        val resolved = resolvePeerAddress(
            reported = "192.168.49.1",
            groupOwnerAddress = null,
            ownerProvided = null,
        ) as PeerResolution.Resolved

        assertEquals(ipv4("192.168.49.1"), resolved.peer)
        assertEquals(PeerSource.BLE_REPORT, resolved.source)
    }

    /**
     * For a phone acting as client, the group owner address identifies the
     * glasses even before a BLE address report arrives.
     */
    @Test
    fun `the group owner address is used when there is no BLE report`() {
        val resolved = resolvePeerAddress(
            reported = null,
            groupOwnerAddress = ipv4("192.168.49.1"),
            ownerProvided = null,
        ) as PeerResolution.Resolved

        assertEquals(ipv4("192.168.49.1"), resolved.peer)
        assertEquals(PeerSource.GROUP_OWNER, resolved.source)
    }

    @Test
    fun `agreeing sources resolve to the agreed address`() {
        val resolved = resolvePeerAddress(
            reported = "192.168.49.1",
            groupOwnerAddress = ipv4("192.168.49.1"),
            ownerProvided = null,
        ) as PeerResolution.Resolved

        assertEquals(ipv4("192.168.49.1"), resolved.peer)
    }

    /**
     * The point of accepting two sources is that they corroborate each other. When they disagree,
     * one is describing a different group or a stale session, and choosing either would be a guess.
     * Refusal has no fallback here, exactly as it has none in the interface binding.
     */
    @Test
    fun `disagreeing sources are refused rather than ranked`() {
        val unusable = resolvePeerAddress(
            reported = "192.168.49.1",
            groupOwnerAddress = ipv4("192.168.49.8"),
            ownerProvided = null,
        ) as PeerResolution.Unusable

        assertTrue(unusable.reason.contains("192.168.49.1"))
        assertTrue(unusable.reason.contains("192.168.49.8"))
        assertTrue(
            "The refusal must say it is declining to guess, got: ${unusable.reason}",
            unusable.reason.contains("refusing to guess"),
        )
    }

    /**
     * The caller passes null when this phone owns the group, because then the owner address is our
     * own and says nothing about a peer. This pins that a null owner address does not become a
     * silent fallback to something else.
     */
    @Test
    fun `owning the group leaves no owner address to fall back on`() {
        val unusable = resolvePeerAddress(
            reported = null,
            groupOwnerAddress = null,
            ownerProvided = null,
        ) as PeerResolution.Unusable

        assertTrue(unusable.reason.contains("No BLE-reported address"))
    }

    @Test
    fun `an owner-provided address is the last resort, not a preference`() {
        val fallback = resolvePeerAddress(
            reported = null,
            groupOwnerAddress = null,
            ownerProvided = "192.168.49.20",
        ) as PeerResolution.Resolved
        assertEquals(PeerSource.OWNER_PROVIDED, fallback.source)

        // With anything authoritative present, the manual value is not consulted.
        val authoritative = resolvePeerAddress(
            reported = null,
            groupOwnerAddress = ipv4("192.168.49.1"),
            ownerProvided = "192.168.49.20",
        ) as PeerResolution.Resolved
        assertEquals(PeerSource.GROUP_OWNER, authoritative.source)
        assertEquals(ipv4("192.168.49.1"), authoritative.peer)
    }

    @Test
    fun `an unusable BLE report is refused rather than skipped`() {
        val unusable = resolvePeerAddress(
            reported = "8.8.8.8",
            groupOwnerAddress = null,
            ownerProvided = "192.168.49.20",
        )
        assertTrue(
            "A bad authoritative report must not silently fall through to the manual address",
            unusable is PeerResolution.Unusable,
        )
    }

    @Test
    fun `an unusable owner-provided address is refused`() {
        val unusable = resolvePeerAddress(
            reported = null,
            groupOwnerAddress = null,
            ownerProvided = "not-an-address",
        )
        assertTrue(unusable is PeerResolution.Unusable)
    }

    @Test
    fun `a blank report is treated as absent, not as a value`() {
        val resolved = resolvePeerAddress(
            reported = "   ",
            groupOwnerAddress = ipv4("192.168.49.1"),
            ownerProvided = null,
        ) as PeerResolution.Resolved
        assertEquals(PeerSource.GROUP_OWNER, resolved.source)
    }
}
