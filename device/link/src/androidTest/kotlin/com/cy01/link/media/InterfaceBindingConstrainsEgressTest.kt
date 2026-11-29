package com.cy01.link.media

import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Measures whether `SO_BINDTOIFINDEX` confines traffic to the selected interface.
 *
 * [SoBindToIfIndexSupportTest] observed on device that this OEM accepts option 62 even
 * for a nonexistent interface index. Establishing where packets can go requires a
 * connection attempt after the bind.
 *
 * The experiment has a positive control, which is what makes a negative result meaningful:
 *
 * - bind to the routable interface and connect to the gateway — **must reach the network**
 * - bind an otherwise identical socket to a blackhole interface and connect to the same
 *   gateway — **must not reach it**
 *
 * "Reached" is judged by the failure mode, not by success: a refused connection proves the
 * packet got somewhere and was answered, whereas a timeout or an unreachable error proves it
 * did not. Both outcomes of the positive control therefore count as reachable.
 *
 * **This test sends real traffic** — TCP connects to the local gateway only. Nothing leaves
 * the LAN, no glasses are involved and no CY01 command is issued. It is skipped unless a
 * gateway is supplied explicitly. Substitute the reachable local gateway for the
 * documentation address in this example.
 *
 * ```
 * gradlew :device:link:connectedDebugAndroidTest \
 *   -Pandroid.testInstrumentationRunnerArguments.egressGateway=192.0.2.23
 * ```
 */
@RunWith(AndroidJUnit4::class)
class InterfaceBindingConstrainsEgressTest {

    private companion object {
        const val TAG = "CY01_EGRESS_PROBE"
        const val PORT = 80
        const val TIMEOUT_MS = 3_000
    }

    private val gateway: String?
        get() = InstrumentationRegistry.getArguments().getString("egressGateway")

    private fun indexOf(prefix: String): Int? =
        NetworkInterface.getNetworkInterfaces().toList()
            .firstOrNull { it.isUp && !it.isLoopback && it.index > 0 && it.name.startsWith(prefix) }
            ?.index

    /** What actually happened at the network layer, rather than merely pass/fail. */
    private enum class Reach { CONNECTED, REFUSED, UNREACHABLE, TIMED_OUT, OTHER }

    private fun reachGateway(target: String, boundTo: Int): Reach {
        Socket().use { socket ->
            socket.bind(InetSocketAddress(0))
            bindSocketToInterface(socket, boundTo)
            return try {
                socket.connect(InetSocketAddress(target, PORT), TIMEOUT_MS)
                Reach.CONNECTED
            } catch (timeout: SocketTimeoutException) {
                Reach.TIMED_OUT
            } catch (failure: Exception) {
                val errno = generateSequence<Throwable>(failure) { it.cause }
                    .filterIsInstance<ErrnoException>()
                    .firstOrNull()
                    ?.errno
                when (errno) {
                    OsConstants.ECONNREFUSED -> Reach.REFUSED
                    OsConstants.ENETUNREACH, OsConstants.EHOSTUNREACH -> Reach.UNREACHABLE
                    else -> {
                        Log.i(TAG, "unclassified outcome: $failure (errno=$errno)")
                        Reach.OTHER
                    }
                }
            }
        }
    }

    /**
     * Positive control. Without this, a negative result in the test below would be
     * worthless — it would be indistinguishable from "this network is simply unreachable".
     */
    @Test
    fun aSocketBoundToTheRoutableInterfaceReachesTheGateway() {
        val target = gateway
        assumeTrue("Supply -P...egressGateway=<ip> to run the egress probe", target != null)
        val wlan = indexOf("wlan") ?: error("No wlan interface to use as the positive control")

        val reach = reachGateway(target!!, wlan)
        Log.i(TAG, "CONTROL: bound to wlan(index=$wlan) -> $target:$PORT = $reach")
        assertTrue(
            "Positive control failed: a wlan-bound socket could not reach $target ($reach). " +
                "Without it the constraint result below proves nothing.",
            reach == Reach.CONNECTED || reach == Reach.REFUSED,
        )
    }

    /**
     * The measurement. A socket bound to a blackhole interface must not reach a gateway that
     * is only routable via wlan.
     *
     * A connection or refusal on the dummy-bound socket means packets reached the
     * gateway through another interface despite a successful bind. The transfer
     * transport depends on the OEM enforcing that interface boundary.
     */
    @Test
    fun aSocketBoundToABlackholeInterfaceCannotReachTheGateway() {
        val target = gateway
        assumeTrue("Supply -P...egressGateway=<ip> to run the egress probe", target != null)
        val blackhole = indexOf("dummy")
        assumeTrue("No dummy interface on this device to use as the blackhole", blackhole != null)

        val reach = reachGateway(target!!, blackhole!!)
        Log.i(TAG, "CONSTRAINT: bound to dummy(index=$blackhole) -> $target:$PORT = $reach")
        assertTrue(
            "SO_BINDTOIFINDEX did not constrain egress: a socket bound to the blackhole " +
                "interface still reached $target ($reach). This OEM did not enforce the " +
                "socket's interface boundary.",
            reach == Reach.UNREACHABLE || reach == Reach.TIMED_OUT,
        )
    }
}
