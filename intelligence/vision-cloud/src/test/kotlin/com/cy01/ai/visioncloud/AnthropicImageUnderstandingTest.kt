package com.cy01.ai.visioncloud

import com.cy01.model.CaptureOrigin
import com.cy01.model.ImageRef
import com.cy01.model.Provenance
import com.cy01.model.Residency
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.io.IOException

class AnthropicImageUnderstandingTest {

    private fun closeFailingResponse(request: okhttp3.Request, body: String, key: String, throwOnClose: Int = 2, unchecked: Boolean = false): Response {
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
    fun `unchecked describe close failure is a scrubbed network failure`() = runTest {
        val key = "test-anthropic-vision-unchecked-close-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), """{"content":[{"type":"text","text":"ok"}]}""", key, unchecked = true)
        }.build()
        val understanding = AnthropicImageUnderstanding(key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "p") }.exceptionOrNull()

        assertTrue(failure.toString(), failure is VisionCloudException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
        assertTrue(failure.cause?.cause is IllegalStateException)
        assertTrue(failure.cause?.cause?.cause is IllegalArgumentException)
        assertEquals(1, failure.cause?.cause?.suppressed?.size)
    }

    @Test
    fun `unchecked describe close failure keeps parse error primary`() = runTest {
        val key = "test-anthropic-vision-unchecked-close-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "not-json", key, unchecked = true)
        }.build()
        val understanding = AnthropicImageUnderstanding(key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "p") }.exceptionOrNull()

        assertTrue(failure.toString(), failure is VisionCloudException.MalformedResponse)
        assertEquals(1, failure!!.suppressed.size)
        assertTrue(failure.suppressed.single() is IllegalStateException)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(key))
    }

    @Test
    fun `describe close failure after parsed body is scrubbed`() = runTest {
        val key = "test-anthropic-vision-close-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), """{"content":[{"type":"text","text":"ok"}]}""", key)
        }.build()
        val understanding = AnthropicImageUnderstanding(key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "p") }.exceptionOrNull()

        assertTrue(failure.toString(), failure is VisionCloudException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
        assertTrue(failure.cause?.cause is IOException)
        assertEquals(1, failure.cause?.suppressed?.size)
    }

    @Test
    fun `describe close failure suppressed on parse error is scrubbed`() = runTest {
        val key = "test-anthropic-vision-close-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "not-json", key)
        }.build()
        val understanding = AnthropicImageUnderstanding(key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "p") }.exceptionOrNull()

        assertTrue(failure.toString(), failure is VisionCloudException.MalformedResponse)
        assertEquals(1, failure!!.suppressed.size)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(key))
    }

    @Test
    fun `network failure does not print the key from nested transport causes`() = runTest {
        val key = "test-anthropic-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor {
            throw IOException("outer $key", IOException("inner $key"))
        }.build()
        val understanding = AnthropicImageUnderstanding(apiKey = key, httpClient = client, baseUrl = server.url("/").toString())
        val failure = runCatching { understanding.describe(cloudAllowedImage(), "describe") }.exceptionOrNull()

        assertTrue(failure is VisionCloudException.NetworkFailure)
        assertTrue(failure!!.cause is IOException)
        assertTrue(failure.cause?.cause is IOException)
        assertTrue(failure.stackTraceToString(), !failure.stackTraceToString().contains(key))
    }

    @Test
    fun `canceled async request does not print the key from nested transport causes`() = runTest {
        val key = "test-anthropic-vision-async-secret-not-real"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.call().cancel()
            throw IOException("outer $key", IOException("inner $key")).apply {
                addSuppressed(IOException("suppressed $key"))
            }
        }.build()
        val understanding = AnthropicImageUnderstanding(apiKey = key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "describe") }.exceptionOrNull()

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
        val key = "test-anthropic-vision-body-secret-not-real"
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
        val understanding = AnthropicImageUnderstanding(apiKey = key, httpClient = client, baseUrl = server.url("/").toString())

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "describe") }.exceptionOrNull()

        assertTrue(failure.toString(), failure is VisionCloudException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
        assertTrue(failure.cause is IOException)
        assertTrue(failure.cause?.cause is IOException)
        assertEquals(1, failure.cause?.suppressed?.size)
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

    private fun understanding(baseUrl: String = server.url("/").toString()) = AnthropicImageUnderstanding(
        apiKey = "test-key-not-real",
        baseUrl = baseUrl,
    )

    private fun cloudAllowedImage(bytes: ByteArray = byteArrayOf(1, 2, 3, 4), mimeType: String = "image/jpeg") = ImageRef(
        bytes = bytes,
        mimeType = mimeType,
        provenance = Provenance(origin = CaptureOrigin.CAPTURED_PHOTO, capturedAtEpochMs = 0L),
    )

    private fun onDeviceOnlyImage() = ImageRef(
        bytes = byteArrayOf(1, 2, 3, 4),
        mimeType = "image/jpeg",
        // AMBIENT is an audio-shaped origin, not a photo one -- but Provenance is
        // shared across ImageRef and PcmChunk, so nothing stops a caller from
        // mistagging an image this way. That is exactly the mistake the residency
        // guard exists to catch.
        provenance = Provenance(origin = CaptureOrigin.AMBIENT, capturedAtEpochMs = 0L),
    )

    // -- successful completion --------------------------------------------------

    @Test
    fun `describe returns a description and provenance on success`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"model":"claude-sonnet-4-6","content":[{"type":"text","text":"A cat."}],""" +
                    """"usage":{"input_tokens":10,"output_tokens":4}}""",
            ),
        )

