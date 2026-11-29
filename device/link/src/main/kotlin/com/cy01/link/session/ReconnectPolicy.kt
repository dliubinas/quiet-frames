package com.cy01.link.session

import com.cy01.link.DisconnectCause
import kotlin.math.min
import kotlin.random.Random

/**
 * How long to wait before the next connection attempt, and whether to bother.
 *
 * Extracted as a pure class so the whole reconnection story — which is otherwise
 * only reachable by unplugging real glasses — is unit-testable.
 */
class ReconnectPolicy(
    private val baseDelayMs: Long = 1_000L,
    private val maxDelayMs: Long = 30_000L,
    private val stableConnectionMs: Long = 30_000L,
    private val directAttemptsBeforeAutoConnect: Int = 3,
    private val random: Random = Random.Default,
) {

    /**
     * Delay before attempt number [failureStreak] (1-based).
     *
     * Exponential with jitter, capped. The jitter is not decoration: glasses and
     * phone often come back into range together after the same interruption, and
     * a fixed schedule makes both sides retry in lockstep.
     */
    fun delayMsFor(failureStreak: Int): Long {
        require(failureStreak >= 1) { "failureStreak is 1-based, got $failureStreak" }
        val exponential = baseDelayMs shl min(failureStreak - 1, EXPONENT_CAP)
        val capped = min(exponential, maxDelayMs)
        // Full jitter over [capped/2, capped].
        val half = capped / 2
        return half + random.nextLong(half + 1)
    }

    /**
     * Whether to ask the stack to manage the connection rather than attempting it
     * directly.
     *
     * `autoConnect = false` is fast and direct, which is what you want for the
     * first few tries. After those, `autoConnect = true` hands the job to the
     * Bluetooth stack: slower to fire but battery-friendly and, crucially, it
     * survives the glasses being out of range indefinitely rather than burning a
     * retry loop. This pairing is also the standard mitigation for GATT 133.
     */
    fun useAutoConnect(failureStreak: Int): Boolean =
        failureStreak > directAttemptsBeforeAutoConnect

    /**
     * Whether a cause should count toward the failure streak.
     *
     * A clean local or remote teardown is not evidence of a problem, so it must
     * not push the backoff up; treating it as failure makes an ordinary
     * disconnect-reconnect cycle progressively slower for no reason.
     */
    fun countsAsFailure(cause: DisconnectCause): Boolean = when (cause) {
        DisconnectCause.LocalRequest,
        DisconnectCause.RemoteDisconnect,
        -> false

        else -> true
    }

    /**
     * Whether reconnection is worth attempting at all.
     *
     * Note what keeps retrying: link loss and 133 retry indefinitely at the
     * ceiling, because glasses go out of range as a matter of course and giving
     * up would mean the app silently stops working after a walk to the kitchen.
     * What stops is anything only the owner can fix.
     */
    fun isRetryable(cause: DisconnectCause): Boolean = when (cause) {
        DisconnectCause.BluetoothOff,
        DisconnectCause.PermissionLost,
        DisconnectCause.LocalRequest,
        -> false

        else -> true
    }

    /** A connection that held this long resets the streak. */
    fun wasStable(connectedForMs: Long): Boolean = connectedForMs >= stableConnectionMs

    private companion object {
        /** Beyond this the cap dominates anyway; shifting further risks overflow. */
        const val EXPONENT_CAP = 16
    }
}
