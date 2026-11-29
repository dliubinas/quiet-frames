package com.cy01.link.fake

import com.cy01.link.TransferSession
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * A lightweight HTTP server simulating the CY01 glasses media server over Wi-Fi Direct / P2P subnet.
 *
 * Serves:
 *   - `GET /files/media.config` -> newline-separated list of media filenames
 *   - `GET /files/<filename>`   -> binary content of the registered media item
 *
 * Implemented using standard `java.net.ServerSocket` to remain 100% pure JVM and Android compatible
 * without depending on `com.sun.net.httpserver` or external HTTP frameworks.
 */
class FakeGlassesMediaServer(
    val host: String = "127.0.0.1",
    port: Int = 0,
) : AutoCloseable {

    private val files = ConcurrentHashMap<String, ByteArray>()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    @Volatile
    private var running = false

    var port: Int = port
        private set

    fun registerFile(filename: String, content: ByteArray) {
        files[filename] = content
    }

    fun registerFiles(vararg pairs: Pair<String, ByteArray>) {
        pairs.forEach { (name, bytes) -> files[name] = bytes }
    }

    @Synchronized
    fun start() {
        if (running) return
        val socket = ServerSocket(port, 50, InetAddress.getByName(host))
        this.port = socket.localPort
        this.serverSocket = socket
        this.running = true

        acceptThread = thread(isDaemon = true, name = "FakeGlassesMediaServer-$port") {
            while (running) {
                try {
                    val client = socket.accept()
                    thread(isDaemon = true, name = "FakeGlassesMediaServer-worker") {
                        handleClient(client)
                    }
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        acceptThread = null
    }

    override fun close() {
        stop()
    }

    fun session(): TransferSession = TransferSession(glassesIpv4 = host, port = port)

    private fun handleClient(client: Socket) {
        client.use { s ->
            s.soTimeout = 5_000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val uriPath = parts[1]

            // Drain headers until blank line
            while (true) {
                val header = reader.readLine() ?: break
                if (header.isEmpty()) break
            }

            if (method != "GET" && method != "HEAD") {
                sendResponse(s, 405, "Method Not Allowed", "text/plain", ByteArray(0), method == "HEAD")
                return
            }

            when {
                uriPath == "/files/media.config" -> {
                    val body = files.keys.joinToString("\n").toByteArray(Charsets.UTF_8)
                    sendResponse(s, 200, "OK", "text/plain", body, method == "HEAD")
                }
                uriPath.startsWith("/files/") -> {
                    val filename = uriPath.removePrefix("/files/")
                    val content = files[filename]
                    if (content != null) {
                        val contentType = when {
                            filename.endsWith(".jpg", true) || filename.endsWith(".jpeg", true) -> "image/jpeg"
                            filename.endsWith(".mp4", true) -> "video/mp4"
                            filename.endsWith(".opus", true) -> "audio/opus"
                            else -> "application/octet-stream"
                        }
                        sendResponse(s, 200, "OK", contentType, content, method == "HEAD")
                    } else {
                        sendResponse(s, 404, "Not Found", "text/plain", "Not Found".toByteArray(Charsets.UTF_8), method == "HEAD")
                    }
                }
                else -> {
                    sendResponse(s, 404, "Not Found", "text/plain", "Not Found".toByteArray(Charsets.UTF_8), method == "HEAD")
                }
            }
        }
    }

    private fun sendResponse(
        socket: Socket,
        statusCode: Int,
        statusText: String,
        contentType: String,
        body: ByteArray,
        headOnly: Boolean,
    ) {
        val out = socket.getOutputStream()
        val header = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!headOnly && body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }
}
