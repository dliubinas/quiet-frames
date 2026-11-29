package com.cy01.link.media

import java.io.IOException
import java.net.InetAddress
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import org.junit.Assert.*
import org.junit.Test

class InterfaceBoundConnectorTest {
    private val local = InterfaceIpv4(InetAddress.getByName("192.168.49.2") as Inet4Address, 24)
    private val peer = InetSocketAddress("192.168.49.1", 80)
    private val events = mutableListOf<String>()

    private inner class RecordingSocket : Socket() {
        var ended = false
        var failConnect = false
        override fun bind(address: SocketAddress) { events += "source" }
        override fun connect(address: SocketAddress, timeout: Int) {
            events += "connect"
            assertEquals(peer, address)
            assertEquals(123, timeout)
            if (failConnect) throw IOException("No route on constrained interface")
        }
        override fun getLocalAddress(): InetAddress = local.address
        override fun getInetAddress(): InetAddress = peer.address
        override fun close() { ended = true; events += "close" }
    }

    @Test fun `kernel constraint is mandatory before any connect`() {
        val socket = RecordingSocket()
        val connector = InterfaceBoundConnector({ 7 }, { listOf(local) }, { actual, index ->
            assertSame(socket, actual)
            assertEquals(7, index)
            events += "interface"
        }, { socket })
        connector.connect("p2p0", 7, local, peer, 123).close()
        assertEquals(listOf("source", "interface", "connect", "close"), events)
    }

    @Test fun `denied or unsupported binding closes without connecting or fallback`() {
        for (reason in listOf("Permission denied", "Protocol not available")) {
            events.clear()
            val socket = RecordingSocket()
            val connector = InterfaceBoundConnector({ 7 }, { listOf(local) }, { _, _ -> throw IOException(reason) }, { socket })
            val failure = runCatching { connector.connect("p2p0", 7, local, peer, 123) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(failure!!.message!!.contains(reason))
            assertEquals(listOf("source", "close"), events)
        }
    }

    @Test fun `changed address or interface index refuses before socket creation`() {
        for (addresses in listOf(emptyList(), listOf(local.copy(prefixLength = 16)), listOf(local))) {
            val index = if (addresses == listOf(local)) 8 else 7
            val connector = InterfaceBoundConnector({ index }, { addresses }, { _, _ -> fail() }, { error("No socket expected") })
            assertTrue(runCatching { connector.connect("p2p0", 7, local, peer, 123) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun `loss during binding closes without connecting`() {
        var index = 7
        val socket = RecordingSocket()
        val connector = InterfaceBoundConnector({ index }, { listOf(local) }, { _, _ -> index = 8 }, { socket })
        assertTrue(runCatching { connector.connect("p2p0", 7, local, peer, 123) }.isFailure)
        assertEquals(listOf("source", "close"), events)
    }

    @Test fun `routing refusal never retries on another socket`() {
        val socket = RecordingSocket().apply { failConnect = true }
        var creations = 0
        val connector = InterfaceBoundConnector({ 7 }, { listOf(local) }, { _, _ -> }, { creations++; socket })
        assertTrue(runCatching { connector.connect("p2p0", 7, local, peer, 123) }.isFailure)
        assertEquals(1, creations)
        assertTrue(socket.ended)
    }
}
