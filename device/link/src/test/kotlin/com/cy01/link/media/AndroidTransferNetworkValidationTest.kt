package com.cy01.link.media

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The first gate on a peer address: it must be a canonical private IPv4
 * literal. The peer must also be inside the Wi-Fi Direct interface's own
 * prefix, and kernel interface-index binding constrains where packets go.
 * Live checks on one phone found no Android `Network` or corresponding
 * `LinkProperties` for the Wi-Fi Direct group.
 */
class AndroidTransferNetworkValidationTest {
    @Test fun `accepts canonical RFC1918 peer addresses`() {
        listOf("192.168.49.222", "10.0.0.2", "172.16.0.2").forEach { value ->
            assertEquals(value, AndroidTransferNetwork.parsePeerIpv4(value).hostAddress)
        }
    }

    @Test fun `rejects public domain loopback and malformed addresses`() {
        listOf(
            "8.8.8.8", "example.com", "127.0.0.1", "192.168.1", "192.168.01.2",
            "0.0.0.0", "169.254.1.1", "224.0.0.1", "192.168.49.256", "",
        ).forEach { value ->
            runCatching { AndroidTransferNetwork.parsePeerIpv4(value) }
                .onSuccess { error("Expected rejection for '$value'") }
        }
    }
}
