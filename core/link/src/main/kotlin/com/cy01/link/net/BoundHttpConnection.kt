package com.cy01.link.net

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Socket
import java.net.URL

/**
 * One HTTP/1.1 GET spoken over a socket the caller opens.
 *
 * In live checks on one phone, Android exposed no `Network` for the Wi-Fi
 * Direct group. To constrain requests to its interface, the caller opens a
 * bound socket. The platform implementation of `HttpURLConnection` picks its
 * own socket, so this class speaks HTTP over the caller's bound connection.
 *
 * The [java.net.HttpURLConnection] interface lets `HttpMediaSyncService`
 * reuse its existing download handling.
 *
 * It is a deliberately small client, and the smallness is a safety property
 * rather than an omission. Every limit below is something the glasses' embedded
 * server cannot talk us out of:
 *
 * - **GET only.** Any other method is refused before a socket is opened.
 * - **No name resolution.** The host must be an IPv4 literal, so no DNS query
 *   escapes over the default network while a transfer is bound to P2P.
 * - **No redirects, ever.** A 3xx is reported to the caller as a status code;
 *   this class will not follow one, whatever `instanceFollowRedirects` says.
 * - **Bounded response head:** [MAX_HEADER_BYTES] across at most [MAX_HEADERS]
 *   header lines, so a hostile server cannot stream headers indefinitely.
 * - **Identity bodies only.** Refuse transfer codings before reading the body.
 *   Supporting chunked responses would require evidence from the glasses'
 *   HTTP server and separate tests for the decoder.
 */
