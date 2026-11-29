package com.cy01.ai.openaicompat

import com.cy01.ai.LlmRequest
import com.cy01.ai.Message
import com.cy01.ai.Role
import com.cy01.model.Residency
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.io.IOException
import java.io.EOFException
import java.util.concurrent.TimeUnit

/** A key-shaped value, so the redaction's pattern path is exercised as well as its exact-match path. */
internal const val TEST_KEY = "sk-test-0123456789abcdefNOTREAL"

internal fun RecordedRequest.jsonBody(): JsonObject = Json.parseToJsonElement(body.readUtf8()).jsonObject

/** Every message in [error]'s cause chain, plus its full stack-trace text. */
internal fun everythingPrintedAbout(error: Throwable): String {
    val out = ByteArrayOutputStream()
    PrintStream(out, true, Charsets.UTF_8).use { error.printStackTrace(it) }
    return generateSequence(error) { it.cause }.joinToString("\n") { "$it ${it.message}" } + "\n" + out.toString(Charsets.UTF_8)
}

internal fun closeFailingResponse(request: Request, body: String, key: String, throwOnClose: Int = 1, unchecked: Boolean = false, cancelOnClose: Boolean = false): Response {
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
                        if (cancelOnClose) throw CancellationException("close $key").apply {
                            initCause(IllegalStateException("nested $key"))
                            addSuppressed(IllegalStateException("suppressed $key"))
                        }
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

class OpenAiCompatTextGeneratorTest {

    @Test
    fun `unchecked close failure stays suppressed on block cancellation`() = runTest {
        val http = OpenAiCompatHttp(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), OkHttpClient())
        val response = closeFailingResponse(Request.Builder().url(server.url("/")).build(), "", TEST_KEY, unchecked = true)
        val primary = CancellationException("block canceled")

        val failure = runCatching { http.useScrubbed(response) { throw primary } }.exceptionOrNull()

        assertSame(primary, failure)
        assertEquals(1, failure!!.suppressed.size)
        assertTrue(failure.suppressed.single() is IllegalStateException)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
    }

    @Test
    fun `unchecked close failure on canceled streaming call is scrubbed cancellation`() = runTest {
        val client = OkHttpClient()
        val http = OpenAiCompatHttp(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)
        val request = Request.Builder().url(server.url("/")).build()
        val call = client.newCall(request).apply { cancel() }
        val response = closeFailingResponse(request, "", TEST_KEY, unchecked = true)

        val failure = runCatching { http.useScrubbed(response, call) { Unit } }.exceptionOrNull()

        assertTrue(failure.toString(), failure is CancellationException)
        assertTrue(failure!!.cause is IllegalStateException)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
    }

    @Test
    fun `close cancellation remains scrubbed cancellation`() = runTest {
        val http = OpenAiCompatHttp(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), OkHttpClient())
        val response = closeFailingResponse(Request.Builder().url(server.url("/")).build(), "", TEST_KEY, cancelOnClose = true)

        val failure = runCatching { http.useScrubbed(response) { Unit } }.exceptionOrNull()

        assertTrue(failure.toString(), failure is CancellationException)
        assertTrue(failure!!.cause is CancellationException)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
    }

    @Test
    fun `unchecked complete close failure is a scrubbed network failure`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), """{"choices":[{"message":{"content":"ok"}}]}""", TEST_KEY, throwOnClose = 2, unchecked = true)
        }.build()
        val generator = OpenAiCompatTextGenerator(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
        assertTrue(failure.cause?.cause is IllegalArgumentException)
        assertEquals(1, failure.cause?.suppressed?.size)
    }

    @Test
    fun `unchecked stream close failure keeps parse error primary`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "data: not-json\n\n", TEST_KEY, unchecked = true)
        }.build()
        val generator = OpenAiCompatTextGenerator(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)

        val failure = runCatching { generator.stream(request).toList() }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.MalformedResponse)
        assertEquals(1, failure!!.suppressed.size)
        assertTrue(failure.suppressed.single() is IllegalStateException)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
    }

    @Test
    fun `stream close failure is a scrubbed network failure`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "data: [DONE]\n\n", TEST_KEY)
        }.build()
        val generator = OpenAiCompatTextGenerator(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)

        val failure = runCatching { generator.stream(request).toList() }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
        assertTrue(failure.cause?.cause is IOException)
        assertEquals(1, failure.cause?.suppressed?.size)
    }

    @Test
    fun `stream close failure suppressed on parse error is scrubbed`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "data: not-json\n\n", TEST_KEY)
        }.build()
        val generator = OpenAiCompatTextGenerator(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)

        val failure = runCatching { generator.stream(request).toList() }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.MalformedResponse)
        assertEquals(1, failure!!.suppressed.size)
        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
    }

    @Test
    fun `complete close failure after parsed body is a scrubbed network failure`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), """{"choices":[{"message":{"content":"ok"}}]}""", TEST_KEY, throwOnClose = 2)
        }.build()
        val generator = OpenAiCompatTextGenerator(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
    }

    @Test
    fun `complete close failure suppressed on parse error is scrubbed`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            closeFailingResponse(chain.request(), "not-json", TEST_KEY, throwOnClose = 2)
        }.build()
        val generator = OpenAiCompatTextGenerator(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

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

    private fun baseUrl() = server.url("/v1").toString()

    private fun openAi(model: String = "gpt-6-sol") =
        OpenAiCompatTextGenerator(TEST_KEY, model, OpenAiCompatEndpoint.openAi(baseUrl()))

    private fun openRouter(
        model: String = "openai/gpt-6-sol",
        attribution: OpenRouterAttribution? = null,
        dataPolicy: OpenRouterDataPolicy = OpenRouterDataPolicy.DEFAULT,
    ) = OpenAiCompatTextGenerator(TEST_KEY, model, OpenAiCompatEndpoint.openRouter(baseUrl(), attribution, dataPolicy))

    private val request = LlmRequest(
        messages = listOf(
            Message(Role.SYSTEM, "Be terse."),
            Message(Role.USER, "Hello"),
            Message(Role.ASSISTANT, "Hi."),
            Message(Role.USER, "Again"),
        ),
    )

    private fun ok(body: String = """{"model":"m","choices":[{"message":{"content":"ok"}}]}""") =
        MockResponse().setResponseCode(200).setBody(body)

    // -- request shape per preset -------------------------------------------------------

    @Test
    fun `an OpenAI request goes to chat completions with bearer auth and OpenAI's own fields`() = runTest {
        server.enqueue(ok())

        openAi().complete(request.copy(temperature = 0.7))

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer $TEST_KEY", recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("HTTP-Referer"))
        assertNull(recorded.getHeader("X-OpenRouter-Title"))
        val body = recorded.jsonBody()
        assertEquals("gpt-6-sol", body["model"]?.jsonPrimitive?.content)
        assertEquals(1024, body["max_completion_tokens"]?.jsonPrimitive?.int)
        assertFalse("OpenAI must not keep the completion", body["store"]!!.jsonPrimitive.boolean)
        assertNull(body["max_tokens"])
        assertNull(body["provider"])
        assertNull(body["temperature"])
        assertNull(body["stream"])
        val messages = body["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("developer", "user", "assistant", "user"), messages.map { it["role"]!!.jsonPrimitive.content })
        assertEquals(listOf("Be terse.", "Hello", "Hi.", "Again"), messages.map { it["content"]!!.jsonPrimitive.content })
    }

    @Test
    fun `an OpenRouter request uses max_tokens, the system role and denies data collection by default`() = runTest {
        server.enqueue(ok())

        openRouter().complete(request.copy(maxOutputTokens = 200))

        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer $TEST_KEY", recorded.getHeader("Authorization"))
        assertNull("attribution is off unless configured", recorded.getHeader("HTTP-Referer"))
        assertNull(recorded.getHeader("X-OpenRouter-Title"))
        val body = recorded.jsonBody()
        assertEquals("openai/gpt-6-sol", body["model"]?.jsonPrimitive?.content)
        assertEquals(200, body["max_tokens"]?.jsonPrimitive?.int)
        assertNull(body["max_completion_tokens"])
        assertNull(body["store"])
        assertEquals("deny", body["provider"]?.jsonObject?.get("data_collection")?.jsonPrimitive?.content)
        assertNull(body["provider"]?.jsonObject?.get("zdr"))
        assertEquals("system", body["messages"]!!.jsonArray[0].jsonObject["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun `OpenRouter's other data policies send the account default or zero retention`() = runTest {
        server.enqueue(ok())
        server.enqueue(ok())

        openRouter(dataPolicy = OpenRouterDataPolicy.ACCOUNT_SETTINGS).complete(request)
        openRouter(dataPolicy = OpenRouterDataPolicy.DENY_DATA_COLLECTION_ZERO_RETENTION).complete(request)

        assertNull(server.takeRequest().jsonBody()["provider"])
        val zdr = server.takeRequest().jsonBody()["provider"]!!.jsonObject
        assertEquals("deny", zdr["data_collection"]!!.jsonPrimitive.content)
        assertTrue(zdr["zdr"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `OpenRouter attribution headers are sent only when configured`() = runTest {
        server.enqueue(ok())

        openRouter(attribution = OpenRouterAttribution("https://example.invalid/app", "Example")).complete(request)

        val recorded = server.takeRequest()
        assertEquals("https://example.invalid/app", recorded.getHeader("HTTP-Referer"))
        assertEquals("Example", recorded.getHeader("X-OpenRouter-Title"))
    }

    // -- complete ---------------------------------------------------------------------------

    @Test
    fun `complete takes text, the routed model and usage from the response`() = runTest {
        server.enqueue(
            ok(
                """{"id":"gen-1","model":"openai/gpt-6-sol-2026-05","choices":[{"message":{"role":"assistant","content":"Hi!"},""" +
                    """"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8,"cost":0.0001}}""",
            ),
        )

        val response = openRouter().complete(request)

        assertEquals("Hi!", response.text)
        assertEquals("openrouter", response.provenance.providerId)
        assertEquals("openai/gpt-6-sol-2026-05", response.provenance.modelId)
        assertEquals(Residency.CLOUD_ALLOWED, response.provenance.residency)
        assertEquals(8, response.provenance.tokenCount)
        assertTrue(response.provenance.latencyMs >= 0)
    }

    @Test
    fun `complete sums usage without a total, reports null without usage, and falls back to the configured model`() = runTest {
        server.enqueue(ok("""{"model":"gpt-6-sol","choices":[{"message":{"content":"a"}}],"usage":{"prompt_tokens":4,"completion_tokens":2}}"""))
        server.enqueue(ok("""{"choices":[{"message":{"content":"b"}}]}"""))

        val summed = openAi().complete(request)
        val bare = openAi(model = "gpt-6-luna").complete(request)

        assertEquals("openai", summed.provenance.providerId)
        assertEquals(6, summed.provenance.tokenCount)
        assertNull(bare.provenance.tokenCount)
        assertEquals("gpt-6-luna", bare.provenance.modelId)
    }

    @Test
    fun `complete speaks a refusal when the model declines`() = runTest {
        server.enqueue(ok("""{"choices":[{"message":{"content":null,"refusal":"I can't help with that."}}]}"""))

        assertEquals("I can't help with that.", openAi().complete(request).text)
    }

    @Test
    fun `complete treats an OpenRouter error inside a 200 as a failure`() = runTest {
        server.enqueue(ok("""{"error":{"code":429,"message":"Rate limit exceeded","metadata":{"error_type":"rate_limit_exceeded"}}}"""))

        val failure = runCatching { openRouter().complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.RateLimited)
    }

    // -- stream -----------------------------------------------------------------------------

    private fun chunk(content: String) =
        """{"id":"c","object":"chat.completion.chunk","model":"gpt-6-sol","choices":[{"index":0,"delta":{"content":"$content"},"finish_reason":null}]}"""

    private fun sse(vararg data: String) = data.joinToString("") { "data: $it\n\n" }

    @Test
    fun `stream asks for SSE and emits deltas in order until DONE`() = runTest {
        val body = sse(
            """{"choices":[{"index":0,"delta":{"role":"assistant","content":""}}]}""",
            chunk("Hel"),
            chunk("lo"),
            """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            // OpenAI's include_usage chunk: empty choices.
            """{"choices":[],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}""",
            "[DONE]",
            chunk("never"),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))

        val deltas = openAi().stream(request).toList()

        assertEquals(listOf("Hel", "lo"), deltas.map { it.textDelta })
        val recorded = server.takeRequest()
        assertTrue(recorded.jsonBody()["stream"]!!.jsonPrimitive.boolean)
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
    }

    @Test
    fun `stream skips OpenRouter keep-alive comments and its usage chunk`() = runTest {
        val body = ": OPENROUTER PROCESSING\n\n" +
            sse(chunk("A"), chunk("B")) +
            ": OPENROUTER PROCESSING\n\n" +
            sse(
                """{"choices":[{"index":0,"delta":{"content":"","role":"assistant"},"finish_reason":"stop"}],"usage":{"total_tokens":9}}""",
                "[DONE]",
            )
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))

        assertEquals(listOf("A", "B"), openRouter().stream(request).toList().map { it.textDelta })
    }

    @Test
    fun `stream reassembles an event split across data lines and across network reads`() = runTest {
        val splitEvent = "data: {\"choices\":[{\"index\":0,\n" + "data: \"delta\":{\"content\":\"joined\"}}]}\n\n"
        val body = splitEvent + sse(chunk("tail"), "[DONE]")
        // Seven bytes per read: every event, and the UTF-8 of every line, arrives in pieces.
        server.enqueue(MockResponse().setResponseCode(200).setBody(body).throttleBody(7, 1, TimeUnit.MILLISECONDS))

        assertEquals(listOf("joined", "tail"), openAi().stream(request).toList().map { it.textDelta })
    }

    @Test
    fun `stream keeps the last event when the body ends without DONE or a blank line`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("data: ${chunk("x")}\n\ndata: ${chunk("y")}"))

        assertEquals(listOf("x", "y"), openAi().stream(request).toList().map { it.textDelta })
    }

    @Test
    fun `stream surfaces OpenRouter's mid-stream error chunk as a typed exception`() = runTest {
        val body = sse(
            chunk("partial"),
            """{"id":"c","object":"chat.completion.chunk","provider":"openai","error":{"code":"server_error",""" +
                """"message":"Provider disconnected unexpectedly"},"choices":[{"index":0,"delta":{"content":""},"finish_reason":"error"}]}""",
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))

        val failure = runCatching { openRouter().stream(request).toList() }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.ServerError)
        assertTrue(failure!!.message!!.contains("Provider disconnected unexpectedly"))
    }

    @Test
    fun `stream treats finish_reason error without an error object as a failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sse("""{"choices":[{"delta":{},"finish_reason":"error"}]}""")))

        val failure = runCatching { openRouter().stream(request).toList() }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.ServerError)
    }

    @Test
    fun `stream maps an HTTP error before the stream starts`() = runTest {
        server.enqueue(MockResponse().setResponseCode(402).setBody("""{"error":{"code":402,"message":"Insufficient credits"}}"""))

        val failure = runCatching { openRouter().stream(request).toList() }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.InsufficientCredits)
    }

    @Test
    fun `stream stops cleanly when the collector cancels mid-stream`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sse(chunk("a"), chunk("b"), chunk("c"), chunk("d"), "[DONE]")))

        assertEquals(listOf("a", "b"), openAi().stream(request).take(2).toList().map { it.textDelta })
    }

    // -- error mapping ------------------------------------------------------------------------

    private suspend fun failureFor(response: MockResponse, generator: OpenAiCompatTextGenerator = openAi()): Throwable? {
        server.enqueue(response)
        return runCatching { generator.complete(request) }.exceptionOrNull()
    }

    private fun openAiError(code: Int, type: String?, errorCode: String? = null, message: String = "boom") =
        MockResponse().setResponseCode(code).setBody(
            """{"error":{"message":"$message","type":${type?.let { "\"$it\"" }},"param":null,"code":${errorCode?.let { "\"$it\"" }}}}""",
        )

    @Test
    fun `400 maps to InvalidRequest`() = runTest {
        assertTrue(failureFor(openAiError(400, "invalid_request_error")) is OpenAiCompatException.InvalidRequest)
    }

    @Test
    fun `401 maps to AuthenticationFailed`() = runTest {
        assertTrue(failureFor(openAiError(401, "invalid_request_error", "invalid_api_key")) is OpenAiCompatException.AuthenticationFailed)
    }

    @Test
    fun `403 maps to AccessDenied`() = runTest {
        assertTrue(failureFor(openAiError(403, null, "unsupported_country_region_territory")) is OpenAiCompatException.AccessDenied)
    }

    @Test
    fun `404 maps to ModelNotFound naming the configured model`() = runTest {
        val failure = failureFor(openAiError(404, "invalid_request_error", "model_not_found"), openAi(model = "gpt-typo"))
        assertEquals("gpt-typo", (failure as OpenAiCompatException.ModelNotFound).modelId)
    }

    @Test
    fun `429 for pacing maps to RateLimited with Retry-After`() = runTest {
        val failure = failureFor(openAiError(429, "rate_limit_error", "slow_down").addHeader("Retry-After", "17"))
        assertEquals(17L, (failure as OpenAiCompatException.RateLimited).retryAfterSeconds)
    }

    @Test
    fun `429 for exhausted credit maps to InsufficientCredits, not RateLimited`() = runTest {
        assertTrue(failureFor(openAiError(429, "insufficient_quota")) is OpenAiCompatException.InsufficientCredits)
        assertTrue(failureFor(openAiError(429, null, "credit_balance_exhausted")) is OpenAiCompatException.InsufficientCredits)
    }

    @Test
    fun `5xx maps to ServerError with its status`() = runTest {
        assertEquals(500, (failureFor(openAiError(500, "server_error")) as OpenAiCompatException.ServerError).statusCode)
        assertEquals(502, (failureFor(MockResponse().setResponseCode(502).setBody("bad gateway")) as OpenAiCompatException.ServerError).statusCode)
    }

    @Test
    fun `503 is Overloaded from OpenAI and NoEligibleProvider from OpenRouter`() = runTest {
        assertTrue(failureFor(openAiError(503, "service_unavailable_error", "server_is_overloaded")) is OpenAiCompatException.Overloaded)
        val routed = failureFor(
            MockResponse().setResponseCode(503).setBody("""{"error":{"code":503,"message":"No endpoints found matching your data policy"}}"""),
            openRouter(),
        )
        assertTrue(routed.toString(), routed is OpenAiCompatException.NoEligibleProvider)
        assertTrue(routed!!.message!!.contains("No endpoints found matching your data policy"))
    }

    @Test
    fun `a malformed success body maps to MalformedResponse`() = runTest {
        assertTrue(failureFor(ok("not json")) is OpenAiCompatException.MalformedResponse)
    }

    @Test
    fun `an error message names the vendor`() = runTest {
        assertTrue(failureFor(openAiError(400, null))!!.message!!.startsWith("OpenAI "))
        assertTrue(failureFor(openAiError(400, null), openRouter())!!.message!!.startsWith("OpenRouter "))
    }

    // -- key hygiene --------------------------------------------------------------------------

    @Test
    fun `the key never appears in an exception or anything printed while failing`() = runTest {
        val masked = TEST_KEY.take(8) + "*****" + TEST_KEY.takeLast(4)
        val capturedOut = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        System.setOut(PrintStream(capturedOut, true, Charsets.UTF_8))
        System.setErr(PrintStream(capturedOut, true, Charsets.UTF_8))
        val failures = try {
            listOf(
                failureFor(openAiError(401, "invalid_request_error", "invalid_api_key", "Incorrect API key provided: $masked.")),
                failureFor(MockResponse().setResponseCode(401).setBody("raw echo $TEST_KEY")),
                failureFor(ok("""{"error":{"code":401,"message":"key $TEST_KEY rejected"}}"""), openRouter()),
            )
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }

        failures.forEach { failure ->
            val printed = everythingPrintedAbout(failure!!)
            assertFalse(printed, printed.contains(TEST_KEY))
            assertFalse(printed, printed.contains(masked))
            assertTrue(printed, printed.contains("[redacted]"))
        }
        val console = capturedOut.toString(Charsets.UTF_8)
        assertFalse(console, console.contains(TEST_KEY))
    }

    // -- transport ------------------------------------------------------------------------------

    @Test
    fun `network failure sanitizes nested transport causes`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor {
            throw EOFException("outer $TEST_KEY").apply {
                initCause(IOException("inner $TEST_KEY"))
                addSuppressed(IOException("suppressed $TEST_KEY"))
            }
        }.build()
        val generator = OpenAiCompatTextGenerator(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
        assertTrue(failure.cause is EOFException)
        assertTrue(failure.cause?.cause is IOException)
    }

    @Test
    fun `canceled async request sanitizes nested transport causes`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.call().cancel()
            throw IOException("outer $TEST_KEY", IOException("inner $TEST_KEY")).apply {
                addSuppressed(IOException("suppressed $TEST_KEY"))
            }
        }.build()
        val generator = OpenAiCompatTextGenerator(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is CancellationException)
        val canceled = failure as CancellationException
        assertEquals("Request canceled", canceled.message)
        assertFalse(canceled.stackTraceToString(), canceled.stackTraceToString().contains(TEST_KEY))
        val safeCause = generateSequence(canceled as Throwable?) { it.cause }.filterIsInstance<IOException>().firstOrNull()
        assertTrue(canceled.stackTraceToString(), safeCause is IOException)
        assertTrue(safeCause?.cause is IOException)
        assertEquals(1, safeCause?.suppressed?.size)
    }

    @Test
    fun `successful response body read sanitizes transport failure`() = runTest {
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
                            throw IOException("outer $TEST_KEY", IOException("inner $TEST_KEY")).apply {
                                addSuppressed(IOException("suppressed $TEST_KEY"))
                            }
                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() = Unit
                    }.buffer()
                })
                .build()
        }.build()
        val generator = OpenAiCompatTextGenerator(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.NetworkFailure)
        assertFalse(failure!!.stackTraceToString(), failure.stackTraceToString().contains(TEST_KEY))
        assertTrue(failure.cause is IOException)
        assertTrue(failure.cause?.cause is IOException)
        assertEquals(1, failure.cause?.suppressed?.size)
    }

    @Test
    fun `canceled stream execution sanitizes nested transport causes`() {
        assertCanceledStreamTransportIsScrubbed(failDuringRead = false)
    }

    @Test
    fun `canceled stream line read sanitizes nested transport causes`() {
        assertCanceledStreamTransportIsScrubbed(failDuringRead = true)
    }

    private fun assertCanceledStreamTransportIsScrubbed(failDuringRead: Boolean) = runTest {
        fun transportFailure() = IOException("outer $TEST_KEY", IOException("inner $TEST_KEY")).apply {
            addSuppressed(IOException("suppressed $TEST_KEY"))
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.call().cancel()
            throw transportFailure()
        }.build()
        val http = OpenAiCompatHttp(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(baseUrl()), client)
        val call = client.newCall(Request.Builder().url(baseUrl()).build())
        val failure = if (failDuringRead) {
            call.cancel()
            val source = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long = throw transportFailure()
                override fun timeout(): Timeout = Timeout.NONE
                override fun close() = Unit
            }.buffer()
            runCatching { http.readLine(source, call) }.exceptionOrNull()
        } else {
            runCatching { http.executeAsync(call, "Stream canceled") }.exceptionOrNull()
        }

        assertTrue(failure.toString(), failure is CancellationException)
        val canceled = failure as CancellationException
        assertEquals("Stream canceled", canceled.message)
        assertFalse(canceled.stackTraceToString(), canceled.stackTraceToString().contains(TEST_KEY))
        val transportCause = generateSequence(canceled.cause) { it.cause }.first { it is IOException }
        assertTrue(transportCause.cause is IOException)
        assertEquals(1, transportCause.suppressed.size)
    }

    /**
     * The case OkHttp's default client silently retries: a request on a pooled keep-alive
     * connection that the server drops after reading it. A first call warms the pool; the second
     * is dropped. With `retryOnConnectionFailure(true)` OkHttp resends it on a fresh connection and
     * the call "succeeds" as two provider requests; with it off, it fails as one.
     */
    @Test
    fun `a connection failure is not retried, so one call is one provider request`() = runTest {
        val generator = openAi()
        server.enqueue(ok())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(ok())
        generator.complete(request)
        val before = server.requestCount

        val failure = runCatching { generator.complete(request) }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.NetworkFailure)
        assertEquals(1, server.requestCount - before)
    }

    @Test
    fun `a dead server maps to NetworkFailure`() = runTest {
        val deadUrl = baseUrl()
        server.shutdown()

        val failure = runCatching {
            OpenAiCompatTextGenerator(TEST_KEY, "m", OpenAiCompatEndpoint.openAi(deadUrl)).complete(request)
        }.exceptionOrNull()

        assertTrue(failure.toString(), failure is OpenAiCompatException.NetworkFailure)
    }

    @Test
    fun `capabilities advertise streaming and a cloud provider`() {
        val capabilities = openAi().capabilities
        assertTrue(capabilities.streaming)
        assertFalse(capabilities.onDevice)
    }
}
