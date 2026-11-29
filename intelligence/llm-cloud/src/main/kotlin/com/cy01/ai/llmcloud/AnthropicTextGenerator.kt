package com.cy01.ai.llmcloud

import com.cy01.ai.CloudRequestConsent
import com.cy01.ai.AiProvenance
import com.cy01.ai.LlmCapabilities
import com.cy01.ai.LlmDelta
import com.cy01.ai.LlmRequest
import com.cy01.ai.LlmResponse
import com.cy01.ai.Role
import com.cy01.ai.TextGenerator
import com.cy01.model.Residency
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException
import kotlin.coroutines.resumeWithException

/** Identifies this provider in every [AiProvenance] it produces. */
private const val PROVIDER_ID = "anthropic"

/** Anthropic Messages API version this client speaks. Bumping it is a breaking-change decision, not a config knob. */
private const val ANTHROPIC_VERSION = "2023-06-01"

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/** Named model ids for [AnthropicTextGenerator]'s `model` constructor parameter. */
object AnthropicModel {
    /** Anthropic's most capable model. Higher latency and cost than [SONNET_5] -- reach for it when quality matters more than round-trip time. */
    const val OPUS_5 = "claude-opus-5"

    /**
     * The default for this module. A wearable assistant's reply is spoken back to
     * the user, so time-to-first-token dominates the experience far more than it
     * would in a chat UI -- Sonnet-tier latency is the right default here, with
     * [OPUS_5] available for call sites that can afford to wait for more capability.
     */
    const val SONNET_5 = "claude-sonnet-5"
}

/**
 * [TextGenerator] backed by the Anthropic Messages API.
 *
 * Takes text in, text out -- see [TextGenerator]'s own doc for why that alone is
 * what keeps this provider from ever becoming a path for ambient audio to leave the
 * device. There is nothing in this class that could weaken that guarantee; it has
 * no audio-shaped input to begin with, and never will as long as it only implements
 * this interface.
 *
 * @param apiKey Passed in by the caller on every construction. Never read from an
 *   environment variable, a properties file, or `gradle.properties` -- this module
 *   has no opinion on where the key lives at rest; that is `:data:settings`' job.
 * @param model Defaults to [AnthropicModel.SONNET_5]. Configurable so a caller can
 *   opt into [AnthropicModel.OPUS_5], or any future model id, without a code change
 *   in this module.
 * @param httpClient Injected so tests can point it at MockWebServer with no real
 *   network access; production callers can share one client across providers.
 *   The default never retries on a connection failure: every request is billed, and
 *   OkHttp's default client silently resends one whose reused connection dropped,
 *   so one Ask could become two paid requests. A caller passing its
 *   own client takes that choice back.
 * @param baseUrl Injected for the same reason as [httpClient]. Defaults to the real API.
 * @param defaultMaxOutputTokens Used when [LlmRequest.maxOutputTokens] is left null.
 *   1024 tokens is generous for a spoken reply while still bounding worst-case
 *   latency -- this backs a voice assistant, not a document generator.
 * @param maxContextTokens Advisory only, reported via [capabilities]. Not fetched
 *   live from Anthropic's Models API: that would mean a network round trip before
 *   this class could report anything about itself, for a number that only ever
 *   feeds a capability hint.
 */
