package com.cy01.ai.openaicompat

import okhttp3.OkHttpClient

/**
 * The two vendors this module speaks to. Both expose the same Chat Completions wire format
 * (`POST {baseUrl}/chat/completions`, `Authorization: Bearer`), so one client serves both.
 *
 * @property providerId Recorded in every [com.cy01.ai.AiProvenance] this module produces.
 * @property displayName Used in exception messages, so a failure names the vendor that failed.
 */
enum class OpenAiCompatPreset(val providerId: String, val displayName: String, val defaultBaseUrl: String) {
    OPENAI("openai", "OpenAI", "https://api.openai.com/v1"),
    OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1"),
}

/**
 * Which upstream endpoints OpenRouter may route a request to, sent as the request's `provider`
 * object. [DEFAULT] leaves routing restrictions to the provider's configured defaults.
 *
 * Restricting routing can leave a model with no eligible endpoint. OpenRouter then refuses the
 * request (surfaced as [OpenAiCompatException.NoEligibleProvider] or
 * [OpenAiCompatException.ModelNotFound]) rather than quietly routing somewhere else.
 */
enum class OpenRouterDataPolicy {
    /** `"provider": {"data_collection": "deny"}`: only endpoints that don't store data non-transiently or train on it. */
    DENY_DATA_COLLECTION,

    /** No `provider` object at all: routing follows whatever the owner set in their OpenRouter account. */
    ACCOUNT_SETTINGS,

    /** `"provider": {"data_collection": "deny", "zdr": true}`: additionally only Zero Data Retention endpoints. */
    DENY_DATA_COLLECTION_ZERO_RETENTION,
    ;

    companion object {
        /** By default, route only to endpoints that deny data collection. */
        val DEFAULT = DENY_DATA_COLLECTION
    }
}

/**
 * OpenRouter's optional app-attribution headers. Sending them creates a **public** app page on
 * openrouter.ai keyed by [referer], which is why the companion app does not send them; they
 * exist here only so the preset is complete.
 */
data class OpenRouterAttribution(val referer: String, val title: String? = null)

/**
 * One configured endpoint: a [preset] plus the options only that preset understands. Built only
 * through [openAi] and [openRouter], so an OpenAI endpoint cannot carry OpenRouter headers or
 * routing preferences.
 */
class OpenAiCompatEndpoint private constructor(
    val preset: OpenAiCompatPreset,
    baseUrl: String,
    val attribution: OpenRouterAttribution?,
    val dataPolicy: OpenRouterDataPolicy?,
) {
    val baseUrl: String = baseUrl.trimEnd('/')

    companion object {
        fun openAi(baseUrl: String = OpenAiCompatPreset.OPENAI.defaultBaseUrl) =
            OpenAiCompatEndpoint(OpenAiCompatPreset.OPENAI, baseUrl, attribution = null, dataPolicy = null)

        fun openRouter(
            baseUrl: String = OpenAiCompatPreset.OPENROUTER.defaultBaseUrl,
            attribution: OpenRouterAttribution? = null,
            dataPolicy: OpenRouterDataPolicy = OpenRouterDataPolicy.DEFAULT,
        ) = OpenAiCompatEndpoint(OpenAiCompatPreset.OPENROUTER, baseUrl, attribution, dataPolicy)

        /** The endpoint for [preset] with its default options. */
        fun forPreset(preset: OpenAiCompatPreset): OpenAiCompatEndpoint = when (preset) {
            OpenAiCompatPreset.OPENAI -> openAi()
            OpenAiCompatPreset.OPENROUTER -> openRouter()
        }
    }
}

/**
 * Model ids verified against each vendor's docs on 26 September 2026. All four accept image
 * input, and the OpenAI ones list Chat Completions among their supported endpoints.
 */
object OpenAiCompatModel {
    /** Mid-tier, priced like Claude Sonnet 5 ($2 / $10 per million tokens): the assistant default. */
    const val OPENAI_GPT_6_SOL = "gpt-6-sol"

    /** Cheapest current tier ($0.10 / $0.50 per million tokens): the vision default, for a short caption. */
    const val OPENAI_GPT_6_LUNA = "gpt-6-luna"

    /** OpenRouter ids carry the upstream vendor as a prefix. */
    const val OPENROUTER_GPT_6_SOL = "openai/gpt-6-sol"
    const val OPENROUTER_GPT_6_LUNA = "openai/gpt-6-luna"
}

/**
 * Both clients disable connection retries because OkHttp can silently resend a request after
 * some connection failures. A resend could bill the user twice for one action. Timeouts use
 * OkHttp's defaults.
 */
fun defaultOpenAiCompatHttpClient(): OkHttpClient =
    OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .build()
