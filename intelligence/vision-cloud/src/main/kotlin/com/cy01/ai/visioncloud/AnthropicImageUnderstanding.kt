package com.cy01.ai.visioncloud

import com.cy01.ai.CloudRequestConsent
import com.cy01.ai.AiProvenance
import com.cy01.ai.ImageUnderstanding
import com.cy01.ai.VisionResponse
import com.cy01.model.ImageRef
import com.cy01.model.Residency
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import java.io.IOException
import java.util.Base64
import kotlin.coroutines.resumeWithException

/** Identifies this provider in every [AiProvenance] it produces. */
private const val PROVIDER_ID = "anthropic"

/** Anthropic Messages API version this client speaks. Bumping it is a breaking-change decision, not a config knob. */
private const val ANTHROPIC_VERSION = "2023-06-01"

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/** Named model ids for [AnthropicImageUnderstanding]'s `model` constructor parameter. */
object AnthropicVisionModel {
    /** Documented model ID; callers can select another available vision model explicitly. */
    const val SONNET_4_6 = "claude-sonnet-4-6"
}

/**
 * [ImageUnderstanding] backed by the Anthropic Messages API's vision capability.
 *
 * See [ImageUnderstanding]'s own doc for the residency rule enforced here: any
 * [ImageRef] whose provenance resolves to [Residency.ON_DEVICE_ONLY] is refused
 * before this class does anything else -- no request is built, no connection
 * opened, no bytes leave the process. The check reads
 * [com.cy01.model.Provenance.residency] (the derived property) rather than
 * switching on the raw capture origin itself, so it stays correct automatically if
 * that origin-to-residency mapping is ever revisited -- this class has exactly one
 * rule to get right, and no independent copy of the policy to keep in sync with
 * `core:model`.
 *
 * Image bytes are base64-encoded with [java.util.Base64] rather than
 * `android.util.Base64` -- a deliberate choice, not an oversight, since an Android
 * dependency here would break this module's ability to run against MockWebServer
 * in a plain JVM test.
 *
 * @param apiKey Passed in by the caller on every construction. Never read from an
 *   environment variable, a properties file, or `gradle.properties` -- this module
 *   has no opinion on where the key lives at rest; that is `:data:settings`' job.
 * @param model Defaults to [AnthropicVisionModel.SONNET_4_6]; configurable for the
 *   same reason as `ai:llm-cloud`'s `AnthropicTextGenerator.model`.
 * @param httpClient Injected so tests can point it at MockWebServer with no real
 *   network access; production callers can share one client across providers.
 *   The default never retries on a connection failure: every request is billed, and
 *   OkHttp's default client silently resends one whose reused connection dropped,
 *   so one narration could become two paid requests. A caller passing its
 *   own client takes that choice back.
 * @param baseUrl Injected for the same reason as [httpClient]. Defaults to the real API.
 * @param defaultMaxOutputTokens A vision description is a short caption, not a
 *   document -- 1024 tokens bounds worst-case latency generously above what a
 *   caption ever needs.
 */
