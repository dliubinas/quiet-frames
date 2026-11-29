package com.cy01.ai.openaicompat

import com.cy01.model.CaptureOrigin
import com.cy01.model.ImageRef
import com.cy01.model.Provenance
import com.cy01.model.Residency
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

class OpenAiCompatImageUnderstandingTest {

    @Test
    fun `describe close failure after parsed body is scrubbed`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), """{"choices":[{"message":{"content":"ok"}}]}""", TEST_KEY, throwOnClose = 2)
        }.build()
        val understanding = OpenAiCompatImageUnderstanding(TEST_KEY, "m", endpoint(OpenAiCompatPreset.OPENAI), client)

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "p") }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
    }

    @Test
    fun `describe close failure suppressed on parse error is scrubbed`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "not-json", TEST_KEY, throwOnClose = 2)
        }.build()
        val understanding = OpenAiCompatImageUnderstanding(TEST_KEY, "m", endpoint(OpenAiCompatPreset.OPENAI), client)

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "p") }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.MalformedResponse)
        assertEquals(1, failure!!.suppressed.size)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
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

    private fun endpoint(preset: OpenAiCompatPreset) = when (preset) {
        OpenAiCompatPreset.OPENAI -> OpenAiCompatEndpoint.openAi(server.url("/v1").toString())
        OpenAiCompatPreset.OPENROUTER -> OpenAiCompatEndpoint.openRouter(server.url("/v1").toString())
    }

    private fun understanding(preset: OpenAiCompatPreset = OpenAiCompatPreset.OPENAI, model: String = "gpt-6-luna") =
        OpenAiCompatImageUnderstanding(TEST_KEY, model, endpoint(preset))

    private fun cloudAllowedImage(bytes: ByteArray = byteArrayOf(1, 2, 3, 4), mimeType: String = "image/jpeg") = ImageRef(
        bytes = bytes,
        mimeType = mimeType,
        provenance = Provenance(origin = CaptureOrigin.CAPTURED_PHOTO, capturedAtEpochMs = 0L),
    )

    /** Mistagged on purpose, as in the Anthropic test: the guard exists to catch exactly this. */
    private fun onDeviceOnlyImage() = ImageRef(
        bytes = byteArrayOf(1, 2, 3, 4),
        mimeType = "image/jpeg",
        provenance = Provenance(origin = CaptureOrigin.AMBIENT, capturedAtEpochMs = 0L),
    )

    private fun ok(body: String = """{"model":"gpt-6-luna","choices":[{"message":{"content":"ok"}}]}""") =
        MockResponse().setResponseCode(200).setBody(body)

    // -- request shape ----------------------------------------------------------------------

    @Test
    fun `describe sends the prompt then the image as a base64 data URL with its MIME type`() = runTest {
        server.enqueue(ok())
        val bytes = byteArrayOf(9, 8, 7, 6)

        understanding().describe(cloudAllowedImage(bytes = bytes, mimeType = "image/png"), "Describe it")

        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer $TEST_KEY", recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("HTTP-Referer"))
        val body = recorded.jsonBody()
        assertEquals("gpt-6-luna", body["model"]!!.jsonPrimitive.content)
        assertEquals(1024, body["max_completion_tokens"]!!.jsonPrimitive.int)
        assertFalse(body["store"]!!.jsonPrimitive.boolean)
        assertNull(body["provider"])
        val message = body["messages"]!!.jsonArray.single().jsonObject
        assertEquals("user", message["role"]!!.jsonPrimitive.content)
        val parts = message["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("text", "image_url"), parts.map { it["type"]!!.jsonPrimitive.content })
        assertEquals("Describe it", parts[0]["text"]!!.jsonPrimitive.content)
        assertEquals(
            "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes),
            parts[1]["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `an OpenRouter vision request carries max_tokens and the data-collection denial`() = runTest {
        server.enqueue(ok())

        understanding(OpenAiCompatPreset.OPENROUTER, "openai/gpt-6-luna").describe(cloudAllowedImage(), "What is this?")

        val body = server.takeRequest().jsonBody()
        assertEquals(1024, body["max_tokens"]!!.jsonPrimitive.int)
        assertNull(body["store"])
        assertEquals("deny", body["provider"]!!.jsonObject["data_collection"]!!.jsonPrimitive.content)
    }

    // -- response ---------------------------------------------------------------------------

    @Test
    fun `describe returns the description, the routed model and usage`() = runTest {
        server.enqueue(
            ok(
                """{"model":"openai/gpt-6-luna-2026-05","choices":[{"message":{"content":"A cat."}}],""" +
                    """"usage":{"prompt_tokens":140,"completion_tokens":4,"total_tokens":144}}""",
            ),
        )

        val response = understanding(OpenAiCompatPreset.OPENROUTER, "openai/gpt-6-luna").describe(cloudAllowedImage(), "What is this?")

        assertEquals("A cat.", response.description)
        assertEquals("openrouter", response.provenance.providerId)
        assertEquals("openai/gpt-6-luna-2026-05", response.provenance.modelId)
        assertEquals(Residency.CLOUD_ALLOWED, response.provenance.residency)
        assertEquals(144, response.provenance.tokenCount)
    }

    // -- refusals before any request ----------------------------------------------------------

    @Test
    fun `describe refuses an on-device-only image before making any request, for both presets`() = runTest {
        OpenAiCompatPreset.entries.forEach { preset ->
            val failure = runCatching { understanding(preset).describe(onDeviceOnlyImage(), "What is this?") }.exceptionOrNull()

            assertTrue("$preset: $failure", failure is OpenAiCompatException.ResidencyRefused)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `describe refuses an image type the vendors don't document, before making any request`() = runTest {
        val failure = runCatching {
            understanding().describe(cloudAllowedImage(mimeType = "image/jpeg;x=1,"), "What is this?")
        }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.InvalidRequest)
        assertEquals(0, server.requestCount)
    }

    // -- errors and transport -----------------------------------------------------------------

    @Test
    fun `describe maps 401, 403 and 429 and keeps the key out of the message`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"Incorrect API key provided: $TEST_KEY","type":"invalid_request_error"}}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":{"code":403,"message":"flagged"}}"""))
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "3").setBody("""{"error":{"code":429,"message":"slow"}}"""))

        val auth = runCatching { understanding().describe(cloudAllowedImage(), "p") }.exceptionOrNull()
        val denied = runCatching { understanding(OpenAiCompatPreset.OPENROUTER).describe(cloudAllowedImage(), "p") }.exceptionOrNull()
        val limited = runCatching { understanding(OpenAiCompatPreset.OPENROUTER).describe(cloudAllowedImage(), "p") }.exceptionOrNull()

        assertTrue(auth.toString(), auth is OpenAiCompatException.AuthenticationFailed)
        assertFalse(everythingPrintedAbout(auth!!).contains(TEST_KEY))
        assertTrue(denied.toString(), denied is OpenAiCompatException.AccessDenied)
        assertEquals(3L, (limited as OpenAiCompatException.RateLimited).retryAfterSeconds)
    }

    @Test
    fun `describe sanitizes a successful response body read failure`() = runTest {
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
                        override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("read $TEST_KEY")
                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() = Unit
                    }.buffer()
                })
                .build()
        }.build()
        val understanding = OpenAiCompatImageUnderstanding(TEST_KEY, "m", endpoint(OpenAiCompatPreset.OPENAI), client)

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "p") }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
        assertTrue(failure.cause is IOException)
    }

    @Test
    fun `describe does not retry a dropped connection`() = runTest {
        val understanding = understanding()
        server.enqueue(ok())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(ok())
        understanding.describe(cloudAllowedImage(), "warm the pool")
        val before = server.requestCount

        val failure = runCatching { understanding.describe(cloudAllowedImage(), "p") }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.NetworkFailure)
        assertEquals(1, server.requestCount - before)
    }
}