        val response = understanding().describe(cloudAllowedImage(), "What is this?")

        assertEquals("A cat.", response.description)
        assertEquals("anthropic", response.provenance.providerId)
        assertEquals("claude-sonnet-4-6", response.provenance.modelId)
        assertEquals(Residency.CLOUD_ALLOWED, response.provenance.residency)
        assertEquals(14, response.provenance.tokenCount)
        assertTrue(response.provenance.latencyMs >= 0)
    }

    @Test
    fun `describe sends the image as a base64 content block with its mime type`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":[{"type":"text","text":"ok"}]}"""))
        val bytes = byteArrayOf(9, 8, 7, 6)

        understanding().describe(cloudAllowedImage(bytes = bytes, mimeType = "image/png"), "Describe it")

        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"model\":\"claude-sonnet-4-6\""))
        // The field a live call died on: it defaulted to "base64", kotlinx.serialization drops a
        // property equal to its default, so the request shipped without it and Anthropic refused
        // every upload while this suite stayed green. This line is the difference.
        assertTrue("source.type must be on the wire", body.contains("\"type\":\"base64\""))
        assertTrue(body.contains("\"media_type\":\"image/png\""))
        assertTrue(body.contains(Base64.getEncoder().encodeToString(bytes)))
    }

    // -- residency refusal (no HTTP request at all) --------------------------------

    @Test
    fun `describe refuses an on-device-only image before making any request`() = runTest {
        val failure = runCatching { understanding().describe(onDeviceOnlyImage(), "What is this?") }

        assertTrue(failure.exceptionOrNull() is VisionCloudException.ResidencyRefused)
        assertEquals(0, server.requestCount)
    }

    // -- error status ---------------------------------------------------------------

    @Test
    fun `describe maps a 401 to AuthenticationFailed`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(401).setBody(
                """{"type":"error","error":{"type":"authentication_error","message":"bad key"}}""",
            ),
        )

        val failure = runCatching { understanding().describe(cloudAllowedImage(), "What is this?") }

        assertTrue(failure.exceptionOrNull() is VisionCloudException.AuthenticationFailed)
    }

    @Test
    fun `HTTP error redacts an echoed key from parsed and fallback detail`() = runTest {
        val key = "test-anthropic-vision-http-secret-not-real"
        server.enqueue(MockResponse().setResponseCode(401).setBody(
            """{"type":"error","error":{"type":"authentication_error","message":"rejected $key credential"}}""",
        ))
        server.enqueue(MockResponse().setResponseCode(500).setBody("proxy echoed $key in raw body"))
        val understanding = AnthropicImageUnderstanding(apiKey = key, baseUrl = server.url("/").toString())

        val parsed = runCatching { understanding.describe(cloudAllowedImage(), "describe") }.exceptionOrNull()
        val fallback = runCatching { understanding.describe(cloudAllowedImage(), "describe") }.exceptionOrNull()

        assertTrue(parsed.toString(), parsed is VisionCloudException.AuthenticationFailed)
        assertTrue(fallback.toString(), fallback is VisionCloudException.ServerError)
        for (failure in listOf(parsed!!, fallback!!)) {
            assertFalse(failure.toString(), failure.toString().contains(key))
            assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(key))
            assertTrue(failure.toString(), failure.toString().contains("[redacted]"))
        }
        assertTrue(parsed.toString(), parsed.toString().contains("rejected [redacted] credential"))
        assertTrue(fallback.toString(), fallback.toString().contains("proxy echoed [redacted] in raw body"))
    }

    @Test
    fun `describe maps a 429 to RateLimited with the retry-after header`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("retry-after", "12")
                .setBody("""{"type":"error","error":{"type":"rate_limit_error","message":"slow down"}}"""),
        )

        val failure = runCatching { understanding().describe(cloudAllowedImage(), "What is this?") }

        val error = failure.exceptionOrNull()
        assertTrue(error is VisionCloudException.RateLimited)
        assertEquals(12L, (error as VisionCloudException.RateLimited).retryAfterSeconds)
    }

    // -- malformed body -----------------------------------------------------------

    @Test
    fun `describe maps a malformed body to MalformedResponse`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))

        val failure = runCatching { understanding().describe(cloudAllowedImage(), "What is this?") }

        assertTrue(failure.exceptionOrNull() is VisionCloudException.MalformedResponse)
    }

    @Test
    fun `malformed response cannot print echoed key from parser failure`() = runTest {
        val key = "test-anthropic-vision-malformed-secret-not-real"
        server.enqueue(MockResponse().setResponseCode(200).setBody("$key is not JSON"))
        val understanding = AnthropicImageUnderstanding(apiKey = key, baseUrl = server.url("/").toString())

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "describe") }.exceptionOrNull()

        assertTrue(failure.toString(), failure is VisionCloudException.MalformedResponse)
        assertFalse(failure.toString(), failure.toString().contains(key))
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(key))
        assertNull(failure.cause)
    }

    // -- network failure ----------------------------------------------------------

    @Test
    fun `describe maps a network failure to NetworkFailure`() = runTest {
        val deadUrl = server.url("/").toString()
        server.shutdown()

        val failure = runCatching { understanding(baseUrl = deadUrl).describe(cloudAllowedImage(), "What is this?") }

        assertTrue(failure.exceptionOrNull() is VisionCloudException.NetworkFailure)
    }

    /**
     * Every request here is billed, so a connection that drops after the request
     * was sent must fail the narration rather than upload the photo again.
     *
     * The first call only seeds the connection pool. OkHttp's default client retries a failure
     * on a *reused* connection, on the assumption that the pooled socket had gone stale; a
     * failure on a fresh single-route connection it does not retry. The third response is what
     * that silent replay would receive.
     */
    @Test
    fun `describe does not silently retry a request the connection dropped`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":[{"type":"text","text":"seed"}]}"""))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":[{"type":"text","text":"billed twice"}]}"""))
        val understanding = understanding()
        assertEquals("seed", understanding.describe(cloudAllowedImage(), "What is this?").description)

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "What is this?") }

        assertEquals("The dropped narration must reach the provider exactly once", 2, server.requestCount)
        assertTrue(
            "Expected the dropped request to fail, got ${failure.getOrNull()?.description}",
            failure.exceptionOrNull() is VisionCloudException.NetworkFailure,
        )
    }
}
