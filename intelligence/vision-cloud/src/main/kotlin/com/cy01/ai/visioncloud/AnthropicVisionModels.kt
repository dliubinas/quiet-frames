package com.cy01.ai.visioncloud

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire types for the Anthropic Messages API's vision capability (`POST /v1/messages`
 * with an `image` content block). Kept `internal` and narrow -- see the equivalent
 * file in `ai:llm-cloud` for why: this module only needs to send one image and one
 * prompt, and read the text back out, and every model is tolerant of unknown fields.
 */
@Serializable
internal data class MessagesRequestBody(
    val model: String,
    @SerialName("max_tokens") val maxTokens: Int,
    val messages: List<MessageParam>,
)

@Serializable
internal data class MessageParam(
    val role: String,
    val content: List<ContentBlock>,
)

/** Either an `image` block (`source` populated) or a `text` block (`text` populated). */
@Serializable
internal data class ContentBlock(
    val type: String,
    val source: ImageSource? = null,
    val text: String? = null,
)

/**
 * [type] carries **no default on purpose.** It used to default to `"base64"`, and
 * `kotlinx.serialization` omits any property equal to its default unless `encodeDefaults` is set -
 * which this module's `Json` does not set. So the field never reached the wire, and every live
 * call died on `messages.0.content.0.image.source.type: Field required` while the offline suite
 * stayed green, because the suite asserted three of the body's four fields and this was the
 * fourth. Requiring it at the call site makes omitting it a compile error instead of a runtime
 * rejection nobody sees until a real upload.
 */
@Serializable
internal data class ImageSource(
    val type: String,
    @SerialName("media_type") val mediaType: String,
    val data: String,
)

@Serializable
internal data class MessagesResponseBody(
    val model: String? = null,
    val content: List<ResponseContentBlock> = emptyList(),
    val usage: UsageBody? = null,
)

@Serializable
internal data class ResponseContentBlock(
    val type: String,
    val text: String? = null,
)

@Serializable
internal data class UsageBody(
    @SerialName("input_tokens") val inputTokens: Int? = null,
    @SerialName("output_tokens") val outputTokens: Int? = null,
) {
    /** Null when the API reported no usage at all, rather than a misleading zero. */
    fun totalTokens(): Int? {
        if (inputTokens == null && outputTokens == null) return null
        return (inputTokens ?: 0) + (outputTokens ?: 0)
    }
}

/** The `{"type":"error","error":{...}}` envelope Anthropic sends on every non-2xx response. */
@Serializable
internal data class ErrorResponseBody(
    val type: String? = null,
    val error: ErrorDetailBody? = null,
)

@Serializable
internal data class ErrorDetailBody(
    val type: String? = null,
    val message: String? = null,
)
