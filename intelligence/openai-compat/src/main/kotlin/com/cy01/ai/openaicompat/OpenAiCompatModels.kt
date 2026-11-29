package com.cy01.ai.openaicompat

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Response-side wire types for Chat Completions, shared by OpenAI and OpenRouter.
 *
 * Only responses are modelled as classes. Requests are built with `buildJsonObject` in
 * [OpenAiCompatHttp], because a `@Serializable` request class drops any property equal to its
 * default unless `encodeDefaults` is set, which is how `ai:vision-cloud` once shipped every image
 * without its `source.type` while the offline suite stayed green. Building the JSON by hand puts
 * every field on the wire that the code names, and nothing else.
 *
 * Every field here is optional and decoding ignores unknown keys, so a field either vendor adds
 * later doesn't break parsing.
 */
@Serializable
internal data class ChatCompletionBody(
    /** The model that actually served the request. OpenRouter reports the routed model here. */
    val model: String? = null,
    val choices: List<ChoiceBody> = emptyList(),
    val usage: UsageBody? = null,
    /** OpenRouter puts an error here on a 200 response, and on a mid-stream chunk. */
    val error: ErrorDetailBody? = null,
)

@Serializable
internal data class ChoiceBody(
    /** Present on a non-streamed response. */
    val message: MessageBody? = null,
    /** Present on a streamed chunk. */
    val delta: MessageBody? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
    /** OpenRouter's per-choice error. */
    val error: ErrorDetailBody? = null,
)

@Serializable
internal data class MessageBody(
    val content: String? = null,
    /** OpenAI returns a refusal here, with `content` null, when the model declines. */
    val refusal: String? = null,
)

@Serializable
internal data class UsageBody(
    @SerialName("prompt_tokens") val promptTokens: Int? = null,
    @SerialName("completion_tokens") val completionTokens: Int? = null,
    @SerialName("total_tokens") val totalTokens: Int? = null,
) {
    /** Null when the API reported no usage at all, rather than a misleading zero. */
    fun total(): Int? {
        if (totalTokens != null) return totalTokens
        if (promptTokens == null && completionTokens == null) return null
        return (promptTokens ?: 0) + (completionTokens ?: 0)
    }
}

/** The `{"error": {...}}` envelope both vendors send on a non-2xx response. */
@Serializable
internal data class ErrorEnvelope(val error: ErrorDetailBody? = null)

/**
 * OpenAI sends `type` and a string `code`. OpenRouter sends a numeric `code` equal to the HTTP
 * status, or a string one on a mid-stream error; hence [JsonElement].
 */
@Serializable
internal data class ErrorDetailBody(
    val message: String? = null,
    val type: String? = null,
    val code: JsonElement? = null,
)
