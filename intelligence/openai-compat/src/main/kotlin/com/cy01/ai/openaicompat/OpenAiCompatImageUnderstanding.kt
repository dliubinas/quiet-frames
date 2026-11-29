package com.cy01.ai.openaicompat

import com.cy01.ai.AiProvenance
import com.cy01.ai.ImageUnderstanding
import com.cy01.ai.VisionResponse
import com.cy01.model.ImageRef
import com.cy01.model.Residency
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.Base64

/** The image types both vendors document for `image_url` input. */
private val SUPPORTED_IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")

/**
 * [ImageUnderstanding] over an OpenAI-compatible Chat Completions endpoint.
 *
 * The residency rule from [ImageUnderstanding] is enforced first, exactly as
 * `AnthropicImageUnderstanding` enforces it: an image whose provenance resolves to
 * [Residency.ON_DEVICE_ONLY] is refused before a request is built or a connection opened. It
 * reads the derived [com.cy01.model.Provenance.residency] rather than the capture origin, so this
 * class holds no copy of the policy.
 *
 * The image travels as a base64 `data:` URL in an `image_url` content part, after the text
 * prompt (OpenRouter recommends text first). The MIME type goes into that URL, so anything other
 * than the four documented image types is refused locally too, rather than spliced into it.
 *
 * @param apiKey Passed in on every construction and redacted from every exception message.
 * @param model A vision-capable model id.
 * @param endpoint Which vendor, and that vendor's options.
 * @param httpClient Defaults to [defaultOpenAiCompatHttpClient]; injected for MockWebServer.
 * @param defaultMaxOutputTokens A caption is short; 1024 matches the Anthropic vision client.
 */
class OpenAiCompatImageUnderstanding(
    apiKey: String,
    private val model: String,
    endpoint: OpenAiCompatEndpoint,
    httpClient: OkHttpClient = defaultOpenAiCompatHttpClient(),
    private val defaultMaxOutputTokens: Int = 1024,
) : ImageUnderstanding {

    private val http = OpenAiCompatHttp(apiKey, model, endpoint, httpClient)

    /** The vendor and options this instance talks to. */
    val endpoint: OpenAiCompatEndpoint get() = http.endpoint

    override suspend fun describe(image: ImageRef, prompt: String): VisionResponse {
        if (image.provenance.residency == Residency.ON_DEVICE_ONLY) {
            throw OpenAiCompatException.ResidencyRefused(
                http.vendor,
                "image provenance is ${image.provenance.residency}; refusing to send it to a cloud provider",
            )
        }
        if (image.mimeType !in SUPPORTED_IMAGE_TYPES) {
            throw OpenAiCompatException.InvalidRequest(http.vendor, "unsupported image type ${image.mimeType}")
        }

        val messages = buildJsonArray {
            addJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    addJsonObject {
                        put("type", "text")
                        put("text", prompt)
                    }
                    addJsonObject {
                        put("type", "image_url")
                        putJsonObject("image_url") {
                            put("url", "data:${image.mimeType};base64,${Base64.getEncoder().encodeToString(image.bytes)}")
                        }
                    }
                }
            }
        }
        val httpRequest = http.httpRequest(http.body(defaultMaxOutputTokens, messages, stream = false), stream = false)

        val startedAtNanos = System.nanoTime()
        val response = http.executeAsync(http.newCall(httpRequest))
        val latencyMs = (System.nanoTime() - startedAtNanos) / 1_000_000
        return http.useScrubbed(response) { resp ->
            if (!resp.isSuccessful) throw http.mapHttpError(resp)
            val bodyText = try {
                resp.body.string()
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw http.networkFailure(e)
            }
            val parsed = http.parseCompletion(bodyText)
            val message = parsed.choices.firstOrNull()?.message
            VisionResponse(
                description = message?.content ?: message?.refusal.orEmpty(),
                provenance = AiProvenance(
                    providerId = http.endpoint.preset.providerId,
                    modelId = parsed.model ?: model,
                    latencyMs = latencyMs,
                    residency = Residency.CLOUD_ALLOWED,
                    tokenCount = parsed.usage?.total(),
                ),
            )
        }
    }
}
