package com.cy01.ai.openaicompat

import com.cy01.ai.CloudRequestConsent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException
import java.util.IdentityHashMap
import kotlin.coroutines.resumeWithException

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/** OpenAI error codes that mean "out of credit or over a spend limit", per its error-codes guide. */
private val CREDIT_CODES = setOf(
    "insufficient_quota",
    "credit_balance_exhausted",
    "organization_spend_limit_exceeded",
    "organization_usage_limit_exceeded",
    "project_spend_limit_exceeded",
)

/** Anything shaped like an OpenAI (`sk-...`) or OpenRouter (`sk-or-v1-...`) key, masked or not. */
private val KEY_SHAPED = Regex("""sk-[A-Za-z0-9_\-*.]{4,}""")

/**
 * The HTTP half both [OpenAiCompatTextGenerator] and [OpenAiCompatImageUnderstanding] share:
 * request headers and preset-specific body fields, error mapping, key redaction, and the
 * OkHttp-to-coroutine plumbing. Internal, so the public surface stays the two interfaces.
 */
internal class OpenAiCompatHttp(
    private val apiKey: String,
    private val model: String,
    val endpoint: OpenAiCompatEndpoint,
    private val httpClient: OkHttpClient,
) {
    val vendor = endpoint.preset.displayName

    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /**
     * The fields every request carries: the model, the output cap under the name each vendor
     * documents, and the preset's own privacy fields.
     *
     * - OpenAI: `max_completion_tokens` (its reference marks `max_tokens` deprecated and
     *   incompatible with reasoning models), and `store: false`, so the completion is never kept
     *   for OpenAI's distillation or evals products whatever the account default.
     * - OpenRouter: `max_tokens` (the name in its request schema), and the `provider` routing
     *   object from [OpenAiCompatEndpoint.dataPolicy].
     */
    fun JsonObjectBuilder.putCommonFields(maxOutputTokens: Int) {
        put("model", model)
        when (endpoint.preset) {
            OpenAiCompatPreset.OPENAI -> {
                put("max_completion_tokens", maxOutputTokens)
                put("store", false)
            }
            OpenAiCompatPreset.OPENROUTER -> {
                put("max_tokens", maxOutputTokens)
                when (endpoint.dataPolicy) {
                    OpenRouterDataPolicy.DENY_DATA_COLLECTION -> putJsonObject("provider") {
                        put("data_collection", "deny")
                    }
                    OpenRouterDataPolicy.DENY_DATA_COLLECTION_ZERO_RETENTION -> putJsonObject("provider") {
                        put("data_collection", "deny")
                        put("zdr", true)
                    }
                    OpenRouterDataPolicy.ACCOUNT_SETTINGS, null -> Unit
                }
            }
        }
    }

    fun body(maxOutputTokens: Int, messages: JsonArray, stream: Boolean): JsonObject = buildJsonObject {
        putCommonFields(maxOutputTokens)
        put("messages", messages)
        if (stream) put("stream", true)
    }

    fun httpRequest(body: JsonObject, stream: Boolean): Request {
        val builder = Request.Builder()
            .url("${endpoint.baseUrl}/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .post(json.encodeToString(JsonObject.serializer(), body).toRequestBody(JSON_MEDIA_TYPE))
        endpoint.attribution?.let { attribution ->
            builder.header("HTTP-Referer", attribution.referer)
            attribution.title?.let { builder.header("X-OpenRouter-Title", it) }
        }
        if (stream) builder.header("Accept", "text/event-stream")
        return builder.build()
    }

    /**
     * Parses a 2xx body. OpenRouter can report a failure inside a 200 (a top-level or per-choice
     * `error`), so a success status alone isn't taken as success.
     */
    fun parseCompletion(bodyText: String): ChatCompletionBody {
        val parsed = decodeOrThrow<ChatCompletionBody>(bodyText)
        val error = parsed.error ?: parsed.choices.firstNotNullOfOrNull { it.error }
        if (error != null) throw mapError(error, statusCode = null, retryAfterSeconds = null)
        return parsed
    }

    fun mapHttpError(response: Response): OpenAiCompatException {
        val bodyText = try {
            response.body.string()
        } catch (e: IOException) {
            null
        }
        val parsed = bodyText?.let {
            try {
                json.decodeFromString<ErrorEnvelope>(it).error
            } catch (e: SerializationException) {
                null
            } catch (e: IllegalArgumentException) {
                null
            }
        }
        val error = parsed ?: ErrorDetailBody()
        val retryAfterSeconds = response.header("retry-after")?.toLongOrNull()
        return mapError(error.copy(message = error.message ?: bodyText?.take(500)), response.code, retryAfterSeconds)
    }

    /**
     * Maps by HTTP status first, refined by OpenAI's `code`/`type` where they change what a caller
     * should do. [statusCode] is null for an error carried inside a 200; OpenRouter then puts the
     * status in the numeric `code`, and a string `code` (mid-stream) falls through to [ServerError].
     */
    fun mapError(error: ErrorDetailBody, statusCode: Int?, retryAfterSeconds: Long?): OpenAiCompatException {
        val detail = redact(error.message ?: "no body")
        val code = (error.code as? JsonPrimitive)?.let { if (it.isString) it.content else null }
        val status = statusCode ?: (error.code as? JsonPrimitive)?.intOrNull
        val outOfCredit = error.type in CREDIT_CODES || code in CREDIT_CODES
        return when (status) {
            400 -> OpenAiCompatException.InvalidRequest(vendor, detail)
            401 -> OpenAiCompatException.AuthenticationFailed(vendor, detail)
            402 -> OpenAiCompatException.InsufficientCredits(vendor, detail)
            403 -> OpenAiCompatException.AccessDenied(vendor, detail)
            404 -> OpenAiCompatException.ModelNotFound(model, detail)
            413 -> OpenAiCompatException.PayloadTooLarge(vendor, detail)
            429 -> if (outOfCredit) {
                OpenAiCompatException.InsufficientCredits(vendor, detail)
            } else {
                OpenAiCompatException.RateLimited(retryAfterSeconds, vendor, detail)
            }
            503 -> if (endpoint.preset == OpenAiCompatPreset.OPENROUTER) {
                OpenAiCompatException.NoEligibleProvider(detail)
            } else {
                OpenAiCompatException.Overloaded(vendor, detail)
            }
            529 -> OpenAiCompatException.Overloaded(vendor, detail)
            null -> OpenAiCompatException.ServerError(500, vendor, detail)
            in 500..599 -> OpenAiCompatException.ServerError(status, vendor, detail)
            else -> OpenAiCompatException.Unknown(status, vendor, detail)
        }
    }

    /** Strips the configured key, and anything key-shaped, from text bound for an exception message. */
    fun redact(text: String): String {
        var out = text
        if (apiKey.isNotBlank()) out = out.replace(apiKey, "[redacted]")
        return KEY_SHAPED.replace(out, "[redacted]")
    }

    inline fun <reified T> decodeOrThrow(text: String): T = try {
        json.decodeFromString<T>(text)
    } catch (e: SerializationException) {
        throw OpenAiCompatException.MalformedResponse(vendor, redact(e.message ?: "invalid JSON"))
    } catch (e: IllegalArgumentException) {
        throw OpenAiCompatException.MalformedResponse(vendor, redact(e.message ?: "invalid JSON"))
    }

    fun networkFailure(e: Exception) =
        OpenAiCompatException.NetworkFailure(vendor, redact(e.message ?: e.javaClass.simpleName), sanitizedCause(e))

    /** Close without letting a raw transport cause escape or become a suppressed exception. */
    suspend fun <T> useScrubbed(response: Response, call: Call? = null, block: suspend (Response) -> T): T {
        var failure: Throwable? = null
        try {
            return block(response)
        } catch (e: Throwable) {
            failure = e
            throw e
        } finally {
            try {
                response.close()
            } catch (e: Exception) {
                if (failure != null) {
                    failure.addSuppressed(sanitizedCause(e))
                } else {
                    currentCoroutineContext().ensureActive()
                    if (e is CancellationException) throw CancellationException("Request canceled", sanitizedCause(e))
                    if (call?.isCanceled() == true) throw CancellationException("Stream canceled", sanitizedCause(e))
                    throw networkFailure(e)
                }
            }
        }
    }

    /** Copy cause and suppressed chains before exposing them to logs; never retain a raw key-bearing throwable. */
    private fun sanitizedCause(error: Throwable): Throwable {
        val copies = IdentityHashMap<Throwable, Throwable>()
        fun copy(source: Throwable): Throwable {
            copies[source]?.let { return it }
            val message = redact(source.message ?: source.javaClass.simpleName)
            val sanitized = runCatching {
                source.javaClass.getConstructor(String::class.java).newInstance(message)
            }.getOrElse { IOException("${source.javaClass.name}: $message") }
            copies[source] = sanitized
            sanitized.stackTrace = source.stackTrace
            source.cause?.let { sanitized.initCause(copy(it)) }
            source.suppressed.forEach { sanitized.addSuppressed(copy(it)) }
            return sanitized
        }
        return copy(error)
    }

    /** Enqueues [call] under current consent and cancels it if the coroutine stops awaiting headers. */
    suspend fun executeAsync(call: Call, cancellationMessage: String = "Request canceled"): Response =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            val callback = object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isCancelled) return
                    continuation.resumeWithException(
                        if (call.isCanceled()) CancellationException(cancellationMessage, sanitizedCause(e)) else networkFailure(e),
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    // onCancellation covers the race where the coroutine is cancelled between the
                    // callback firing and this resume being observed; without it the response
                    // (and its socket) would leak.
                    continuation.resume(response) { _, resp, _ -> runCatching { resp.close() } }
                }
            }
            CloudRequestConsent.dispatch(continuation.context) { call.enqueue(callback) }
        }

    fun newCall(request: Request): Call = httpClient.newCall(request)

    /** Reads a streaming line and translates failure from a cancelled socket into cancellation. */
    fun readLine(source: BufferedSource, call: Call): String? = try {
        source.readUtf8Line()
    } catch (e: IOException) {
        if (call.isCanceled()) throw CancellationException("Stream canceled", sanitizedCause(e)) else throw networkFailure(e)
    }
}
