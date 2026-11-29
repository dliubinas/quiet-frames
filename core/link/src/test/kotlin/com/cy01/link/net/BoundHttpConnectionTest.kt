package com.cy01.link.net

import com.cy01.link.fake.FakeGlassesMediaServer
import com.cy01.link.HttpMediaSyncService
import com.cy01.link.RemoteMediaItem
import com.cy01.link.TransferSession
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises the bound client against real sockets on loopback, including the
 * same [FakeGlassesMediaServer] the media-import tests use.
 *
 * The binding these tests prove is a loopback one, which is the part that can
 * be proved without a phone: that the connection uses the socket the caller
 * supplied. A phone-only source-address bind measures whether the address is
 * available. Verification of routing to the glasses requires a live transfer.
 */
class BoundHttpConnectionTest {

    @get:Rule val files = TemporaryFolder()

    @Test fun `fetch refuses encoded and ambiguous responses without publishing files`() = runBlocking {
        val headers = listOf(
            "Content-Encoding: gzip\r\nContent-Length: 3",
            "Content-Encoding: gzip\r\nContent-Encoding: identity\r\nContent-Length: 3",
            "Content-Encoding: identity, gzip\r\nContent-Length: 3",
            "Transfer-Encoding: chunked\r\nTransfer-Encoding: identity\r\nContent-Length: 3",
            "Transfer-Encoding: identity, chunked",
            "Transfer-Encoding: identity",
            "Content-Length: 100\r\nContent-Length: 3",
            "Content-Length: 100, 3",
            "Content-Length: +3",
            "Content-Length: -3",
            "Content-Length: 9999999999999999999999",
            "Content-Length: ",
            // Accepted head, premature EOF: verifies cleanup after a temp file exists.
            "Content-Length: 100",
        )
        for ((index, head) in headers.withIndex()) {
            val destination = files.newFolder("refused-$index")
            RawResponseServer("HTTP/1.1 200 OK\r\n$head\r\n\r\nabc").use { server ->
                val service = HttpMediaSyncService(destination, connectionFactory = { _, url ->
                    BoundHttpConnection(url, ::bound)
                })
                val result = service.fetch(TransferSession("127.0.0.1", server.port), RemoteMediaItem("a.jpg", null))
                assertTrue("Expected refusal for $head", result.isFailure)
                assertTrue("No final or partial file for $head", destination.listFiles()!!.isEmpty())
            }
        }
    }

    @Test fun `fetch publishes identity bytes with consistent duplicate lengths`() = runBlocking {
        val destination = files.newFolder("valid")
        RawResponseServer("HTTP/1.1 200 OK\r\nContent-Length: 3, 3\r\nContent-Length: 3\r\nContent-Encoding: identity\r\n\r\nabc").use { server ->
            val service = HttpMediaSyncService(destination, connectionFactory = { _, url ->
                BoundHttpConnection(url, ::bound)
            })
            val result = service.fetch(TransferSession("127.0.0.1", server.port), RemoteMediaItem("a.jpg", null))
            assertTrue(result.toString(), result.isSuccess)
            assertEquals("abc", java.io.File(result.getOrThrow()).readText())
            assertEquals(listOf("a.jpg"), destination.listFiles()!!.map { it.name })
        }
    }

    private val opened = CopyOnWriteArrayList<Socket>()
    private val boundTo = CopyOnWriteArrayList<InetAddress>()

    private fun bound(endpoint: InetSocketAddress, timeoutMs: Int): Socket {
        val socket = Socket()
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        socket.connect(endpoint, timeoutMs)
        opened += socket
        // Recorded while the socket is still open: a closed socket reports the
        // wildcard address, not the one it was bound to.
        boundTo += socket.localAddress
        return socket
    }

