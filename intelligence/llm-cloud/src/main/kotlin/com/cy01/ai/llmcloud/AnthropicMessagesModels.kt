package com.cy01.ai.llmcloud

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire types for the Anthropic Messages API (`POST /v1/messages`).
 *
 * Kept `internal` and deliberately narrower than the full API surface: this module
 * implements [com.cy01.ai.TextGenerator], which only needs a system prompt, a run
 * of user/assistant text turns, and the text back out. Every field is optional or
 * defaulted and [ignoreUnknownKeys][kotlinx.serialization.json.JsonBuilder.ignoreUnknownKeys]
 * is on wherever these are decoded, so a field Anthropic adds to the API tomorrow
 * doesn't break parsing today.
 */
@Serializable
internal data class MessagesRequestBody(
    val model: String,
    @SerialName("max_tokens") val maxTokens: Int,
    val system: String? = null,
    val messages: List<MessageParam>,
    val stream: Boolean = false,
)

@Serializable
internal data class MessageParam(
    val role: String,
    val content: String,
)

@Serializable
internal data class MessagesResponseBody(
    val model: String? = null,
    val content: List<ResponseContentBlock> = emptyList(),
    @SerialName("stop_reason") val stopReason: String? = null,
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

/**
 * One decoded SSE `data:` payload.
 *
 * Every streamed event type (`message_start`, `content_block_delta`, `message_delta`,
 * `message_stop`, `ping`, `error`, ...) is modelled by this single shape rather than
 * a sealed hierarchy with a `JsonContentPolymorphicSerializer`: the only two branches
 * this client acts on are `content_block_delta`/`text_delta` and `error`, and every
 * other event's fields simply decode as null and get ignored. A polymorphic model
 * would need updating every time Anthropic adds an event type this client still
 * doesn't care about.
 */
@Serializable
internal data class StreamEventBody(
    val type: String? = null,
    val delta: StreamDeltaBody? = null,
    val error: ErrorDetailBody? = null,
)

/** Present on `content_block_delta` (`type` = `"text_delta"`, `text` populated); absent or partial otherwise. */
@Serializable
internal data class StreamDeltaBody(
    val type: String? = null,
    val text: String? = null,
)