class AnthropicTextGenerator(
    private val apiKey: String,
    private val model: String = AnthropicModel.SONNET_5,
    private val httpClient: OkHttpClient = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
    baseUrl: String = "https://api.anthropic.com",
    private val defaultMaxOutputTokens: Int = 1024,
    private val maxContextTokens: Int = 1_000_000,
) : TextGenerator {

    private val baseUrl = baseUrl.trimEnd('/')

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    override val capabilities: LlmCapabilities
        get() = LlmCapabilities(streaming = true, onDevice = false, maxContextTokens = maxContextTokens)

    override suspend fun complete(request: LlmRequest): LlmResponse {
        val httpRequest = buildHttpRequest(request, stream = false)
        val startedAtNanos = System.nanoTime()
        val response = httpClient.newCall(httpRequest).awaitResponse()
        val latencyMs = (System.nanoTime() - startedAtNanos) / 1_000_000
        return response.useScrubbed(apiKey) { resp ->
            if (!resp.isSuccessful) throw mapHttpError(resp)
            val bodyText = try {
                resp.body.string()
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw LlmCloudException.NetworkFailure(e, apiKey)
            }
            val parsed = decodeOrThrow<MessagesResponseBody>(bodyText)
            val text = parsed.content.firstOrNull { it.type == "text" }?.text.orEmpty()
            LlmResponse(
                text = text,
                provenance = AiProvenance(
                    providerId = PROVIDER_ID,
                    modelId = parsed.model ?: model,
                    latencyMs = latencyMs,
                    residency = Residency.CLOUD_ALLOWED,
                    tokenCount = parsed.usage?.totalTokens(),
                ),
            )
        }
    }

    /**
     * Streams text deltas as they arrive over server-sent events.
     *
     * Note what this cannot do: [LlmDelta] carries only a text fragment, with no
     * slot for [AiProvenance] -- that type only exists on [LlmResponse]. A streamed
     * reply therefore has nowhere to put its latency, token count, or residency tag;
     * a caller that needs provenance recorded for a spoken reply must call
     * [complete] instead. That is a limitation of the [TextGenerator] seam, not
     * something this implementation can paper over.
     */
    @OptIn(InternalCoroutinesApi::class)
    override fun stream(request: LlmRequest): Flow<LlmDelta> = flow {
        val httpRequest = buildHttpRequest(request, stream = true)
        val call = httpClient.newCall(httpRequest)
        // Reads can block after the response continuation has resumed. Cancel the socket
        // when the job starts cancelling so the read can exit and the job can complete.
        val cancelRegistration = currentCoroutineContext().job.invokeOnCompletion(onCancelling = true) { cause ->
            if (cause != null) call.cancel()
        }
        try {
            val response = call.awaitResponse("Stream canceled")
            response.useScrubbed(apiKey, call) { resp ->
                if (!resp.isSuccessful) throw mapHttpError(resp)
                val source = resp.body.source()
                var dataBuffer: StringBuilder? = null
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = readLineOrTranslateCancellation(source, call) ?: break
                    when {
                        line.isEmpty() -> {
                            dataBuffer?.let { buf -> handleStreamEvent(buf.toString())?.let { emit(it) } }
                            dataBuffer = null
                        }
                        line.startsWith("data:") -> {
                            val payload = line.removePrefix("data:").trimStart()
                            val buf = dataBuffer ?: StringBuilder().also { dataBuffer = it }
                            if (buf.isNotEmpty()) buf.append('\n')
                            buf.append(payload)
                        }
                        // event:, id:, retry:, or a ':' comment line -- everything this
                        // client acts on is inside data:, dispatched by its own "type".
                        else -> Unit
                    }
                }
                // A stream that ends without a trailing blank line would otherwise
                // silently drop its last event.
                dataBuffer?.let { buf -> handleStreamEvent(buf.toString())?.let { emit(it) } }
            }
        } finally {
            cancelRegistration.dispose()
            call.cancel()
        }
    }.flowOn(Dispatchers.IO)

    /** Parses one assembled SSE `data:` payload, returning a delta to emit or null for an event this client ignores. */
    private fun handleStreamEvent(data: String): LlmDelta? {
        val event = decodeOrThrow<StreamEventBody>(data)
        if (event.type == "error") {
            throw mapErrorType(
                type = event.error?.type,
                message = event.error?.message ?: "unknown streaming error",
                retryAfterSeconds = null,
            )
        }
        if (event.type == "content_block_delta" && event.delta?.type == "text_delta") {
            return LlmDelta(textDelta = event.delta.text.orEmpty())
        }
        return null // message_start / content_block_start / content_block_stop / message_delta / message_stop / ping
    }

    private fun buildHttpRequest(request: LlmRequest, stream: Boolean): Request {
        val system = request.messages
            .filter { it.role == Role.SYSTEM }
            .joinToString("\n\n") { it.content }
            .ifBlank { null }

        val turns = request.messages
            .filter { it.role != Role.SYSTEM }
            .map { MessageParam(role = it.role.toWireRole(), content = it.content) }

        val body = MessagesRequestBody(
            model = model,
            maxTokens = request.maxOutputTokens ?: defaultMaxOutputTokens,
            system = system,
            messages = turns,
            stream = stream,
        )
        // request.temperature is intentionally never forwarded: Claude's current
        // generation (Opus 5, Sonnet 5 -- everything this class talks to) rejects
        // `temperature`/`top_p`/`top_k` outright with a 400. LlmRequest exposes the
        // field for TextGenerator implementations that can use it; silently dropping
        // it here is better than making every caller who sets it start failing.
        val requestJson = json.encodeToString(body)

        val builder = Request.Builder()
            .url("$baseUrl/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", ANTHROPIC_VERSION)
            .post(requestJson.toRequestBody(JSON_MEDIA_TYPE))
        if (stream) builder.header("Accept", "text/event-stream")
        return builder.build()
    }

    private fun mapHttpError(response: Response): LlmCloudException {
        val bodyText = try {
            response.body.string()
        } catch (e: IOException) {
            null
        }
        val parsedError = bodyText?.let {
            try {
                json.decodeFromString<ErrorResponseBody>(it)
            } catch (e: SerializationException) {
                null
            }
        }
        val detail = parsedError?.error?.message ?: bodyText?.take(500) ?: "no body"
        val retryAfterSeconds = response.header("retry-after")?.toLongOrNull()
        return mapErrorType(parsedError?.error?.type, detail, retryAfterSeconds, response.code)
    }

    private fun mapErrorType(
        type: String?,
        message: String,
        retryAfterSeconds: Long?,
        statusCode: Int? = null,
    ): LlmCloudException {
        val safeMessage = redactKey(message, apiKey)
        return mapErrorTypeWithSafeMessage(type, safeMessage, retryAfterSeconds, statusCode)
    }

    private fun mapErrorTypeWithSafeMessage(
        type: String?,
        message: String,
        retryAfterSeconds: Long?,
        statusCode: Int?,
    ): LlmCloudException = when (type) {
        "invalid_request_error" -> LlmCloudException.InvalidRequest(message)
        "authentication_error" -> LlmCloudException.AuthenticationFailed(message)
        "permission_error" -> LlmCloudException.AccessDenied(message)
        "not_found_error" -> LlmCloudException.ModelNotFound(model, message)
        "request_too_large" -> LlmCloudException.PayloadTooLarge(message)
        "rate_limit_error" -> LlmCloudException.RateLimited(retryAfterSeconds, message)
        "overloaded_error" -> LlmCloudException.Overloaded(message)
        "api_error" -> LlmCloudException.ServerError(statusCode ?: 500, message)
        else -> when (statusCode) {
            null -> LlmCloudException.ServerError(500, message) // a mid-stream error event carries no HTTP status
            400 -> LlmCloudException.InvalidRequest(message)
            401 -> LlmCloudException.AuthenticationFailed(message)
            403 -> LlmCloudException.AccessDenied(message)
            404 -> LlmCloudException.ModelNotFound(model, message)
            413 -> LlmCloudException.PayloadTooLarge(message)
            429 -> LlmCloudException.RateLimited(retryAfterSeconds, message)
            529 -> LlmCloudException.Overloaded(message)
            in 500..599 -> LlmCloudException.ServerError(statusCode, message)
            else -> LlmCloudException.Unknown(statusCode, message)
        }
    }

    private inline fun <reified T> decodeOrThrow(text: String): T = try {
        json.decodeFromString<T>(text)
    } catch (e: SerializationException) {
        throw LlmCloudException.MalformedResponse(redactKey(e.message ?: "invalid JSON", apiKey))
    } catch (e: IllegalArgumentException) {
        throw LlmCloudException.MalformedResponse(redactKey(e.message ?: "invalid JSON", apiKey))
    }
}