    private fun connectionTo(host: String, port: Int, path: String) =
        BoundHttpConnection(URI.create("http://$host:$port$path").toURL(), ::bound).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            readTimeout = 5_000
        }

    @Test fun `reads a fixed-length body from the fake glasses media server`() {
        val payload = ByteArray(4_096) { (it % 251).toByte() }
        FakeGlassesMediaServer().use { server ->
            server.registerFile("IMG_0001.jpg", payload)
            server.start()
            val connection = connectionTo(server.host, server.port, "/files/IMG_0001.jpg")

            assertEquals(200, connection.responseCode)
            assertEquals("OK", connection.responseMessage)
            assertEquals(payload.size.toLong(), connection.contentLengthLong)
            assertEquals("image/jpeg", connection.getHeaderField("Content-Type"))
            val body = connection.inputStream.use { it.readBytes() }
            connection.disconnect()

            assertArrayEquals(payload, body)
        }
    }

    @Test fun `uses only the socket the caller supplied`() {
        FakeGlassesMediaServer().use { server ->
            server.registerFile("a.jpg", byteArrayOf(1, 2, 3))
            server.start()
            val connection = connectionTo(server.host, server.port, "/files/media.config")

            assertEquals(200, connection.responseCode)
            connection.inputStream.use { it.readBytes() }

            // One request, one caller-opened socket: nothing reached the
            // network except through the factory that owns the binding.
            assertEquals(1, opened.size)
            assertEquals(InetAddress.getByName("127.0.0.1"), boundTo.single())
            connection.disconnect()
            assertTrue(opened.single().isClosed)
        }
    }

    @Test fun `refuses a method other than GET before opening a socket`() {
        val connection = connectionTo("127.0.0.1", 9, "/files/media.config")
        connection.requestMethod = "POST"

        val failure = runCatching { connection.responseCode }.exceptionOrNull()

        assertTrue("expected a ProtocolException, got $failure", failure is ProtocolException)
        assertEquals(0, opened.size)
    }

    @Test fun `refuses a hostname rather than resolving it`() {
        val connection = BoundHttpConnection(
            URI.create("http://glasses.example.com/files/media.config").toURL(), ::bound,
        )

        val failure = runCatching { connection.responseCode }.exceptionOrNull()

        assertTrue("expected an IOException, got $failure", failure is IOException)
        assertTrue(failure!!.message!!.contains("IPv4 literal"))
        assertEquals(0, opened.size)
    }

    @Test fun `refuses a transfer coding instead of mis-parsing the body`() {
        RawResponseServer(
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n",
        ).use { server ->
            val connection = connectionTo("127.0.0.1", server.port, "/files/a.jpg")

            val failure = runCatching { connection.responseCode }.exceptionOrNull()

            assertTrue("expected an IOException, got $failure", failure is IOException)
            assertTrue(failure!!.message!!.contains("identity bodies only"))
        }
    }

    @Test fun `stops at the declared content length`() {
        RawResponseServer(
            "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nabcdEXTRA-BYTES-THE-SERVER-KEPT-SENDING",
        ).use { server ->
            val connection = connectionTo("127.0.0.1", server.port, "/files/a.jpg")

            assertEquals(200, connection.responseCode)
            assertEquals("abcd", connection.inputStream.use { it.readBytes() }.decodeToString())
        }
    }

    @Test fun `reads to close when the server declares no length`() {
        RawResponseServer("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\na.jpg\nb.jpg\n")
            .use { server ->
                val connection = connectionTo("127.0.0.1", server.port, "/files/media.config")

                assertEquals(200, connection.responseCode)
                assertEquals(-1L, connection.contentLengthLong)
                assertEquals(
                    "a.jpg\nb.jpg\n",
                    connection.inputStream.use { it.readBytes() }.decodeToString(),
                )
            }
    }

    @Test fun `reports a redirect as a status code and never follows it`() {
        RawResponseServer(
            "HTTP/1.1 302 Found\r\nLocation: http://10.0.0.5/files/a.jpg\r\nContent-Length: 0\r\n\r\n",
        ).use { server ->
            val connection = connectionTo("127.0.0.1", server.port, "/files/a.jpg")
            // Even asked to follow, it does not: this client has no redirect code.
            connection.instanceFollowRedirects = true

            assertEquals(302, connection.responseCode)
            assertEquals(1, opened.size)
            assertEquals(1, server.requests.size)
            assertNull(connection.errorStream)
        }
    }

    @Test fun `refuses a response head that never ends`() {
        val flood = buildString {
            append("HTTP/1.1 200 OK\r\n")
            repeat(200) { append("X-Pad-$it: ").append("p".repeat(200)).append("\r\n") }
            append("\r\n")
        }
        RawResponseServer(flood).use { server ->
            val connection = connectionTo("127.0.0.1", server.port, "/files/a.jpg")

            val failure = runCatching { connection.responseCode }.exceptionOrNull()

            assertTrue("expected an IOException, got $failure", failure is IOException)
            assertTrue(
                failure!!.message!!.contains("more than 64 headers") ||
                    failure.message!!.contains("exceeds"),
            )
        }
    }

    @Test fun `refuses a response that is not HTTP 1 x`() {
        RawResponseServer("ICY 200 OK\r\n\r\nnot-http").use { server ->
            val connection = connectionTo("127.0.0.1", server.port, "/files/a.jpg")

            val failure = runCatching { connection.responseCode }.exceptionOrNull()

            assertTrue("expected an IOException, got $failure", failure is IOException)
            assertTrue(failure!!.message!!.contains("not HTTP/1.x"))
        }
    }

    @Test fun `a failed request keeps failing rather than reporting minus one`() {
        RawResponseServer("ICY 200 OK\r\n\r\n").use { server ->
            val connection = connectionTo("127.0.0.1", server.port, "/files/a.jpg")

            val first = runCatching { connection.responseCode }.exceptionOrNull()
            val second = runCatching { connection.responseCode }.exceptionOrNull()

            assertTrue("expected an IOException, got $first", first is IOException)
            assertEquals(first, second)
            // One failed request, one socket: asking again does not retry.
            assertEquals(1, opened.size)
        }
    }

    @Test fun `sends one well-formed request line and host header`() {
        RawResponseServer("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n").use { server ->
            val connection = connectionTo("127.0.0.1", server.port, "/files/IMG_0002.jpg")

            assertEquals(200, connection.responseCode)

            val request = server.requests.single().lines()
            assertEquals("GET /files/IMG_0002.jpg HTTP/1.1", request.first())
            assertTrue(request.contains("Host: 127.0.0.1:${server.port}"))
            assertTrue(request.contains("Connection: close"))
            assertTrue(request.contains("Accept-Encoding: identity"))
        }
    }

    /** Replies with one scripted byte sequence, and keeps what was asked for. */
    private class RawResponseServer(private val response: String) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()
        val port: Int get() = server.localPort

        init {
            thread(isDaemon = true, name = "RawResponseServer") {
                while (!server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    client.use { socket ->
                        socket.soTimeout = 5_000
                        val head = StringBuilder()
                        val input = socket.getInputStream()
                        while (!head.endsWith("\r\n\r\n")) {
                            val read = input.read()
                            if (read == -1) break
                            head.append(read.toChar())
                        }
                        requests += head.toString().trimEnd()
                        socket.getOutputStream().apply {
                            write(response.toByteArray(Charsets.US_ASCII))
                            flush()
                        }
                    }
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
        }
    }
}
