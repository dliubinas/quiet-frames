package com.cy01.ai.openaicompat

/**
 * Everything that can go wrong calling an OpenAI-compatible Chat Completions endpoint.
 *
 * The same categories as `ai:llm-cloud`'s `LlmCloudException`, so a caller that already handles
 * one handles the other the same way, plus three this API family has and Anthropic's doesn't:
 * [InsufficientCredits] (OpenRouter's 402, OpenAI's quota 429s), [NoEligibleProvider]
 * (OpenRouter's 503 when routing preferences exclude every endpoint), and [ResidencyRefused],
 * raised client-side exactly as `VisionCloudException.ResidencyRefused` is.
 *
 * Every `detail` has passed through the key redaction in [OpenAiCompatHttp] before it gets here.
 * A vendor's error body can echo the rejected key (OpenAI's 401 message has historically quoted a
 * masked form of it; that is recalled behaviour, not something the current docs show), and a
 * message is exactly the kind of string that ends up in a log or on screen.
 */
sealed class OpenAiCompatException(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** The image's provenance resolved to [com.cy01.model.Residency.ON_DEVICE_ONLY]; nothing was sent. */
    class ResidencyRefused(vendor: String, detail: String) :
        OpenAiCompatException("Refused to send image to the $vendor API: $detail")

    /** HTTP 400: the request itself was malformed, e.g. an invalid parameter or image. */
    class InvalidRequest(vendor: String, detail: String) :
        OpenAiCompatException("$vendor API rejected the request: $detail")

    /** HTTP 401: the API key is missing, malformed, or revoked. */
    class AuthenticationFailed(vendor: String, detail: String) :
        OpenAiCompatException("$vendor API rejected the API key: $detail")

    /**
     * HTTP 402 (OpenRouter), or a 429 whose code says the account is out of credit or over a
     * spend limit (OpenAI). Unlike [RateLimited], retrying does not help.
     */
    class InsufficientCredits(vendor: String, detail: String) :
        OpenAiCompatException("$vendor account has insufficient credit: $detail")

    /** HTTP 403: the key is valid but lacks access, or the input was blocked by moderation. */
    class AccessDenied(vendor: String, detail: String) :
        OpenAiCompatException("$vendor API denied access: $detail")

    /** HTTP 404: usually a typo'd or retired model id, or no endpoint left after routing filters. */
    class ModelNotFound(val modelId: String, detail: String) :
        OpenAiCompatException("Model not found: $modelId ($detail)")

    /** HTTP 413: the request body is too large. */
    class PayloadTooLarge(vendor: String, detail: String) :
        OpenAiCompatException("$vendor request too large: $detail")

    /** HTTP 429 for pacing. [retryAfterSeconds] carries `Retry-After` when the server sent it. */
    class RateLimited(val retryAfterSeconds: Long?, vendor: String, detail: String) :
        OpenAiCompatException("Rate limited by the $vendor API: $detail")

    /** OpenAI's 503 `server_is_overloaded`, or a 529. Safe to retry with backoff. */
    class Overloaded(vendor: String, detail: String) :
        OpenAiCompatException("$vendor API is temporarily overloaded: $detail")

    /**
     * OpenRouter's 503: no upstream endpoint meets the request's routing requirements. With the
     * default [OpenRouterDataPolicy.DENY_DATA_COLLECTION] this is what a model served only by
     * data-collecting endpoints produces.
     */
    class NoEligibleProvider(detail: String) :
        OpenAiCompatException("OpenRouter has no provider for this model that meets the privacy routing requirements: $detail")

    /** HTTP 500, or another 5xx not otherwise recognised, or a mid-stream error. */
    class ServerError(val statusCode: Int, vendor: String, detail: String) :
        OpenAiCompatException("$vendor API server error ($statusCode): $detail")

    /** The response, or one SSE `data:` payload, was not the JSON shape this client expects. */
    class MalformedResponse(vendor: String, detail: String, cause: Throwable? = null) :
        OpenAiCompatException("Could not parse $vendor API response: $detail", cause)

    /** The request never got a response: DNS failure, refused connection, read timeout, reset socket. */
    class NetworkFailure(vendor: String, detail: String, cause: Throwable) :
        OpenAiCompatException("Network failure calling the $vendor API: $detail", cause)

    /** Any non-2xx status this client does not otherwise recognise. */
    class Unknown(val statusCode: Int, vendor: String, detail: String) :
        OpenAiCompatException("Unexpected $vendor API error ($statusCode): $detail")
}
