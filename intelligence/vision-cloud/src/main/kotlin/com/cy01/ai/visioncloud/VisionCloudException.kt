package com.cy01.ai.visioncloud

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
 * Everything that can go wrong calling the Anthropic Messages API's vision capability.
 *
 * Same shape as `ai:llm-cloud`'s `LlmCloudException` -- a closed, named hierarchy so
 * a caller never has to catch an exception from an arbitrary point -- plus
 * [ResidencyRefused], which has no HTTP-error equivalent: it is raised entirely
 * client-side, before any request is built, whenever an [com.cy01.model.ImageRef]'s
 * provenance says it must never leave the device.
 */
sealed class VisionCloudException(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /**
     * The image's provenance resolved to [com.cy01.model.Residency.ON_DEVICE_ONLY].
     *
     * Raised by [AnthropicImageUnderstanding.describe] before it does anything else --
     * no request is built, no connection opened, no bytes leave the process. See that
     * class's doc for why the check reads the derived `residency` property rather
     * than re-deriving a policy from the capture origin.
     */
    class ResidencyRefused(detail: String) :
        VisionCloudException("Refused to send image to the Anthropic API: $detail")

    /** HTTP 400: the request itself was malformed, e.g. an unsupported image encoding. */
    class InvalidRequest(detail: String) :
        VisionCloudException("Anthropic API rejected the request: $detail")

    /** HTTP 401: the API key is missing, malformed, or revoked. */
    class AuthenticationFailed(detail: String) :
        VisionCloudException("Anthropic API rejected the API key: $detail")

    /** HTTP 403: the key is valid but lacks access to the requested model or feature. */
    class AccessDenied(detail: String) :
        VisionCloudException("Anthropic API denied access: $detail")

    /** HTTP 404: usually a typo'd or retired model id. */
    class ModelNotFound(val modelId: String, detail: String) :
        VisionCloudException("Model not found: $modelId ($detail)")

    /** HTTP 413: the image (or accumulated request) is too large. */
    class PayloadTooLarge(detail: String) :
        VisionCloudException("Request too large: $detail")

    /**
     * HTTP 429. [retryAfterSeconds] carries the `retry-after` header when the server
     * sent one, so a caller can back off precisely instead of guessing.
     */
    class RateLimited(val retryAfterSeconds: Long?, detail: String) :
        VisionCloudException("Rate limited by the Anthropic API: $detail")

    /** HTTP 529: the API is temporarily over capacity. Safe to retry with backoff. */
    class Overloaded(detail: String) :
        VisionCloudException("Anthropic API is temporarily overloaded: $detail")

    /** HTTP 500, or another 5xx not otherwise recognised. Safe to retry with backoff. */
    class ServerError(val statusCode: Int, detail: String) :
        VisionCloudException("Anthropic API server error ($statusCode): $detail")

    /** The response was not the JSON shape this client expects. */
    class MalformedResponse(detail: String, cause: Throwable? = null) :
        VisionCloudException("Could not parse Anthropic API response: $detail", cause)

    /** The request never got a response: DNS failure, refused connection, read timeout, reset socket, etc. */
    class NetworkFailure private constructor(safe: IOException) :
        VisionCloudException("Network failure calling the Anthropic API: ${safe.message}", safe) {
        constructor(cause: IOException, key: String) : this(safeTransportCause(cause, key))
        constructor(cause: Throwable, key: String) : this(safeTransportCause(cause, key).let {
            if (it is IOException) it else IOException(it.message, it)
        })
    }

    /** Any non-2xx status this client does not otherwise recognise. */
    class Unknown(val statusCode: Int, detail: String) :
        VisionCloudException("Unexpected Anthropic API error ($statusCode): $detail")
}
