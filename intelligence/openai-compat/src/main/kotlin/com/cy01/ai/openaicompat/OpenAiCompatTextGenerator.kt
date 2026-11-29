package com.cy01.ai.openaicompat

import com.cy01.ai.AiProvenance
import com.cy01.ai.LlmCapabilities
import com.cy01.ai.LlmDelta
import com.cy01.ai.LlmRequest
import com.cy01.ai.LlmResponse
import com.cy01.ai.Role
import com.cy01.ai.TextGenerator
import com.cy01.model.Residency
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * [TextGenerator] over an OpenAI-compatible Chat Completions endpoint: OpenAI itself, or
 * OpenRouter, chosen by [endpoint].
 *
 * Text in, text out, like `ai:llm-cloud`'s `AnthropicTextGenerator`; see [TextGenerator] for why
 * that alone keeps a cloud provider from becoming a path for ambient audio to leave the device.
 *
 * Differences from the Anthropic client worth knowing:
 * - System messages stay in the message list, in order, under the role each vendor documents:
 *   `developer` for OpenAI (its reference says developer messages replace system messages from
 *   o1 on), `system` for OpenRouter (the only instruction role in its schema).
 * - [LlmRequest.temperature] is never forwarded. The current OpenAI models are reasoning models,
 *   and a parameter a model rejects fails the whole call; dropping it matches the Anthropic
 *   client, which drops it for the same reason.
 * - [AiProvenance.modelId] is the response's `model`, not the one configured: OpenRouter reports
 *   the model it actually routed to, which is the one worth recording.
 *
 * @param apiKey Passed in on every construction; this module never reads it from anywhere, and
 *   redacts it from every exception message it builds.
 * @param model A vendor model id. OpenRouter ids carry a vendor prefix (`openai/gpt-6-sol`).
 * @param endpoint Which vendor, and that vendor's options. Build it with
 *   [OpenAiCompatEndpoint.openAi] or [OpenAiCompatEndpoint.openRouter].
 * @param httpClient Defaults to [defaultOpenAiCompatHttpClient], which does not retry on a
 *   connection failure. Injected so tests can use MockWebServer.
 * @param defaultMaxOutputTokens Used when [LlmRequest.maxOutputTokens] is null. On a reasoning
 *   model, reasoning can exhaust this cap and leave no tokens for visible output.
 * @param maxContextTokens Advisory only, reported via [capabilities]. The default matches the
 *   GPT-6 models' documented 1,050,000-token window.
 */
class OpenAiCompatTextGenerator(
    apiKey: String,
    private val model: String,
    endpoint: OpenAiCompatEndpoint,
    httpClient: OkHttpClient = defaultOpenAiCompatHttpClient(),
    private val defaultMaxOutputTokens: Int = 1024,
    private val maxContextTokens: Int = 1_050_000,
) : TextGenerator {

    private val http = OpenAiCompatHttp(apiKey, model, endpoint, httpClient)

    /** The vendor and options this instance talks to. */
    val endpoint: OpenAiCompatEndpoint get() = http.endpoint

    override val capabilities: LlmCapabilities
        get() = LlmCapabilities(streaming = true, onDevice = false, maxContextTokens = maxContextTokens)

    override suspend fun complete(request: LlmRequest): LlmResponse {
        val httpRequest = buildHttpRequest(request, stream = false)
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
            LlmResponse(
                text = message?.content ?: message?.refusal.orEmpty(),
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

    /**
     * Streams text deltas from server-sent events. Ends at `data: [DONE]`, or at the end of the
     * body if a server omits it. `:` comment lines (OpenRouter's keep-alive
     * `: OPENROUTER PROCESSING`) and the final usage chunk carry no text and are skipped. A
     * mid-stream error chunk, which OpenRouter sends under a committed 200, is thrown as a typed
     * exception rather than ending the stream as if it had finished.
     *
     * As with the Anthropic client, [LlmDelta] has no slot for provenance, so a caller that must
     * record one uses [complete].
     */
    @OptIn(InternalCoroutinesApi::class)
    override fun stream(request: LlmRequest): Flow<LlmDelta> = flow {
        val call = http.newCall(buildHttpRequest(request, stream = true))
        // Reads can block after the response continuation has resumed. Cancel the socket
        // when the job starts cancelling so the read can exit and the job can complete.
        val cancelRegistration = currentCoroutineContext().job.invokeOnCompletion(onCancelling = true) { cause ->
            if (cause != null) call.cancel()
        }
        try {
            http.useScrubbed(http.executeAsync(call, "Stream canceled"), call) { resp ->
                if (!resp.isSuccessful) throw http.mapHttpError(resp)
                val source = resp.body.source()
                var dataBuffer: StringBuilder? = null
                var done = false
                while (!done) {
                    currentCoroutineContext().ensureActive()
                    val line = http.readLine(source, call) ?: break
                    when {
                        line.isEmpty() -> {
                            dataBuffer?.let { buf ->
                                val event = handleStreamEvent(buf.toString())
                                if (event == StreamEvent.Done) done = true else (event as? StreamEvent.Text)?.let { emit(it.delta) }
                            }
                            dataBuffer = null
                        }
                        line.startsWith("data:") -> {
                            val payload = line.removePrefix("data:").trimStart()
                            val buf = dataBuffer ?: StringBuilder().also { dataBuffer = it }
                            if (buf.isNotEmpty()) buf.append('\n')
                            buf.append(payload)
                        }
                        // ':' comments, event:, id:, retry: -- nothing this client acts on.
                        else -> Unit
                    }
                }
                // A body that ends without a trailing blank line would otherwise drop its last event.
                if (!done) {
                    dataBuffer?.let { buf -> (handleStreamEvent(buf.toString()) as? StreamEvent.Text)?.let { emit(it.delta) } }
                }
            }
        } finally {
            cancelRegistration.dispose()
            call.cancel()
        }
    }.flowOn(Dispatchers.IO)

    private sealed interface StreamEvent {
        data object Done : StreamEvent
        data object Ignored : StreamEvent
        data class Text(val delta: LlmDelta) : StreamEvent
    }

    private fun handleStreamEvent(data: String): StreamEvent {
        if (data.trim() == "[DONE]") return StreamEvent.Done
        val chunk = http.parseCompletion(data)
        val choice = chunk.choices.firstOrNull() ?: return StreamEvent.Ignored // OpenAI's usage chunk
        if (choice.finishReason == "error") {
            throw OpenAiCompatException.ServerError(500, http.vendor, "stream ended with finish_reason=error")
        }
        val text = choice.delta?.content
        return if (text.isNullOrEmpty()) StreamEvent.Ignored else StreamEvent.Text(LlmDelta(textDelta = text))
    }

    private fun buildHttpRequest(request: LlmRequest, stream: Boolean): Request {
        val systemRole = when (http.endpoint.preset) {
            OpenAiCompatPreset.OPENAI -> "developer"
            OpenAiCompatPreset.OPENROUTER -> "system"
        }
        val messages = buildJsonArray {
            request.messages.forEach { message ->
                addJsonObject {
                    put(
                        "role",
                        when (message.role) {
                            Role.SYSTEM -> systemRole
                            Role.USER -> "user"
                            Role.ASSISTANT -> "assistant"
                        },
                    )
                    put("content", message.content)
                }
            }
        }
        val body = http.body(request.maxOutputTokens ?: defaultMaxOutputTokens, messages, stream)
        return http.httpRequest(body, stream)
    }
}
