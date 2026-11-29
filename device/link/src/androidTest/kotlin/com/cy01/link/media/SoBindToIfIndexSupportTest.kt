package com.cy01.link.media

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * Measures whether this device's kernel and OEM stack actually accept
 * `SO_BINDTOIFINDEX` (Linux UAPI option 62). The media path requires a successful
 * bind before every connect and has no default-network fallback.
 *
 * Kernel support and the permissions of the app UID require an on-device check.
 * If the option fails here, the media path stops before sending any requests.
 *
 * **This test sends no traffic.** It binds sockets to a local ephemeral port, sets a socket
 * option and closes. It never connects anywhere, never touches the glasses,
 * and needs no Wi-Fi Direct group — the option's acceptance is a property of the kernel, not
 * of which interface is passed or who owns a P2P group.
 */
@RunWith(AndroidJUnit4::class)
class SoBindToIfIndexSupportTest {

    private companion object {
        const val TAG = "CY01_BIND_PROBE"
    }

    /**
     * Prefers a real wireless interface so the headline measurement is taken on the kind of
     * interface production actually binds to, falling back to any up, non-loopback one. The
     * option itself is index-agnostic, so the fallback does not weaken the result.
     */
    private fun probeInterface(): Pair<String, Int> {
        val usable = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && it.index > 0 }
        val candidate = usable.firstOrNull { it.name.startsWith("wlan") }
            ?: usable.firstOrNull { it.name.startsWith("p2p") }
            ?: usable.firstOrNull()
            ?: error("No up, non-loopback interface to probe")
        return candidate.name to candidate.index
    }

    /**
     * The production sequence from [InterfaceBoundConnector.connect], stopping short of
     * connect: bind a source address, then set the interface option. This is the measurement.
     */
    @Test
    fun kernelAcceptsSoBindToIfIndexOnAFreshSocket() {
        val (name, index) = probeInterface()
        Log.i(TAG, "probe interface=$name index=$index")
        Log.i(TAG, "kernel=${System.getProperty("os.version")} sdk=${android.os.Build.VERSION.SDK_INT}")

        Socket().use { socket ->
            socket.bind(InetSocketAddress(0))
            try {
                bindSocketToInterface(socket, index)
            } catch (denied: Throwable) {
                Log.e(TAG, "REJECTED: $name/$index -> ${denied::class.java.name}: ${denied.message}")
                fail(
                    "This OEM rejected SO_BINDTOIFINDEX on $name (index $index): $denied. " +
                        "The media path has no fallback and would stop before sending a request.",
                )
            }
            Log.i(TAG, "ACCEPTED: SO_BINDTOIFINDEX=$index on $name")
        }
    }

    /**
     * Checks whether setting a positive interface index also proves that the interface exists.
     *
     * A nonexistent-but-positive index is **accepted**. That is correct Linux behaviour, not
     * a broken option: `sock_bindtoindex_locked` rejects only `ifindex < 0` and then writes
     * `sk->sk_bound_dev_if` — it never checks that the interface exists. The binding takes
     * effect at routing time, so a dead index yields an unroutable socket rather than a
     * setsockopt error.
     *
     * A vanished interface is silent at this layer. The fail-closed guarantee
     * depends on [InterfaceBoundConnector]'s explicit `checkInterface()` calls
     * around the bind.
     */
    @Test
    fun theKernelValidatesOnlyTheSignOfTheIndexNotItsExistence() {
        Socket().use { socket ->
            socket.bind(InetSocketAddress(0))
            val nonexistent = runCatching { bindSocketToInterface(socket, 9_999) }
            Log.i(
                TAG,
                "nonexistent index 9999: " +
                    if (nonexistent.isSuccess) "ACCEPTED (no existence check)"
                    else "refused (${nonexistent.exceptionOrNull()})",
            )
            assertTrue(
                "Expected the kernel to accept a nonexistent positive index, matching " +
                    "sock_bindtoindex_locked; if this now fails the kernel gained a check and " +
                    "the lost-interface check should be revisited",
                nonexistent.isSuccess,
            )
        }
    }

    /** The one thing the kernel does reject: a negative index. `require` catches it first. */
    @Test
    fun aNegativeInterfaceIndexIsRefused() {
        Socket().use { socket ->
            socket.bind(InetSocketAddress(0))
            val negative = runCatching { bindSocketToInterface(socket, -1) }
            Log.i(TAG, "negative index -1: refused with ${negative.exceptionOrNull()}")
            assertTrue("A negative index must never be accepted", negative.isFailure)
        }
    }

    /**
     * The Linux kernel requires `CAP_NET_RAW` only to *re*-bind an already
     * device-bound socket, and that an ordinary app can perform the first bind. Production
     * only ever binds once, so this documents the boundary rather than asserting a
     * requirement: the outcome is logged either way.
     */
    @Test
    fun rebindingAnAlreadyBoundSocketIsRecordedNotRequired() {
        val (name, index) = probeInterface()
        Socket().use { socket ->
            socket.bind(InetSocketAddress(0))
            bindSocketToInterface(socket, index)
            val outcome = runCatching { bindSocketToInterface(socket, index) }
            Log.i(
                TAG,
                "re-bind to same index on $name: " +
                    if (outcome.isSuccess) "permitted" else "refused (${outcome.exceptionOrNull()})",
            )
        }
    }
}