class BoundHttpConnection(
    url: URL,
    /**
     * Opens a socket already connected to the given endpoint within the given
     * connect timeout in milliseconds. Whatever binding and verification the
     * request needs happens here, and refusing is this function's job: throwing
     * [IOException] from it fails the request visibly.
     */
    private val connectSocket: (InetSocketAddress, Int) -> Socket,
) : HttpURLConnection(url) {

    private var socket: Socket? = null
    private var bodyStream: InputStream? = null
    private var statusCode = -1
    private var statusMessage: String? = null
    private var headerMap: Map<String, List<String>> = emptyMap()

    /**
     * A request fails once. Without this, a second [getResponseCode] would see
     * `connected` already true, skip the work, and quietly report -1 as though
     * no failure had happened.
     */
    private var failure: IOException? = null

    @Throws(IOException::class)
    override fun connect() {
        failure?.let { throw it }
        if (connected) return
        try {
            open()
        } catch (refused: Throwable) {
            val reported = refused as? IOException ?: IOException(refused.message, refused)
            failure = reported
            throw reported
        }
    }

    private fun open() {
        val method = requestMethod ?: "GET"
        if (!method.equals("GET", ignoreCase = true)) {
            throw ProtocolException("Bound media transfers are GET-only; refused $method")
        }
        // An IOException rather than the parser's IllegalArgumentException: a
        // refused host is a failed request, and every caller of this class
        // handles a failed request already.
        val host = try {
            requireIpv4Literal(url.host)
        } catch (refused: IllegalArgumentException) {
            throw IOException(refused.message, refused)
        }
        val port = if (url.port == -1) url.defaultPort else url.port
        if (port !in 1..65535) throw IOException("Media transfer port $port is out of range")
        val target = requestTarget()

        val opened = connectSocket(InetSocketAddress(host, port), connectTimeout)
        socket = opened
        connected = true
        try {
            opened.soTimeout = readTimeout
            writeRequest(opened, target, host, port)
            val input = BufferedInputStream(opened.getInputStream())
            readHead(input)
            bodyStream = openBody(input)
        } catch (refused: Throwable) {
            disconnect()
            throw refused
        }
    }

    @Throws(IOException::class)
    override fun getInputStream(): InputStream {
        connect()
        return bodyStream ?: throw IOException("Response has no readable body")
    }

    /**
     * Null rather than a stream for an error status. The caller checks
     * [getResponseCode] before reading, so offering an error body would only
     * give a hostile server one more thing that gets read.
     */
    override fun getErrorStream(): InputStream? = null

    @Throws(IOException::class)
    override fun getResponseCode(): Int {
        connect()
        return statusCode
    }

    @Throws(IOException::class)
    override fun getResponseMessage(): String? {
        connect()
        return statusMessage
    }

    override fun getHeaderField(name: String?): String? {
        if (name == null) return null
        return headerMap[name.lowercase()]?.lastOrNull()
    }

    override fun getHeaderFields(): Map<String, List<String>> = headerMap

    override fun disconnect() {
        runCatching { bodyStream?.close() }
        runCatching { socket?.close() }
        bodyStream = null
        socket = null
    }

    override fun usingProxy(): Boolean = false

    /**
     * The request line's target, refused outright if it carries anything that
     * could split the request. `HttpMediaSyncService` validates filenames long
     * before this, so a failure here means something upstream is wrong.
     */
    private fun requestTarget(): String {
        val file = url.file.ifEmpty { "/" }
        if (file.any { it.code !in 0x21..0x7e }) {
            throw IOException("Media request path contains characters that cannot be sent")
        }
        return file
    }

    private fun writeRequest(socket: Socket, target: String, host: Inet4Address, port: Int) {
        val authority = if (port == 80) host.hostAddress else host.hostAddress + ":" + port
        val request = buildString {
            append("GET ").append(target).append(" HTTP/1.1").append(CRLF)
            append("Host: ").append(authority).append(CRLF)
            append("Accept: */*").append(CRLF)
            // Identity only: this client decodes no content or transfer coding.
            append("Accept-Encoding: identity").append(CRLF)
            // One request per socket. It removes connection reuse as a source of
            // response confusion, and the caller opens a freshly bound socket
            // for every request anyway.
            append("Connection: close").append(CRLF)
            append(CRLF)
        }
        socket.getOutputStream().apply {
            write(request.toByteArray(Charsets.US_ASCII))
            flush()
        }
    }

    private fun readHead(input: InputStream) {
        val budget = HeadBudget()
        val status = readLine(input, budget)
            ?: throw IOException("Server closed the connection before sending a status line")
        parseStatus(status)

        val collected = LinkedHashMap<String, MutableList<String>>()
        var count = 0
        while (true) {
            val line = readLine(input, budget)
                ?: throw IOException("Server closed the connection inside the response headers")
            if (line.isEmpty()) break
            if (++count > MAX_HEADERS) {
                throw IOException("Response carries more than $MAX_HEADERS headers")
            }
            val separator = line.indexOf(':')
            if (separator <= 0) throw IOException("Malformed response header line")
            val name = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            if (name.isEmpty()) throw IOException("Malformed response header name")
            collected.getOrPut(name) { mutableListOf() }.add(value)
        }
        headerMap = collected.mapValues { (_, values) -> values.toList() }
    }

    private fun parseStatus(line: String) {
        // "HTTP/1.1 200 OK". Only 1.x is accepted: an HTTP/0.9 response has no
        // head to parse, and an HTTP/2 preface is not this protocol.
        if (!line.startsWith("HTTP/1.")) throw IOException("Response is not HTTP/1.x")
        val afterVersion = line.indexOf(' ')
        if (afterVersion < 0) throw IOException("Response status line has no status code")
        val rest = line.substring(afterVersion + 1)
        val code = rest.takeWhile { it != ' ' }
        if (code.length != 3 || !code.all(Char::isDigit)) {
            throw IOException("Response status code is not three digits")
        }
        statusCode = code.toInt()
        statusMessage = rest.drop(code.length).trim().ifEmpty { null }
    }

    private fun openBody(input: InputStream): InputStream {
        // No transfer coding is supported, including obsolete 'identity'. Never
        // choose one field out of duplicate/comma-separated framing declarations.
        if (headerMap.containsKey("transfer-encoding")) {
            throw IOException("Server used Transfer-Encoding; this client reads identity bodies only")
        }
        headerMap["content-encoding"]?.flatMap { it.split(',') }?.forEach { coding ->
            if (!coding.trim().equals("identity", ignoreCase = true)) {
                throw IOException("Unsupported Content-Encoding: $coding")
            }
        }
        val declarations = headerMap["content-length"]
            ?: return input
        val lengths = declarations.flatMap { it.split(',') }.map { field ->
            val value = field.trim()
            if (value.isEmpty() || value.any { it !in '0'..'9' }) {
                throw IOException("Malformed Content-Length '$field'")
            }
            value.toLongOrNull() ?: throw IOException("Content-Length is too large")
        }
        val length = lengths.distinct().singleOrNull()
            ?: throw IOException("Conflicting Content-Length values")
        // Keep HttpURLConnection.contentLengthLong consistent with the framing
        // decision even for identical comma-separated declarations.
        headerMap = headerMap + ("content-length" to listOf(length.toString()))
        return FixedLengthStream(input, length)
    }

    /** Charges every byte of the response head against one shared budget. */
    private class HeadBudget {
        var remaining = MAX_HEADER_BYTES

        fun spend() {
            if (--remaining < 0) {
                throw IOException("Response head exceeds $MAX_HEADER_BYTES bytes")
            }
        }
    }

    /** Reads one CRLF- or LF-terminated line from the response head. */
    private fun readLine(input: InputStream, budget: HeadBudget): String? {
        val builder = StringBuilder()
        while (true) {
            val read = input.read()
            if (read == -1) return if (builder.isEmpty()) null else builder.toString()
            budget.spend()
            if (read == NEWLINE) {
                if (builder.isNotEmpty() && builder.last() == CARRIAGE_RETURN_CHAR) {
                    builder.deleteCharAt(builder.length - 1)
                }
                return builder.toString()
            }
            if (builder.length >= MAX_LINE_LENGTH) {
                throw IOException("Response head line exceeds $MAX_LINE_LENGTH characters")
            }
            builder.append(read.toChar())
        }
    }

    /** Stops at the declared length, so a longer body cannot run past it. */
    private class FixedLengthStream(
        private val source: InputStream,
        private val length: Long,
    ) : InputStream() {
        private var read = 0L

        override fun read(): Int {
            if (read >= length) return -1
            val value = source.read()
            if (value == -1) throw IOException("Incomplete media response")
            read++
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            java.util.Objects.checkFromIndexSize(offset, count, buffer.size)
            if (count == 0) return 0
            if (read >= length) return -1
            val allowed = minOf(count.toLong(), length - read).toInt()
            if (allowed <= 0) return -1
            val value = source.read(buffer, offset, allowed)
            if (value == -1) throw IOException("Incomplete media response")
            if (value > 0) read += value
            return value
        }

        override fun available(): Int =
            minOf(source.available().toLong(), length - read).toInt()

        override fun close() = source.close()
    }

    companion object {
        const val MAX_HEADER_BYTES = 16 * 1024
        const val MAX_HEADERS = 64
        const val MAX_LINE_LENGTH = 4 * 1024

        private const val CRLF = "\r\n"
        private const val NEWLINE = 10
        private const val CARRIAGE_RETURN_CHAR = '\r'

        /**
         * Parses an IPv4 literal without ever consulting a resolver.
         * [InetAddress.getByName] would resolve a hostname, and a DNS query is
         * exactly the traffic that must not escape over the default network
         * while a transfer is bound to the P2P interface.
         */
        fun requireIpv4Literal(value: String?): Inet4Address {
            val octets = value?.split('.') ?: emptyList()
            require(
                octets.size == 4 && octets.all {
                    it.isNotEmpty() && it.length <= 3 && it.all { digit -> digit in '0'..'9' } &&
                        (it == "0" || !it.startsWith('0')) && it.toInt() in 0..255
                },
            ) { "Media transfer host must be an IPv4 literal, was '" + value + "'" }
            return InetAddress.getByAddress(
                octets.map { it.toInt().toByte() }.toByteArray(),
            ) as Inet4Address
        }
    }
}
