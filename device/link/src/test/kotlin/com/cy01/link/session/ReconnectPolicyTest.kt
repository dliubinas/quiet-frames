package com.cy01.link.session

import com.cy01.link.DisconnectCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ReconnectPolicyTest {

    /** Fixed jitter so the exponential shape can be asserted exactly. */
    private val noJitter = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextLong(until: Long): Long = 0L
    }

    private val policy = ReconnectPolicy(random = noJitter)

    @Test
    fun `backoff doubles until it reaches the ceiling`() {
        // With zero jitter each delay is half the exponential window.
        assertEquals(500L, policy.delayMsFor(1))
        assertEquals(1_000L, policy.delayMsFor(2))
        assertEquals(2_000L, policy.delayMsFor(3))
        assertEquals(4_000L, policy.delayMsFor(4))
    }

    @Test
    fun `backoff is capped rather than growing without bound`() {
        val far = policy.delayMsFor(30)

        assertTrue("expected the 30s cap, got $far", far <= 30_000L)
        assertEquals(policy.delayMsFor(20), far)
    }

    /**
     * Jitter is not decoration. Glasses and phone often come back into range
     * after the same interruption, and a fixed schedule makes both sides retry
     * in lockstep.
     */
    @Test
    fun `jitter spreads delays across the window`() {
        val jittered = ReconnectPolicy(random = Random(seed = 1))

        val samples = (1..40).map { jittered.delayMsFor(4) }.toSet()

        assertTrue("expected varied delays, got $samples", samples.size > 1)
        // Step 4 is an 8s exponential window, and full jitter spans its upper half.
        assertTrue(
            "jitter must stay inside the window, got $samples",
            samples.all { it in 4_000L..8_000L },
        )
    }

    /**
     * `autoConnect = false` is fast and direct, which is what the first few
     * attempts want. Switching to stack-managed connection afterwards is the
     * standard mitigation for GATT 133, and it survives the glasses being out of
     * range indefinitely instead of burning a retry loop.
     */
    @Test
    fun `direct attempts come first, then the stack takes over`() {
        assertFalse(policy.useAutoConnect(1))
        assertFalse(policy.useAutoConnect(3))
        assertTrue(policy.useAutoConnect(4))
    }

    @Test
    fun `clean teardowns do not count as failures`() {
        assertFalse(policy.countsAsFailure(DisconnectCause.LocalRequest))
        assertFalse(policy.countsAsFailure(DisconnectCause.RemoteDisconnect))
        assertTrue(policy.countsAsFailure(DisconnectCause.Gatt133))
        assertTrue(policy.countsAsFailure(DisconnectCause.LinkLoss))
        assertTrue(policy.countsAsFailure(DisconnectCause.Timeout))
    }

    /**
     * What keeps retrying matters as much as what stops. Link loss and 133 retry
     * indefinitely because going out of range is routine; only things the owner
     * has to fix are terminal.
     */
    @Test
    fun `only owner-fixable causes stop retrying`() {
        assertFalse(policy.isRetryable(DisconnectCause.BluetoothOff))
        assertFalse(policy.isRetryable(DisconnectCause.PermissionLost))
        assertFalse(policy.isRetryable(DisconnectCause.LocalRequest))

        assertTrue(policy.isRetryable(DisconnectCause.LinkLoss))
        assertTrue(policy.isRetryable(DisconnectCause.Gatt133))
        assertTrue(policy.isRetryable(DisconnectCause.ContendedByOtherApp))
        assertTrue(policy.isRetryable(DisconnectCause.SubscriptionFailed))
    }

    @Test
    fun `a connection that held is treated as stable`() {
        assertFalse(policy.wasStable(connectedForMs = 5_000L))
        assertTrue(policy.wasStable(connectedForMs = 30_000L))
        assertTrue(policy.wasStable(connectedForMs = 120_000L))
    }

    @Test
    fun `the streak is one-based and rejects zero`() {
        val failure = runCatching { policy.delayMsFor(0) }

        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }
}
