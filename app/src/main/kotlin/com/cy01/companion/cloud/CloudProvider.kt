package com.cy01.companion.cloud

import com.cy01.ai.ImageUnderstanding
import com.cy01.ai.TextGenerator
import com.cy01.ai.llmcloud.AnthropicModel
import com.cy01.ai.llmcloud.AnthropicTextGenerator
import com.cy01.ai.openaicompat.OpenAiCompatEndpoint
import com.cy01.ai.openaicompat.OpenAiCompatImageUnderstanding
import com.cy01.ai.openaicompat.OpenAiCompatModel
import com.cy01.ai.openaicompat.OpenAiCompatTextGenerator
import com.cy01.ai.visioncloud.AnthropicImageUnderstanding
import com.cy01.ai.visioncloud.AnthropicVisionModel
import okhttp3.OkHttpClient

/**
 * The vendor a cloud feature uploads to. The assistant and vision each hold their own choice.
 *
 * Consent is given for a named vendor, so each settings class closes its gate whenever its
 * provider changes; see [com.cy01.companion.assistant.AssistantSettings.selectProvider].
 *
 * @property keyEntry The [com.cy01.data.settings.ApiKeyStore] entry for this vendor's key. The
 *   assistant and vision share an entry when they pick the same vendor, exactly as they always
 *   have for Anthropic. Each vendor has its own entry.
 */
enum class CloudProvider(
    val displayName: String,
    val keyEntry: String,
    val defaultAssistantModel: String,
    val defaultVisionModel: String,
) {
    ANTHROPIC("Anthropic", "anthropic", AnthropicModel.SONNET_5, AnthropicVisionModel.SONNET_4_6),
    OPENAI("OpenAI", "openai", OpenAiCompatModel.OPENAI_GPT_6_SOL, OpenAiCompatModel.OPENAI_GPT_6_LUNA),
    OPENROUTER("OpenRouter", "openrouter", OpenAiCompatModel.OPENROUTER_GPT_6_SOL, OpenAiCompatModel.OPENROUTER_GPT_6_LUNA),
    ;

    /**
     * What a disclosure adds after naming this vendor: for OpenRouter, that it is a router and
     * not the model's operator, and what the privacy routing default does. Empty otherwise.
     */
    val forwardingNotice: String
        get() = when (this) {
            OPENROUTER -> " OpenRouter forwards each request to an upstream provider of the model you choose, " +
                "and is asked to use only providers that don't collect your data; a model with no such provider is refused, not rerouted."
            ANTHROPIC, OPENAI -> ""
        }

    companion object {
        /** Existing behaviour is unchanged unless the owner picks another vendor. */
        val DEFAULT = ANTHROPIC
    }
}

/** The production [TextGenerator] for [provider]. [client] is shared by the OpenAI-compatible vendors. */
fun cloudTextGenerator(provider: CloudProvider, key: String, model: String, client: OkHttpClient): TextGenerator =
    when (provider) {
        CloudProvider.ANTHROPIC -> AnthropicTextGenerator(apiKey = key, model = model)
        CloudProvider.OPENAI -> OpenAiCompatTextGenerator(key, model, OpenAiCompatEndpoint.openAi(), client)
        CloudProvider.OPENROUTER -> OpenAiCompatTextGenerator(key, model, OpenAiCompatEndpoint.openRouter(), client)
    }

/** The production [ImageUnderstanding] for [provider]. */
fun cloudImageUnderstanding(provider: CloudProvider, key: String, model: String, client: OkHttpClient): ImageUnderstanding =
    when (provider) {
        CloudProvider.ANTHROPIC -> AnthropicImageUnderstanding(apiKey = key, model = model)
        CloudProvider.OPENAI -> OpenAiCompatImageUnderstanding(key, model, OpenAiCompatEndpoint.openAi(), client)
        CloudProvider.OPENROUTER -> OpenAiCompatImageUnderstanding(key, model, OpenAiCompatEndpoint.openRouter(), client)
    }
