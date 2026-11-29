package com.cy01.link.media

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

internal fun interfaceIndex(name: String): Int =
    NetworkInterface.getByName(name)?.index?.takeIf { it > 0 }
        ?: throw IOException("Wi-Fi Direct interface $name is unavailable")

/** Linux UAPI option 62 for binding a socket by interface index. Android's OsConstants omits it. */
private const val SO_BINDTOIFINDEX = 62

/** Called after source bind materializes the socket, but strictly before connect. */
internal fun bindSocketToInterface(socket: Socket, index: Int) {
    require(index > 0) { "An explicit interface index is required" }
    // fromSocket duplicates the fd; closing this wrapper leaves the socket open.
    ParcelFileDescriptor.fromSocket(socket).use { descriptor ->
        Os.setsockoptInt(descriptor.fileDescriptor, OsConstants.SOL_SOCKET, SO_BINDTOIFINDEX, index)
    }
}

/** Owns pre-connect enforcement and cleanup; injected OS operations are tested offline. */
internal class InterfaceBoundConnector(
    private val indexOf: (String) -> Int = ::interfaceIndex,
    private val addressesOf: (String) -> List<InterfaceIpv4> = ::readInterfaceIpv4,
    private val bindInterface: (Socket, Int) -> Unit = ::bindSocketToInterface,
    private val newSocket: () -> Socket = ::Socket,
) {
    fun connect(
        name: String,
        index: Int,
        local: InterfaceIpv4,
        endpoint: InetSocketAddress,
        timeoutMs: Int,
    ): Socket {
        fun checkInterface() {
            if (index <= 0 || indexOf(name) != index || addressesOf(name) != listOf(local)) {
                throw IOException("Acquired Wi-Fi Direct interface changed or disappeared")
            }
        }
        checkInterface()
        val socket = newSocket()
        try {
            socket.bind(InetSocketAddress(local.address, 0))
            bindInterface(socket, index)
            checkInterface()
            socket.connect(endpoint, timeoutMs)
            checkInterface()
            if (socket.localAddress != local.address || socket.inetAddress != endpoint.address) {
                throw IOException("Transfer socket endpoints differ from the acquired binding")
            }
            return socket
        } catch (failure: Throwable) {
            runCatching { socket.close() }
            throw IOException("Cannot enforce Wi-Fi Direct interface binding: ${failure.message}", failure)
        }
    }
}
