package com.cy01.link.media

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline coverage for phone-side teardown. Cancelling discovery, closing
 * the P2P channel and releasing the binding belong here. The guarded calling
 * flow owns the BLE exit and conditional reset.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferTeardownTest {
    @Test fun `guarded import reports cancel failure and still stops discovery closes and releases`() = runTest {
        val ops = FakeP2pJoinOps().apply { cancelFailure = IllegalStateException("scripted framework refusal") }
        val join = P2pClientJoin(ops)
        join.startDiscovery()
        var released = 0
        val result = TransferTeardown(join, releaseBinding = { released++ }, reportCancelFailures = true).run()
        assertTrue(result.steps.any { it.contains("P2P cancel failed: scripted framework refusal") })
        assertEquals(1, ops.calls.count { it == "cancelConnect" })
        assertEquals(1, ops.calls.count { it == "stopPeerDiscovery" })
        assertEquals(1, ops.calls.count { it == "closeChannel" })
        assertEquals(1, released)
    }

    @Test
    fun `teardown cancels P2P and releases the binding`() = runTest {
        val ops = FakeP2pJoinOps()
        val join = P2pClientJoin(ops)
        join.startDiscovery()
        var released = false

        val record = TransferTeardown(
            join = join,
            releaseBinding = { released = true },
        ).run()

        assertTrue(record.steps.contains("P2P connection and discovery cancelled"))
        assertTrue(record.steps.contains("interface binding token released"))
        assertTrue(released)
    }

    /**
     * The teardown record describes phone-side cleanup so it stays accurate
     * when the calling flow has already sent the BLE exit.
     */
    @Test
    fun `no BLE command is sent and the record says the calling flow owns the exit`() = runTest {
        val join = P2pClientJoin(FakeP2pJoinOps())

        val record = TransferTeardown(join).run()

        val exitStep = record.steps.single { it.startsWith("teardown sent no BLE command") }
        assertTrue(exitStep.contains("calling flow owns BLE cleanup"))
        assertFalse(exitStep.contains("no BLE exit command sent"))
    }

    /** Group removal requires an explicit opt-in. */
    @Test
    fun `no group is removed and the record says so`() = runTest {
        val ops = FakeP2pJoinOps()
        val join = P2pClientJoin(ops)

        val record = TransferTeardown(join).run()

        assertTrue(record.steps.any { it.contains("group not removed") })
        assertTrue(ops.calls.none { it.contains("removeGroup") })
    }

    /**
     * A teardown that gave up halfway because one step failed would leave more
     * behind than one that kept going. Every step runs, and the failure is
     * recorded rather than thrown.
     */
    @Test
    fun `a failing step does not stop the rest of the teardown`() = runTest {
        val join = P2pClientJoin(FakeP2pJoinOps())

        val record = TransferTeardown(
            join = join,
            releaseBinding = { throw IllegalStateException("token already gone") },
        ).run()

        assertTrue(record.steps.any { it.contains("binding release failed") })
        assertTrue(record.steps.any { it.contains("teardown sent no BLE command") })
    }

    /** Safe to run twice, because failure paths and cancellation can both reach it. */
    @Test
    fun `teardown is idempotent`() = runTest {
        val join = P2pClientJoin(FakeP2pJoinOps())
        val teardown = TransferTeardown(join)

        val first = teardown.run()
        val second = teardown.run()

        assertEquals(first.steps.size, second.steps.size)
    }
}