class AnthropicImageUnderstanding(
    private val apiKey: String,
    private val model: String = AnthropicVisionModel.SONNET_4_6,
    private val httpClient: OkHttpClient = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
    baseUrl: String = "https://api.anthropic.com",
    private val defaultMaxOutputTokens: Int = 1024,
) : ImageUnderstanding {

    private val baseUrl = baseUrl.trimEnd('/')

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    override suspend fun describe(image: ImageRef, prompt: String): VisionResponse {
        if (image.provenance.residency == Residency.ON_DEVICE_ONLY) {
            throw VisionCloudException.ResidencyRefused(
                "image provenance is ${image.provenance.residency}; refusing to send it to a cloud provider",
            )
        }

        val httpRequest = buildHttpRequest(image, prompt)
        val startedAtNanos = System.nanoTime()
        val response = httpClient.executeAsync(httpRequest)
        val latencyMs = (System.nanoTime() - startedAtNanos) / 1_000_000
        return response.useScrubbed(apiKey) { resp ->
            if (!resp.isSuccessful) throw mapHttpError(resp)
            val bodyText = try {
                resp.body.string()
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw VisionCloudException.NetworkFailure(e, apiKey)
            }
            val parsed = decodeOrThrow<MessagesResponseBody>(bodyText)
            val text = parsed.content.firstOrNull { it.type == "text" }?.text.orEmpty()
            VisionResponse(
                description = text,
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

    private fun buildHttpRequest(image: ImageRef, prompt: String): Request {
        val content = listOf(
            ContentBlock(
                type = "image",
                source = ImageSource(
                    type = "base64",
                    mediaType = image.mimeType,
                    data = Base64.getEncoder().encodeToString(image.bytes),
                ),
            ),
            ContentBlock(type = "text", text = prompt),
        )
        val body = MessagesRequestBody(
            model = model,
            maxTokens = defaultMaxOutputTokens,
            messages = listOf(MessageParam(role = "user", content = content)),
        )
        val requestJson = json.encodeToString(body)

        return Request.Builder()
            .url("$baseUrl/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", ANTHROPIC_VERSION)
            .post(requestJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    private fun mapHttpError(response: Response): VisionCloudException {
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
        val detail = redactKey(parsedError?.error?.message ?: bodyText?.take(500) ?: "no body", apiKey)
        val retryAfterSeconds = response.header("retry-after")?.toLongOrNull()
        return mapErrorType(parsedError?.error?.type, detail, retryAfterSeconds, response.code)
    }

    private fun mapErrorType(
        type: String?,
        message: String,
        retryAfterSeconds: Long?,
        statusCode: Int,
    ): VisionCloudException = when (type) {
        "invalid_request_error" -> VisionCloudException.InvalidRequest(message)
        "authentication_error" -> VisionCloudException.AuthenticationFailed(message)
        "permission_error" -> VisionCloudException.AccessDenied(message)
        "not_found_error" -> VisionCloudException.ModelNotFound(model, message)
        "request_too_large" -> VisionCloudException.PayloadTooLarge(message)
        "rate_limit_error" -> VisionCloudException.RateLimited(retryAfterSeconds, message)
        "overloaded_error" -> VisionCloudException.Overloaded(message)
        "api_error" -> VisionCloudException.ServerError(statusCode, message)
        else -> when (statusCode) {
            400 -> VisionCloudException.InvalidRequest(message)
            401 -> VisionCloudException.AuthenticationFailed(message)
            403 -> VisionCloudException.AccessDenied(message)
            404 -> VisionCloudException.ModelNotFound(model, message)
            413 -> VisionCloudException.PayloadTooLarge(message)
            429 -> VisionCloudException.RateLimited(retryAfterSeconds, message)
            529 -> VisionCloudException.Overloaded(message)
            in 500..599 -> VisionCloudException.ServerError(statusCode, message)
            else -> VisionCloudException.Unknown(statusCode, message)
        }
    }

    private inline fun <reified T> decodeOrThrow(text: String): T = try {
        json.decodeFromString<T>(text)
    } catch (e: SerializationException) {
        throw VisionCloudException.MalformedResponse(redactKey(e.message ?: "invalid JSON", apiKey))
    } catch (e: IllegalArgumentException) {
        throw VisionCloudException.MalformedResponse(redactKey(e.message ?: "invalid JSON", apiKey))
    }
}

/** Keep close failures inside the same key-safe transport boundary as body reads. */
private suspend fun <T> Response.useScrubbed(key: String, block: suspend (Response) -> T): T {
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
                throw VisionCloudException.NetworkFailure(e, key)
            }
        }
    }
}

/** Suspends until [request] completes, cancelling the underlying OkHttp call if the coroutine is. */
private suspend fun OkHttpClient.executeAsync(request: Request): Response =
    suspendCancellableCoroutine { continuation ->
        val call = newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        val callback = object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isCancelled) return
                continuation.resumeWithException(
                    if (call.isCanceled()) CancellationException("Request canceled", safeTransportCause(e, request.header("x-api-key").orEmpty())) else VisionCloudException.NetworkFailure(e, request.header("x-api-key").orEmpty()),
                )
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, resp, _ -> runCatching { resp.close() } }
            }
        }
        CloudRequestConsent.dispatch(continuation.context) { call.enqueue(callback) }
    }
