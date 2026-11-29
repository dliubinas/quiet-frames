package com.cy01.ai.llmcloud

import java.io.IOException
import java.util.IdentityHashMap

internal fun redactKey(text: String, key: String): String =
    if (key.isEmpty()) text else text.replace(key, "[redacted]")

internal fun safeTransportCause(original: IOException, key: String): IOException =
    safeTransportCause(original as Throwable, key) as IOException

internal fun safeTransportCause(original: Throwable, key: String): Throwable {
    val copies = IdentityHashMap<Throwable, Throwable>()
    fun copy(source: Throwable): Throwable {
        copies[source]?.let { return it }
        val message = redactKey(source.message.orEmpty(), key)
        val safe = runCatching { source.javaClass.getConstructor(String::class.java).newInstance(message) }
            .getOrElse { IOException("${source.javaClass.name}: $message") }
        copies[source] = safe
        safe.stackTrace = source.stackTrace
        source.cause?.let { safe.initCause(copy(it)) }
        source.suppressed.forEach { safe.addSuppressed(copy(it)) }
        return safe
    }
    return copy(original)
}

/**
 * Everything that can go wrong calling the Anthropic Messages API.
 *
 * Mirrors the pattern already used by `ai:tts`'s `TtsFailure` and
 * `ai:asr-ondevice`'s `AsrException`: a closed, named hierarchy thrown from
 * [AnthropicTextGenerator.complete] and from within the [kotlinx.coroutines.flow.Flow]
 * returned by [AnthropicTextGenerator.stream], so a caller never has to catch an
 * exception -- a raw [java.io.IOException], a bare
 * [kotlinx.serialization.SerializationException] -- from an arbitrary point. A
 * wearable assistant will routinely hit [RateLimited] and [Overloaded] under
 * completely normal use (a burst of requests, a spike in shared traffic), so those
 * two carry the detail a caller needs to decide whether and when to retry, rather
 * than just "it failed".
 */
sealed class LlmCloudException(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** HTTP 400: the request itself was malformed, e.g. an invalid parameter. */
    class InvalidRequest(detail: String) :
        LlmCloudException("Anthropic API rejected the request: $detail")

    /** HTTP 401: the API key is missing, malformed, or revoked. */
    class AuthenticationFailed(detail: String) :
        LlmCloudException("Anthropic API rejected the API key: $detail")

    /** HTTP 403: the key is valid but lacks access to the requested model or feature. */
    class AccessDenied(detail: String) :
        LlmCloudException("Anthropic API denied access: $detail")

    /** HTTP 404: usually a typo'd or retired model id. */
    class ModelNotFound(val modelId: String, detail: String) :
        LlmCloudException("Model not found: $modelId ($detail)")

    /** HTTP 413: the request body -- usually accumulated conversation history -- is too large. */
    class PayloadTooLarge(detail: String) :
        LlmCloudException("Request too large: $detail")

    /**
     * HTTP 429, or an `overloaded_error`-shaped `event: error` mid-stream.
     * [retryAfterSeconds] carries the `retry-after` header when the server sent one,
     * so a caller can back off precisely instead of guessing.
     */
    class RateLimited(val retryAfterSeconds: Long?, detail: String) :
        LlmCloudException("Rate limited by the Anthropic API: $detail")

    /** HTTP 529: the API is temporarily over capacity. Safe to retry with backoff. */
    class Overloaded(detail: String) :
        LlmCloudException("Anthropic API is temporarily overloaded: $detail")

    /** HTTP 500, or another 5xx not otherwise recognised. Safe to retry with backoff. */
    class ServerError(val statusCode: Int, detail: String) :
        LlmCloudException("Anthropic API server error ($statusCode): $detail")

    /**
     * The response -- or one assembled SSE `data:` payload -- was not the JSON shape
     * this client expects. Covers both a non-2xx body that failed to parse as the
     * documented error envelope and a 2xx body that failed to parse at all.
     */
    class MalformedResponse(detail: String, cause: Throwable? = null) :
        LlmCloudException("Could not parse Anthropic API response: $detail", cause)

    /** The request never got a response: DNS failure, refused connection, read timeout, reset socket, etc. */
    class NetworkFailure private constructor(safe: IOException) :
        LlmCloudException("Network failure calling the Anthropic API: ${safe.message}", safe) {
        constructor(cause: IOException, key: String) : this(safeTransportCause(cause, key))
        constructor(cause: Throwable, key: String) : this(safeTransportCause(cause, key).let {
            if (it is IOException) it else IOException(it.message, it)
        })
    }

    /** Any non-2xx status, or streamed error type, this client does not otherwise recognise. */
    class Unknown(val statusCode: Int, detail: String) :
        LlmCloudException("Unexpected Anthropic API error ($statusCode): $detail")
}
