package com.cy01.ai

import kotlinx.coroutines.flow.Flow

enum class Role { SYSTEM, USER, ASSISTANT }

data class Message(val role: Role, val content: String)

data class LlmRequest(
    val messages: List<Message>,
    val maxOutputTokens: Int? = null,
    val temperature: Double? = null,
)

data class LlmResponse(val text: String, val provenance: AiProvenance)

data class LlmDelta(val textDelta: String)

data class LlmCapabilities(
    val streaming: Boolean,
    val onDevice: Boolean,
    val maxContextTokens: Int,
)

/**
 * Text generation. Takes text only — never audio — so a cloud implementation
 * cannot become a path for ambient audio to escape the device.
 */
interface TextGenerator {
    suspend fun complete(request: LlmRequest): LlmResponse

    fun stream(request: LlmRequest): Flow<LlmDelta>

    val capabilities: LlmCapabilities
}
