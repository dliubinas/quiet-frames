package com.cy01.link.media

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake framework callbacks exercise discovery ordering, identity, association and cleanup. */
@OptIn(ExperimentalCoroutinesApi::class)
class P2pClientJoinTest {

    private val glasses = P2pPeer("DIRECT-xy-CY01DE5BF729AA01", "de:5b:f7:29:aa:01")
    private val identity = GlassesIdentity(bleMacAddress = "DE:5B:F7:29:AA:01")

    @Test
    fun `discovery starts before anything else`() = runTest {
        val ops = FakeP2pJoinOps()

        val refusal = join(ops).startDiscovery()

        assertEquals(null, refusal)
        assertEquals(listOf("initialize", "startPeerDiscovery"), ops.calls)
    }

    @Test
    fun `joining without having started discovery is refused`() = runTest {
        val ops = FakeP2pJoinOps()

        val outcome = join(ops).joinGlasses(identity)

        val refused = outcome as P2pJoinOutcome.Refused
        assertTrue(refused.reason.contains("discovery was never started"))
        assertTrue("nothing may be connected to", ops.connectedTo.isEmpty())
    }

    @Test
    fun `the matching peer is connected to and the phone ends up a client`() = runTest {
        val ops = FakeP2pJoinOps()
        ops.visiblePeers = listOf(P2pPeer("DIRECT-ab-SomeTV", "aa:bb:cc:dd:ee:ff"), glasses)
        val join = join(ops)

        join.startDiscovery()
        val outcome = join.joinGlasses(identity)

        val joined = outcome as P2pJoinOutcome.Joined
        assertEquals(listOf("de:5b:f7:29:aa:01"), ops.connectedTo)
        assertEquals("192.168.49.1", joined.groupOwnerAddress?.hostAddress)
        assertEquals("p2p0", joined.interfaceName)
        assertEquals(false, joined.isGroupOwner)
    }

    /**
     * HeyCyan imported successfully in a live session where the phone became
     * group owner. Carry the role through so the rendezvous can find the peer.
     */
    @Test
    fun `this phone becoming group owner is joined, not refused`() = runTest {
        val ops = FakeP2pJoinOps()
        ops.visiblePeers = listOf(glasses)
        ops.formGroupOnConnect = P2pConnectionSnapshot(
            groupFormed = true,
            groupOwnerAddress = "192.168.49.1",
            isGroupOwner = true,
        )
        val join = join(ops)

        join.startDiscovery()
        val outcome = join.joinGlasses(identity)

        val joined = outcome as P2pJoinOutcome.Joined
        assertTrue(joined.isGroupOwner)
    }

    /** No MAC and no Wi-Fi name means nothing can be identified — not that anything matches. */
    @Test
    fun `an unidentifiable glasses is refused before any connect`() = runTest {
        val ops = FakeP2pJoinOps()
        ops.visiblePeers = listOf(P2pPeer("DIRECT-ab-SomeTV", "aa:bb:cc:dd:ee:ff"))
        val join = join(ops)

        join.startDiscovery()
        val outcome = join.joinGlasses(GlassesIdentity(bleMacAddress = null))

        assertTrue(outcome is P2pJoinOutcome.Refused)
        assertTrue("no peer may be connected to", ops.connectedTo.isEmpty())
    }

    /** Ambiguity is a refusal everywhere else in this adapter, and it is one here. */
    @Test
    fun `two peers answering to the same identity are refused, not picked between`() = runTest {
        val ops = FakeP2pJoinOps()
        ops.visiblePeers = listOf(glasses, glasses.copy(deviceAddress = "11:22:33:44:55:66"))
        val join = join(ops)

        join.startDiscovery()
        val outcome = join.joinGlasses(identity)

        assertTrue(outcome is P2pJoinOutcome.Refused)
        assertTrue(ops.connectedTo.isEmpty())
    }