/** Keep close failures inside the same key-safe transport boundary as body reads. */
private suspend fun <T> Response.useScrubbed(key: String, call: Call? = null, block: suspend (Response) -> T): T {
    var failure: Throwable? = null
    try {
        return block(this)
    } catch (e: Throwable) {
        failure = e
        throw e
    } finally {
        try {
            close()
        } catch (e: Exception) {
            if (failure != null) {
                failure.addSuppressed(safeTransportCause(e, key))
            } else {
                currentCoroutineContext().ensureActive()
                if (e is CancellationException) throw CancellationException("Request canceled", safeTransportCause(e, key))
                if (call?.isCanceled() == true) throw CancellationException("Stream canceled", safeTransportCause(e, key))
                throw LlmCloudException.NetworkFailure(e, key)
            }
        }
    }
}

private fun Role.toWireRole(): String = when (this) {
    Role.USER -> "user"
    Role.ASSISTANT -> "assistant"
    Role.SYSTEM -> error("system messages are extracted separately and never sent as a turn")
}

/** Enqueues this call under current consent and cancels it if the coroutine stops awaiting headers. */
internal suspend fun Call.awaitResponse(cancellationMessage: String = "Request canceled"): Response =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        val callback = object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isCancelled) return
                val key = call.request().header("x-api-key").orEmpty()
                continuation.resumeWithException(
                    if (call.isCanceled()) CancellationException(cancellationMessage, safeTransportCause(e, key))
                    else LlmCloudException.NetworkFailure(e, key),
                )
            }

            override fun onResponse(call: Call, response: Response) {
                // onCancellation covers the race where the coroutine is cancelled
                // between the callback firing and this resume being observed --
                // without it the response (and its socket) would leak.
                continuation.resume(response) { _, resp, _ -> runCatching { resp.close() } }
            }
        }
        CloudRequestConsent.dispatch(continuation.context) { enqueue(callback) }
    }

/** Reads a streaming line and translates failure from a cancelled socket into cancellation. */
internal fun readLineOrTranslateCancellation(source: BufferedSource, call: Call): String? = try {
    source.readUtf8Line()
} catch (e: IOException) {
    if (call.isCanceled()) throw CancellationException("Stream canceled", safeTransportCause(e, call.request().header("x-api-key").orEmpty())) else throw LlmCloudException.NetworkFailure(e, call.request().header("x-api-key").orEmpty())
}
