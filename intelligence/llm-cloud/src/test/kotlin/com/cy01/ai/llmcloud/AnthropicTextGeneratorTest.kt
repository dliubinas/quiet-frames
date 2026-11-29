package com.cy01.ai.llmcloud

import com.cy01.ai.LlmRequest
import com.cy01.ai.Message
import com.cy01.ai.Role
import com.cy01.model.Residency
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AnthropicTextGeneratorTest {

    private fun closeFailingResponse(request: Request, body: String, key: String, throwOnClose: Int = 1, unchecked: Boolean = false): Response {
        var closes = 0
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(object : ResponseBody() {
                override fun contentType() = null
                override fun contentLength() = -1L
                override fun close() = source().close()
                override fun source() = object : Source {
                    private val data = Buffer().writeUtf8(body)
                    override fun read(sink: Buffer, byteCount: Long): Long = data.read(sink, byteCount)
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() {
                        if (++closes >= throwOnClose) {
                            if (unchecked) throw IllegalStateException("close $key", IllegalArgumentException("nested $key")).apply {
                                addSuppressed(IllegalStateException("suppressed $key"))
                            }
                            throw IOException("close $key", IOException("nested $key")).apply {
                                addSuppressed(IOException("suppressed $key"))
                            }
                        }
                    }
                }.buffer()
            }).build()
    }

    @Test
    fun `unchecked complete close failure is a scrubbed network failure`() = runTest {
        val key = "test-anthropic-unchecked-close-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), """{"content":[{"type":"text","text":"ok"}]}""", key, throwOnClose = 2, unchecked = true)
        }.build()
        val generator = AnthropicTextGenerator(key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is LlmCloudException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
        assertTrue(failure.cause?.cause is IllegalStateException)
        assertTrue(failure.cause?.cause?.cause is IllegalArgumentException)
        assertEquals(1, failure.cause?.cause?.suppressed?.size)
    }

    @Test
    fun `unchecked stream close failure keeps parse error primary`() = runTest {
        val key = "test-anthropic-unchecked-close-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "data: not-json\n\n", key, unchecked = true)
        }.build()
        val generator = AnthropicTextGenerator(key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.stream(request).toList() }.exceptionOrNull()

        assertTrue(failure.toString(), failure is LlmCloudException.MalformedResponse)
        assertEquals(1, failure!!.suppressed.size)
        assertTrue(failure.suppressed.single() is IllegalStateException)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(key))
    }

    @Test
    fun `stream close failure is a scrubbed network failure`() = runTest {
        val key = "test-anthropic-close-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "data: {\"type\":\"message_stop\"}\n\n", key)
        }.build()
        val generator = AnthropicTextGenerator(key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.stream(request).toList() }.exceptionOrNull()

        assertTrue(failure.toString(), failure is LlmCloudException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
        assertTrue(failure.cause?.cause is IOException)
        assertEquals(1, failure.cause?.suppressed?.size)
    }

    @Test
    fun `stream close failure suppressed on parse error is scrubbed`() = runTest {
        val key = "test-anthropic-close-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "data: not-json\n\n", key)
        }.build()
        val generator = AnthropicTextGenerator(key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.stream(request).toList() }.exceptionOrNull()

        assertTrue(failure.toString(), failure is LlmCloudException.MalformedResponse)
        assertEquals(1, failure!!.suppressed.size)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(key))
    }

    @Test
    fun `complete close failure after parsed body is a scrubbed network failure`() = runTest {
        val key = "test-anthropic-close-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), """{"content":[{"type":"text","text":"ok"}]}""", key, throwOnClose = 2)
        }.build()
        val generator = AnthropicTextGenerator(key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is LlmCloudException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
    }

    @Test
    fun `complete close failure suppressed on parse error is scrubbed`() = runTest {
        val key = "test-anthropic-close-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "not-json", key, throwOnClose = 2)
        }.build()
        val generator = AnthropicTextGenerator(key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is LlmCloudException.MalformedResponse)
        assertEquals(1, failure!!.suppressed.size)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(key))
    }

    @Test
    fun `network failure does not print the key from nested transport causes`() = runTest {
        val key = "test-anthropic-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor {
            throw IOException("outer $key", IOException("inner $key"))
        }.build()
        val generator = AnthropicTextGenerator(apiKey = key, httpClient = client, baseUrl = server.url("/").toString())
        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure is LlmCloudException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString().contains(key))
        assertTrue(failure.cause is IOException)
        assertTrue(failure.cause?.cause is IOException)
    }

    @Test
    fun `canceled async request does not print the key from nested transport causes`() = runTest {
        val key = "test-anthropic-async-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.call().cancel()
            throw IOException("outer $key", IOException("inner $key")).apply {
                addSuppressed(IOException("suppressed $key"))
            }
        }.build()
        val generator = AnthropicTextGenerator(apiKey = key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is CancellationException)
        val canceled = failure as CancellationException
        assertEquals("Request canceled", canceled.message)
        assertFalse(canceled.stackTraceToString(), canceled.stackTraceToString().contains(key))
        val safeCause = generateSequence(canceled as Throwable?) { it.cause }.filterIsInstance<IOException>().firstOrNull()
        assertTrue(canceled.stackTraceToString(), safeCause is IOException)
        assertTrue(safeCause?.cause is IOException)
        assertEquals(1, safeCause?.suppressed?.size)
    }

    @Test
    fun `successful response body read sanitizes transport failure`() = runTest {
        val key = "test-anthropic-body-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(object : ResponseBody() {
                    override fun contentType() = null
                    override fun contentLength() = -1L
                    override fun source() = object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long =
                            throw IOException("outer $key", IOException("inner $key")).apply {
                                addSuppressed(IOException("suppressed $key"))
                            }
                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() = Unit
                    }.buffer()
                })
                .build()
        }.build()
        val generator = AnthropicTextGenerator(apiKey = key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is LlmCloudException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
        assertTrue(failure.cause is IOException)
        assertTrue(failure.cause?.cause is IOException)
        assertEquals(1, failure.cause?.suppressed?.size)
    }

    @Test
    fun `canceled stream execution does not print the key from nested transport causes`() {
        assertCanceledStreamTransportIsScrubbed(failDuringRead = false)
    }

    @Test
    fun `canceled stream line read does not print the key from nested transport causes`() {
        assertCanceledStreamTransportIsScrubbed(failDuringRead = true)
    }

    private fun assertCanceledStreamTransportIsScrubbed(failDuringRead: Boolean) = runTest {
        val key = "test-anthropic-stream-secret-not-real"
        fun transportFailure() = IOException("outer $key", IOException("inner $key")).apply {
            addSuppressed(IOException("suppressed $key"))
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.call().cancel()
            throw transportFailure()
        }.build()
        val call = client.newCall(Request.Builder().url(server.url("/")).header("x-api-key", key).build())
        val failure = if (failDuringRead) {
            call.cancel()
            val source = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long = throw transportFailure()
                override fun timeout(): Timeout = Timeout.NONE
                override fun close() = Unit
            }.buffer()
            runCatching { readLineOrTranslateCancellation(source, call) }.exceptionOrNull()
        } else {
            runCatching { call.awaitResponse("Stream canceled") }.exceptionOrNull()
        }

        assertTrue(failure.toString(), failure is CancellationException)
        val canceled = failure as CancellationException
        assertEquals("Stream canceled", canceled.message)
        assertFalse(canceled.stackTraceToString(), canceled.stackTraceToString().contains(key))
        val transportCause = generateSequence(canceled.cause) { it.cause }.first { it is IOException }
        assertTrue(transportCause.cause is IOException)
        assertEquals(1, transportCause.suppressed.size)
    }

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun generator(baseUrl: String = server.url("/").toString()) = AnthropicTextGenerator(
        apiKey = "test-key-not-real",
        baseUrl = baseUrl,
    )

    private val request = LlmRequest(messages = listOf(Message(Role.USER, "Hello there")))

    // -- successful completion --------------------------------------------------

    @Test
    fun `complete returns text and provenance from a successful response`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"model":"claude-sonnet-5","content":[{"type":"text","text":"Hi!"}],""" +
                        """"usage":{"input_tokens":5,"output_tokens":3}}""",
                ),
        )

        val response = generator().complete(request)

        assertEquals("Hi!", response.text)
        assertEquals("anthropic", response.provenance.providerId)
        assertEquals("claude-sonnet-5", response.provenance.modelId)
        assertEquals(Residency.CLOUD_ALLOWED, response.provenance.residency)
        assertEquals(8, response.provenance.tokenCount)
        assertTrue(response.provenance.latencyMs >= 0)
    }

    @Test
    fun `complete never forwards temperature to a Claude 5th-generation model`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":[{"type":"text","text":"ok"}]}"""))

        generator().complete(request.copy(temperature = 0.7))

        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertNull(body["temperature"])
    }

    @Test
    fun `complete extracts system messages to the top-level system field`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":[{"type":"text","text":"ok"}]}"""))
        val withSystem = LlmRequest(
            messages = listOf(
                Message(Role.SYSTEM, "Be terse."),
                Message(Role.USER, "Hello"),
            ),
        )

        generator().complete(withSystem)

        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("Be terse.", body["system"]?.jsonPrimitive?.content)
        assertEquals(1, body["messages"]?.jsonArray?.size)
        assertEquals("user", body["messages"]?.jsonArray?.get(0)?.jsonObject?.get("role")?.jsonPrimitive?.content)
    }

    // -- streaming assembly -------------------------------------------------------

    @Test
    fun `stream assembles deltas from server-sent events in order`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sseBody(listOf("Hel", "lo", "!"))))

        val deltas = generator().stream(request).toList()

        assertEquals(listOf("Hel", "lo", "!"), deltas.map { it.textDelta })
    }

    @Test
    fun `stream surfaces a mid-stream error event as a typed exception`() = runTest {
        val body = buildString {
            appendSse("message_start", """{"type":"message_start","message":{}}""")
            appendSse("error", """{"type":"error","error":{"type":"overloaded_error","message":"overloaded"}}""")
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))

        val failure = runCatching { generator().stream(request).toList() }

        assertTrue(failure.exceptionOrNull() is LlmCloudException.Overloaded)
    }

    @Test
    fun `stream error event redacts an echoed key`() = runTest {
        val key = "test-anthropic-stream-error-secret-not-real"
        val body = buildString {
            appendSse("error", """{"type":"error","error":{"type":"overloaded_error","message":"retry with $key later"}}""")
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        val generator = AnthropicTextGenerator(apiKey = key, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.stream(request).toList() }.exceptionOrNull()

        assertTrue(failure.toString(), failure is LlmCloudException.Overloaded)
        assertFalse(failure.toString(), failure.toString().contains(key))
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
        assertTrue(failure.toString(), failure.toString().contains("retry with [redacted] later"))
    }

    // -- error status ---------------------------------------------------------------

    @Test
    fun `complete maps a 429 to RateLimited with the retry-after header`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("retry-after", "30")
                .setBody("""{"type":"error","error":{"type":"rate_limit_error","message":"slow down"}}"""),
        )

        val failure = runCatching { generator().complete(request) }

        val error = failure.exceptionOrNull()
        assertTrue(error is LlmCloudException.RateLimited)
        assertEquals(30L, (error as LlmCloudException.RateLimited).retryAfterSeconds)
    }

    @Test
    fun `complete maps a 401 to AuthenticationFailed`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"type":"error","error":{"type":"authentication_error","message":"bad key"}}"""),
        )

        val failure = runCatching { generator().complete(request) }

        assertTrue(failure.exceptionOrNull() is LlmCloudException.AuthenticationFailed)
    }

    @Test
    fun `HTTP error redacts an echoed key`() = runTest {
        val key = "test-anthropic-http-error-secret-not-real"
        server.enqueue(
            MockResponse().setResponseCode(401).setBody(
                """{"type":"error","error":{"type":"authentication_error","message":"rejected $key credential"}}""",
            ),
        )
        val generator = AnthropicTextGenerator(apiKey = key, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is LlmCloudException.AuthenticationFailed)
        assertFalse(failure.toString(), failure.toString().contains(key))
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
        assertTrue(failure.toString(), failure.toString().contains("rejected [redacted] credential"))
    }

    // -- malformed body -----------------------------------------------------------

    @Test
    fun `complete maps a malformed body to MalformedResponse`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("not json at all"))

        val failure = runCatching { generator().complete(request) }

        assertTrue(failure.exceptionOrNull() is LlmCloudException.MalformedResponse)
    }

    @Test
    fun `malformed response cannot print echoed key from parser failure`() = runTest {
        val key = "test-anthropic-malformed-secret-not-real"
        server.enqueue(MockResponse().setResponseCode(200).setBody("$key is not JSON"))
        val generator = AnthropicTextGenerator(apiKey = key, baseUrl = server.url("/").toString())

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is LlmCloudException.MalformedResponse)
        assertFalse(failure.toString(), failure.toString().contains(key))
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
        assertNull(failure.cause)
    }

    // -- network failure ----------------------------------------------------------

    @Test
    fun `complete maps a network failure to NetworkFailure`() = runTest {
        val deadUrl = server.url("/").toString()
        server.shutdown()

        val failure = runCatching { generator(baseUrl = deadUrl).complete(request) }

        assertTrue(failure.exceptionOrNull() is LlmCloudException.NetworkFailure)
    }

    /**
     * Every request here is billed, so a connection that drops after the request
     * was sent must fail the Ask rather than send it again.
     *
     * The first call only seeds the connection pool. OkHttp's default client retries a failure
     * on a *reused* connection, on the assumption that the pooled socket had gone stale; a
     * failure on a fresh single-route connection it does not retry. The third response is what
     * that silent replay would receive.
     */
    @Test
    fun `complete does not silently retry a request the connection dropped`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":[{"type":"text","text":"seed"}]}"""))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":[{"type":"text","text":"billed twice"}]}"""))
        val generator = generator()
        assertEquals("seed", generator.complete(request).text)

        val failure = runCatching { generator.complete(request) }

        assertEquals("The dropped Ask must reach the provider exactly once", 2, server.requestCount)
        assertTrue(
            "Expected the dropped request to fail, got ${failure.getOrNull()?.text}",
            failure.exceptionOrNull() is LlmCloudException.NetworkFailure,
        )
    }

    // -- cancellation mid-stream ----------------------------------------------------

    @Test
    fun `stream stops cleanly when the collector cancels mid-stream`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sseBody(listOf("a", "b", "c", "d", "e"))))

        val deltas = generator().stream(request).take(2).toList()

        assertEquals(listOf("a", "b"), deltas.map { it.textDelta })
    }

    // -- capabilities ---------------------------------------------------------------

    @Test
    fun `capabilities advertise streaming and a cloud provider`() {
        val capabilities = generator().capabilities

        assertTrue(capabilities.streaming)
        assertFalse(capabilities.onDevice)
    }

    private fun StringBuilder.appendSse(event: String, data: String) {
        append("event: ").append(event).append('\n')
        append("data: ").append(data).append("\n\n")
    }

    private fun sseBody(chunks: List<String>): String = buildString {
        appendSse("message_start", """{"type":"message_start","message":{}}""")
        chunks.forEach { chunk ->
            appendSse(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$chunk"}}""",
            )
        }
        appendSse("message_delta", """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}""")
        appendSse("message_stop", """{"type":"message_stop"}""")
    }
}
