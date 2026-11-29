package com.cy01.link.media

import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import java.net.InetAddress
import org.junit.Assert.assertEquals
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
 * Covers `findGroupNetwork` for the Wi-Fi Direct diagnostic. In live checks on
 * one phone, Android exposed no matching `Network` with or without a joined
 * client. The import path uses interface binding instead.
 *
 * Offline tests feed a shadow ConnectivityManager to check how the diagnostic
 * reports each case. Run the diagnostic on a phone to observe its real result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GroupNetworkResolutionTest {
    private lateinit var connectivity: ConnectivityManager

    @Before fun setUp() {
        connectivity = RuntimeEnvironment.getApplication()
            .getSystemService(ConnectivityManager::class.java)
    }

    @Test fun `resolves the single wifi network carrying the group interface`() {
        val network = addNetwork(netId = 10, interfaceName = P2P, wifi = true)

        val resolution = AndroidTransferNetwork.findGroupNetwork(connectivity, P2P)

        assertTrue(resolution is AndroidTransferNetwork.Resolution.Usable)
        assertEquals(network, (resolution as AndroidTransferNetwork.Resolution.Usable).network)
        assertEquals(P2P, resolution.properties.interfaceName)
    }

    @Test fun `refuses when Android exposes no network for the group interface`() {
        // Outcome B matches the live observation on one phone.
        addNetwork(netId = 10, interfaceName = "wlan0", wifi = true)

        assertUnusable("No Android Network matches Wi-Fi Direct interface $P2P")
    }

    @Test fun `refuses a network on the group interface that is not a wifi transport`() {
        addNetwork(netId = 10, interfaceName = P2P, wifi = false)

        assertUnusable("Network on Wi-Fi Direct interface $P2P is not a Wi-Fi transport")
    }

    @Test fun `refuses rather than choosing when two networks share the interface`() {
        addNetwork(netId = 10, interfaceName = P2P, wifi = true)
        addNetwork(netId = 11, interfaceName = P2P, wifi = true)

        assertUnusable("2 Networks share Wi-Fi Direct interface $P2P")
    }

    @Test fun `refuses when the matched network has no link properties`() {
        val network = ShadowNetwork.newInstance(10)
        shadowOf(connectivity).addNetwork(network, null)
        shadowOf(connectivity).setNetworkCapabilities(network, capabilities(wifi = true))
        shadowOf(connectivity).setLinkProperties(network, properties(P2P))
        assertTrue(AndroidTransferNetwork.findGroupNetwork(connectivity, P2P)
            is AndroidTransferNetwork.Resolution.Usable)
        // LinkProperties disappears underneath us.
        shadowOf(connectivity).setLinkProperties(network, null)

        assertUnusable("No Android Network matches Wi-Fi Direct interface $P2P")
    }

    private fun assertUnusable(reason: String) {
        val resolution = AndroidTransferNetwork.findGroupNetwork(connectivity, P2P)
        assertTrue("expected Unusable, got $resolution",
            resolution is AndroidTransferNetwork.Resolution.Unusable)
        assertEquals(reason,
            (resolution as AndroidTransferNetwork.Resolution.Unusable).reason)
    }

    private fun addNetwork(netId: Int, interfaceName: String, wifi: Boolean): Network {
        val network = ShadowNetwork.newInstance(netId)
        shadowOf(connectivity).addNetwork(network, null)
        shadowOf(connectivity).setLinkProperties(network, properties(interfaceName))
        shadowOf(connectivity).setNetworkCapabilities(network, capabilities(wifi))
        return network
    }

    private fun properties(interfaceName: String) =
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
                from(Int::class.javaPrimitiveType!!,
                    if (wifi) NetworkCapabilities.TRANSPORT_WIFI
                    else NetworkCapabilities.TRANSPORT_CELLULAR))
        }

    private companion object {
        const val P2P = "p2p-wlan0-0"
        const val GROUP_OWNER = "192.168.49.1"
    }
}
