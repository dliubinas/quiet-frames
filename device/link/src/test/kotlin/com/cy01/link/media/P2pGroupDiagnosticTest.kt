package com.cy01.link.media

import android.Manifest
import android.app.Application
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import java.net.InetAddress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

/**
 * Covers the safety-critical shape of the phone-only P2P check: it refuses a
 * group it did not create, it removes its own group on every exit path, and it
 * never hides a failure. The Android calls are faked deliberately — a shadow
 * `WifiP2pManager` would only echo what the test scripts, and the real
 * question ("does Android expose a P2P `Network`?") is answered by the phone
 * run, not here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class P2pGroupDiagnosticTest {
    private lateinit var application: Application
    private lateinit var connectivity: ConnectivityManager

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        connectivity = application.getSystemService(ConnectivityManager::class.java)
    }

    @Test
    fun `permission denial makes no P2P call and reports the refusal`() = runTest {
        shadowOf(application).denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        val ops = FakeP2pOps()

        val report = diagnostic(ops, StandardTestDispatcher(testScheduler)).run {}

        assertEquals(P2pDiagnosticOutcome.PERMISSION_DENIED, report.outcome)
        assertEquals("no channel may even be opened", 0, ops.initializeCalls)
        assertFalse(ops.created)
        assertFalse(ops.removed)
        assertFalse(ops.closed)
        assertNotNull(report.failure)
    }

    @Test
    fun `refuses a pre-existing group and never removes it`() = runTest {
        val ops = FakeP2pOps().apply {
            preexistingGroupFormed = true
            preexistingGroup = P2pGroupSnapshot("p2p-wlan0-0", true, "DIRECT-other", 2)
        }

        val report = diagnostic(ops, StandardTestDispatcher(testScheduler)).run {}

        assertEquals(P2pDiagnosticOutcome.REFUSED_GROUP_EXISTS, report.outcome)
        assertEquals("DIRECT-other", report.existingGroup?.networkName)
        assertFalse("must never create", ops.created)
        assertFalse("must never remove what it did not create", ops.removed)
        assertTrue("its own channel still closes", ops.closed)
    }

    @Test
    fun `creates, resolves, reports and removes its own group`() = runTest {
        addNetwork(netId = 10, interfaceName = P2P, wifi = true)
        val ops = FakeP2pOps()

        val report = diagnostic(ops, StandardTestDispatcher(testScheduler)).run {}

        assertEquals(P2pDiagnosticOutcome.NETWORK_AVAILABLE, report.outcome)
        assertEquals(P2P, report.interfaceName)
        assertNotNull(report.network)
        assertEquals(listOf("192.168.49.1/24"), report.linkAddresses)
        assertTrue(report.routes.single().contains("dev $P2P"))
        assertTrue(ops.created)
        assertTrue(ops.removed)
        assertTrue(ops.closed)
        assertEquals(true, report.groupRemoved)
    }

    @Test
    fun `a formed group with no matching Network is outcome B and still removed`() = runTest {
        addNetwork(netId = 10, interfaceName = "wlan0", wifi = true)
        val ops = FakeP2pOps()

        val report = diagnostic(ops, StandardTestDispatcher(testScheduler)).run {}

        assertEquals(P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK, report.outcome)
        assertTrue(
            "the visible failure must name the missing Network",
            report.networkFailure!!.contains("No Android Network matches"),
        )
        assertTrue("outcome B is the most valuable result, but cleanup is not optional", ops.removed)
    }

    @Test
    fun `a group that never forms is outcome C and is still removed`() = runTest {
        val ops = FakeP2pOps().apply { pollsUntilFormed = Int.MAX_VALUE }

        val report = diagnostic(
            ops,
            StandardTestDispatcher(testScheduler),
            timeoutMs = 1_500,
        ).run {}

        assertEquals(P2pDiagnosticOutcome.GROUP_NOT_FORMED, report.outcome)
        assertTrue(ops.created)
        assertTrue(ops.removed)
        assertNotNull(report.failure)
    }

    @Test
    fun `createGroup failure is outcome C with the platform reason and no removal`() = runTest {
        val ops = FakeP2pOps().apply {
            createFailure = IllegalStateException("Wi-Fi Direct request failed (reason 2)")
        }

        val report = diagnostic(ops, StandardTestDispatcher(testScheduler)).run {}

        assertEquals(P2pDiagnosticOutcome.GROUP_NOT_FORMED, report.outcome)
        assertEquals("Wi-Fi Direct request failed (reason 2)", report.failure)
        assertFalse("nothing was created, so nothing is removed", ops.removed)
        assertTrue(ops.closed)
    }

    @Test
    fun `an exception after creation still removes the group`() = runTest {
        addNetwork(netId = 10, interfaceName = P2P, wifi = true)
        val ops = FakeP2pOps().apply {
            groupInfoFailure = IllegalStateException("Timed out reading the created group")
        }

        val report = diagnostic(ops, StandardTestDispatcher(testScheduler)).run {}

        assertEquals(P2pDiagnosticOutcome.FAILED, report.outcome)
        assertEquals("Timed out reading the created group", report.failure)
        assertTrue("the group exists, so the finally must remove it", ops.created)
        assertTrue(ops.removed)
        assertEquals(true, report.groupRemoved)
    }

    @Test
    fun `removal failure is recorded rather than hidden`() = runTest {
        addNetwork(netId = 10, interfaceName = P2P, wifi = true)
        val ops = FakeP2pOps().apply {
            removeFailure = IllegalStateException("Wi-Fi Direct request failed (reason 3)")
        }

        val report = diagnostic(ops, StandardTestDispatcher(testScheduler)).run {}

        assertEquals(false, report.groupRemoved)
        assertEquals("Wi-Fi Direct request failed (reason 3)", report.removalFailure)
    }

    @Test
    fun `the dwell ticks a countdown and an early release ends it`() = runTest {
        addNetwork(netId = 10, interfaceName = P2P, wifi = true)
        val ops = FakeP2pOps()
        val diagnostic = diagnostic(ops, StandardTestDispatcher(testScheduler), dwellMs = 60_000)
        val progress = mutableListOf<P2pDiagnosticProgress>()
        var report: P2pDiagnosticReport? = null

        val job = launch { report = diagnostic.run { progress += it } }
        runCurrent()
        advanceTimeBy(2_500)
        runCurrent()

        val holding = progress.filter { it.phase == P2pDiagnosticPhase.HOLDING_FOR_ADB }
        assertTrue("the dwell must be visible while the group is up", holding.isNotEmpty())
        assertTrue("the countdown must move", holding.last().remainingMs!! < 60_000)

        diagnostic.releaseDwell()
        advanceUntilIdle()

        assertTrue(job.isCompleted)
        assertTrue(ops.removed)
        assertTrue("release must end the dwell early", report!!.dwellMs < 60_000)
    }

    @Test
    fun `cancelling during the dwell still removes the group`() = runTest {
        addNetwork(netId = 10, interfaceName = P2P, wifi = true)
        val ops = FakeP2pOps()
        val diagnostic = diagnostic(ops, StandardTestDispatcher(testScheduler), dwellMs = 60_000)

        val job = launch { diagnostic.run {} }
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertFalse(ops.removed)

        job.cancel()
        advanceUntilIdle()

        assertTrue(job.isCancelled)
        assertTrue("the finally must remove the group even when the caller is gone", ops.removed)
        assertTrue(ops.closed)
    }

    @Test
    fun `records the group interface address and source address bind probe`() = runTest {
        addNetwork(netId = 10, interfaceName = "wlan0", wifi = true)
        val ops = FakeP2pOps()
        val probed = mutableListOf<String>()

        val report = diagnostic(
            ops, StandardTestDispatcher(testScheduler),
            interfaceAddresses = { name ->
                if (name == P2P) listOf(InterfaceIpv4(ipv4("192.168.49.1"), 24)) else emptyList()
            },
            bindProbe = { address ->
                probed += address.hostAddress
                "bound to ${address.hostAddress}:41234; nothing sent"
            },
        ).run {}

        // The Network answer is still outcome B; the new evidence sits beside it.
        assertEquals(P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK, report.outcome)
        assertEquals(listOf("192.168.49.1/24"), report.interfaceAddresses)
        assertEquals("bound to 192.168.49.1:41234; nothing sent", report.bindProbe)
        assertEquals(listOf("192.168.49.1"), probed)
        assertEquals(null, report.interfaceAddressFailure)
        assertTrue(ops.removed)
    }

    @Test
    fun `an unreadable interface is recorded without sinking the run`() = runTest {
        val ops = FakeP2pOps()

        val report = diagnostic(
            ops, StandardTestDispatcher(testScheduler),
            interfaceAddresses = { throw java.net.SocketException("no such device") },
            bindProbe = { error("must not be probed when no address was read") },
        ).run {}

        assertEquals(P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK, report.outcome)
        assertEquals("no such device", report.interfaceAddressFailure)
        assertTrue(report.interfaceAddresses.isEmpty())
        assertTrue(report.bindProbe!!.startsWith("refused"))
        assertTrue("the primary result and the cleanup both survive it", ops.removed)
    }

    @Test
    fun `a refused bind is recorded as a refusal, not as a success`() = runTest {
        val ops = FakeP2pOps()

        val report = diagnostic(
            ops, StandardTestDispatcher(testScheduler),
            interfaceAddresses = { listOf(InterfaceIpv4(ipv4("192.168.49.1"), 24)) },
            bindProbe = { throw java.net.BindException("Cannot assign requested address") },
        ).run {}

        assertEquals("refused — Cannot assign requested address", report.bindProbe)
        assertTrue(ops.removed)
    }

    private fun ipv4(value: String) = InetAddress.getByName(value) as java.net.Inet4Address

    @Test fun `missing and ambiguous addresses record refusals and skip binding`() = runTest {
        for (addresses in listOf(emptyList(), listOf(
            InterfaceIpv4(ipv4("192.168.49.1"), 24), InterfaceIpv4(ipv4("192.168.50.1"), 24),
        ))) {
            val ops = FakeP2pOps()
            val report = diagnostic(ops, StandardTestDispatcher(testScheduler),
                interfaceAddresses = { addresses }, bindProbe = { error("Must not bind") },
            ).run {}
            assertTrue(report.interfaceAddressFailure!!.contains(if (addresses.isEmpty()) "no IPv4" else "multiple IPv4"))
            assertTrue(report.bindProbe!!.startsWith("refused"))
            assertTrue(report.bindProbe!!.contains("skipped"))
            assertTrue(ops.removed)
        }
    }

    @Test
    fun `releaseDwell before any run is a harmless no-op`() {
        val diagnostic = P2pGroupDiagnostic(
            context = application,
            ops = FakeP2pOps(),
            connectivity = connectivity,
            dispatcher = StandardTestDispatcher(),
        )
        diagnostic.releaseDwell()
    }

    private fun diagnostic(
        ops: FakeP2pOps,
        dispatcher: TestDispatcher,
        timeoutMs: Long = 1_000,
        dwellMs: Long = 0,
        interfaceAddresses: (String) -> List<InterfaceIpv4> = { emptyList() },
        bindProbe: (java.net.Inet4Address) -> String = { "bound to ${it.hostAddress}:1; nothing sent" },
    ) = P2pGroupDiagnostic(
        context = application,
        ops = ops,
        connectivity = connectivity,
        dispatcher = dispatcher,
        timeoutMs = timeoutMs,
        dwellMs = dwellMs,
        interfaceAddresses = interfaceAddresses,
        bindProbe = bindProbe,
    )

    private fun addNetwork(netId: Int, interfaceName: String, wifi: Boolean) {
        val network = ShadowNetwork.newInstance(netId)
        shadowOf(connectivity).addNetwork(network, null)
        shadowOf(connectivity).setLinkProperties(network, properties(interfaceName))
        shadowOf(connectivity).setNetworkCapabilities(network, capabilities(wifi))
    }

    private fun properties(interfaceName: String): LinkProperties =
        LinkProperties().apply {
            ReflectionHelpers.callInstanceMethod<Unit>(this, "setInterfaceName",
                from(String::class.java, interfaceName))
            val local = ReflectionHelpers.callConstructor(LinkAddress::class.java,
                from(InetAddress::class.java, InetAddress.getByName(GROUP_OWNER)),
                from(Int::class.javaPrimitiveType!!, 24))
            ReflectionHelpers.callInstanceMethod<Boolean>(this, "addLinkAddress",
                from(LinkAddress::class.java, local))
            val route = ReflectionHelpers.callConstructor(RouteInfo::class.java,
                from(IpPrefix::class.java, IpPrefix(InetAddress.getByName("192.168.49.0"), 24)),
                from(InetAddress::class.java, null),
                from(String::class.java, interfaceName))
            ReflectionHelpers.callInstanceMethod<Boolean>(this, "addRoute",
                from(RouteInfo::class.java, route))
        }

    private fun capabilities(wifi: Boolean): NetworkCapabilities =
        ReflectionHelpers.callConstructor(NetworkCapabilities::class.java).apply {
            ReflectionHelpers.callInstanceMethod<Any>(this, "addTransportType",
                from(Int::class.javaPrimitiveType,
                    if (wifi) NetworkCapabilities.TRANSPORT_WIFI
                    else NetworkCapabilities.TRANSPORT_CELLULAR))
        }

    /**
     * Scripted platform calls. Pre-create it reports any pre-existing group;
     * after `createGroup` it reports formation after [pollsUntilFormed] polls,
     * which is also the test's handle on a group that never forms.
     */
    private class FakeP2pOps : P2pOps {
        var preexistingGroupFormed = false
        var preexistingGroup: P2pGroupSnapshot? = null
        var pollsUntilFormed = 0
        var createFailure: Exception? = null
        var removeFailure: Exception? = null
        var groupInfoFailure: Exception? = null

        var initializeCalls = 0
        var created = false
        var removed = false
        var closed = false
        private var polls = 0

        override fun initialize(): P2pChannel {
            initializeCalls++
            return P2pChannel(null)
        }

        override suspend fun connectionInfo(channel: P2pChannel): P2pConnectionSnapshot {
            if (!created) {
                return P2pConnectionSnapshot(preexistingGroupFormed, GROUP_OWNER)
            }
            polls++
            val formed = polls > pollsUntilFormed
            return P2pConnectionSnapshot(formed, GROUP_OWNER)
        }

        override suspend fun groupInfo(channel: P2pChannel): P2pGroupSnapshot? {
            if (created) groupInfoFailure?.let { throw it }
            return if (created) P2pGroupSnapshot(P2P, true, "DIRECT-test", 1) else preexistingGroup
        }

        override suspend fun createGroup(channel: P2pChannel) {
            createFailure?.let { throw it }
            created = true
        }

        override suspend fun removeGroup(channel: P2pChannel) {
            removeFailure?.let { throw it }
            removed = true
        }

        override fun closeChannel(channel: P2pChannel) {
            closed = true
        }
    }

    private companion object {
        const val P2P = "p2p-wlan0-0"
        const val GROUP_OWNER = "192.168.49.1"
    }
}