    @Test
    fun `a discovery timeout refuses before any connect`() = runTest {
        val ops = FakeP2pJoinOps()
        val join = join(ops)

        join.startDiscovery()
        val outcome = join.joinGlasses(identity)

        val refused = outcome as P2pJoinOutcome.Refused
        assertTrue(refused.reason.contains("No unique Wi-Fi Direct peer"))
        assertTrue(ops.connectedTo.isEmpty())
    }

    @Test
    fun `a failed connect stops after one request`() = runTest {
        val ops = FakeP2pJoinOps().apply {
            visiblePeers = listOf(glasses)
            connectFailures = 1
        }
        val join = join(ops)

        join.startDiscovery()
        val outcome = join.joinGlasses(identity)

        assertTrue(outcome is P2pJoinOutcome.Refused)
        assertEquals(1, ops.connectedTo.size)
    }

    @Test
    fun `a group that never forms is refused`() = runTest {
        val ops = FakeP2pJoinOps()
        ops.visiblePeers = listOf(glasses)
        ops.formGroupOnConnect = null
        val join = join(ops)

        join.startDiscovery()
        val outcome = join.joinGlasses(identity)

        val refused = outcome as P2pJoinOutcome.Refused
        assertTrue(refused.reason.contains("No Wi-Fi Direct group was formed"))
    }

    @Test
    fun `a missing peer callback is bounded by the discovery deadline`() = runTest {
        val framework = FakeP2pJoinOps()
        val ops = object : P2pJoinOps by framework {
            override suspend fun peers(channel: P2pChannel): List<P2pPeer> = awaitCancellation()
        }
        val join = P2pClientJoin(ops)
        join.startDiscovery()

        val outcome = join.joinGlasses(identity) as P2pJoinOutcome.Refused

        assertTrue(outcome.reason.contains("No unique Wi-Fi Direct peer"))
        assertEquals(12_000L, testScheduler.currentTime)
        assertTrue(framework.connectedTo.isEmpty())
    }

    @Test
    fun `a missing association callback is bounded by the association deadline`() = runTest {
        val framework = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val ops = object : P2pJoinOps by framework {
            override suspend fun connectionInfo(channel: P2pChannel): P2pConnectionSnapshot = awaitCancellation()
        }
        val join = P2pClientJoin(ops)
        join.startDiscovery()

        val outcome = join.joinGlasses(identity) as P2pJoinOutcome.Refused

        assertTrue(outcome.reason.contains("No Wi-Fi Direct group was formed"))
        assertEquals(25_000L, testScheduler.currentTime)
        assertEquals(1, framework.connectedTo.size)
    }

    /** A permission failure at discovery is reported, not thrown at the caller. */
    @Test
    fun `discovery that cannot start is a visible refusal`() = runTest {
        val ops = FakeP2pJoinOps()
        ops.discoveryFailure = SecurityException("NEARBY_WIFI_DEVICES not granted")

        val refusal = join(ops).startDiscovery()

        assertTrue(refusal!!.reason.contains("could not be started"))
        assertTrue(refusal.reason.contains("NEARBY_WIFI_DEVICES"))
    }

    /** Teardown cancels what this join started, and never removes a group. */
    @Test
    fun `cancelling stops the connection and the discovery it started`() = runTest {
        val ops = FakeP2pJoinOps()
        ops.visiblePeers = listOf(glasses)
        val join = join(ops)

        join.startDiscovery()
        join.joinGlasses(identity)
        join.cancelConnect()
        join.close()

        assertTrue(ops.calls.contains("cancelConnect"))
        assertTrue(ops.calls.contains("stopPeerDiscovery"))
        assertTrue(ops.calls.contains("closeChannel"))
        assertTrue(
            "no group may ever be removed by the join path",
            ops.calls.none { it.contains("removeGroup") },
        )
    }

    private fun join(ops: FakeP2pJoinOps) = P2pClientJoin(ops)
}
