package com.cy01.companion.cloud

import com.cy01.ai.AiProvenance
import com.cy01.ai.ImageUnderstanding
import com.cy01.ai.LlmCapabilities
import com.cy01.ai.LlmDelta
import com.cy01.ai.LlmRequest
import com.cy01.ai.LlmResponse
import com.cy01.ai.Message
import com.cy01.ai.Role
import com.cy01.ai.TextGenerator
import com.cy01.ai.VisionResponse
import com.cy01.ai.llmcloud.AnthropicTextGenerator
import com.cy01.ai.openaicompat.OpenAiCompatImageUnderstanding
import com.cy01.ai.openaicompat.OpenAiCompatPreset
import com.cy01.ai.openaicompat.OpenAiCompatTextGenerator
import com.cy01.ai.openaicompat.OpenRouterDataPolicy
import com.cy01.ai.openaicompat.defaultOpenAiCompatHttpClient
import com.cy01.ai.visioncloud.AnthropicImageUnderstanding
import com.cy01.companion.assistant.AssistantSettings
import com.cy01.companion.assistant.assistantButtonLabel
import com.cy01.companion.assistant.assistantDisclosure
import com.cy01.companion.vision.VisionNarrationState
import com.cy01.companion.vision.VisionSettings
import com.cy01.companion.vision.visionButtonLabel
import com.cy01.companion.vision.visionDisclosure
import com.cy01.companion.vision.visionStatusText
import com.cy01.data.settings.ApiKeyStore
import com.cy01.model.CaptureOrigin
import com.cy01.model.ImageRef
import com.cy01.model.Provenance
import com.cy01.model.Residency
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Consent follows the vendor, keys are per vendor, and every disclosure
 * and state string names the vendor the owner chose.
 */
class CloudProviderSettingsTest {

    /** Unlike the single-value stores in the gate tests, this one keeps each vendor's entry apart. */
    private class Keys : ApiKeyStore {
        val entries = mutableMapOf<String, String>()
        override fun get(provider: String): String? = entries[provider]
        override fun put(provider: String, key: String) { entries[provider] = key }
        override fun remove(provider: String) { entries.remove(provider) }
    }

    private data class Built(val provider: CloudProvider, val key: String, val model: String)

    private fun assistant(keys: Keys, built: MutableList<Built>) = AssistantSettings(keys) { provider, key, model ->
        built += Built(provider, key, model)
        object : TextGenerator {
            override suspend fun complete(request: LlmRequest) =
                LlmResponse("reply", AiProvenance(provider.keyEntry, model, 1, Residency.CLOUD_ALLOWED))
            override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
            override val capabilities = LlmCapabilities(false, false, 1)
        }
    }

    private fun vision(keys: Keys, built: MutableList<Built>) = VisionSettings(keys) { provider, key, model ->
        built += Built(provider, key, model)
        object : ImageUnderstanding {
            override suspend fun describe(image: ImageRef, prompt: String) =
                VisionResponse("scene", AiProvenance(provider.keyEntry, model, 0, Residency.CLOUD_ALLOWED))
        }
    }

    private val request = LlmRequest(messages = listOf(Message(Role.USER, "hello")))
    private val photo = ImageRef(byteArrayOf(1), "image/jpeg", Provenance(CaptureOrigin.CAPTURED_PHOTO, 0))

    // -- consent follows the vendor ---------------------------------------------------------

    @Test
    fun `Anthropic is the default for both features, so existing behaviour is unchanged`() {
        val keys = Keys()
        assertEquals(CloudProvider.ANTHROPIC, assistant(keys, mutableListOf()).provider.value)
        assertEquals(CloudProvider.ANTHROPIC, vision(keys, mutableListOf()).provider.value)
        assertEquals("claude-sonnet-5", AssistantSettings.DEFAULT_MODEL)
        assertEquals("claude-sonnet-4-6", VisionSettings.DEFAULT_MODEL)
    }

    @Test
    fun `switching the assistant's provider disables it until the owner enables again`() = runTest {
        val keys = Keys()
        val built = mutableListOf<Built>()
        val settings = assistant(keys, built)
        assertTrue(settings.enable("anthropic-key", "claude-sonnet-5").isSuccess)
        keys.put("openai", "openai-key")

        settings.selectProvider(CloudProvider.OPENAI)

        assertFalse("Consent was for Anthropic, not OpenAI", settings.enabled.value)
        assertTrue(runCatching { settings.complete(request) }.isFailure)
        assertTrue(runCatching { settings.stream(request) }.isFailure)
        assertTrue("No provider may be built without consent", built.isEmpty())

        assertTrue(settings.enable("", "gpt-6-sol").isSuccess)
        settings.complete(request)
        assertEquals(listOf(Built(CloudProvider.OPENAI, "openai-key", "gpt-6-sol")), built)
    }

    @Test
    fun `switching vision's provider disables it until the owner enables again`() = runTest {
        val keys = Keys()
        val built = mutableListOf<Built>()
        val settings = vision(keys, built)
        assertTrue(settings.enable("anthropic-key", "claude-sonnet-4-6").isSuccess)
        keys.put("openrouter", "router-key")

        settings.selectProvider(CloudProvider.OPENROUTER)

        assertFalse(settings.enabled.value)
        assertTrue(runCatching { settings.describe(photo, "p") }.isFailure)
        assertTrue(built.isEmpty())

        assertTrue(settings.enable("", "openai/gpt-6-luna").isSuccess)
        settings.describe(photo, "p")
        assertEquals(listOf(Built(CloudProvider.OPENROUTER, "router-key", "openai/gpt-6-luna")), built)
    }

    @Test
    fun `reselecting the current provider keeps consent`() {
        val settings = assistant(Keys(), mutableListOf())
        assertTrue(settings.enable("k", "m").isSuccess)

        settings.selectProvider(CloudProvider.ANTHROPIC)

        assertTrue(settings.enabled.value)
    }

    @Test
    fun `the assistant and vision choose their providers independently`() {
        val keys = Keys()
        val assistant = assistant(keys, mutableListOf())
        val vision = vision(keys, mutableListOf())
        assertTrue(vision.enable("anthropic-key", "claude-sonnet-4-6").isSuccess)

        assistant.selectProvider(CloudProvider.OPENAI)

        assertEquals(CloudProvider.ANTHROPIC, vision.provider.value)
        assertTrue("The assistant's switch must not touch vision's consent", vision.enabled.value)
    }

    // -- keys are per vendor ------------------------------------------------------------------

    @Test
    fun `each vendor's key is its own entry and the Anthropic entry is untouched`() {
        val keys = Keys()
        keys.put("anthropic", "anthropic-key")
        val settings = assistant(keys, mutableListOf())

        settings.selectProvider(CloudProvider.OPENAI)
        assertTrue("An Anthropic key is not an OpenAI key", settings.enable("", "gpt-6-sol").isFailure)
        assertTrue(settings.enable("openai-key", "gpt-6-sol").isSuccess)
        settings.selectProvider(CloudProvider.OPENROUTER)
        assertTrue("An OpenAI key is not an OpenRouter key", settings.enable("", "openai/gpt-6-sol").isFailure)
        assertTrue(settings.enable("router-key", "openai/gpt-6-sol").isSuccess)

        assertEquals(
            mapOf("anthropic" to "anthropic-key", "openai" to "openai-key", "openrouter" to "router-key"),
            keys.entries,
        )
    }

    @Test
    fun `a failed enable after a switch leaves the gate shut`() {
        val settings = assistant(Keys(), mutableListOf())
        assertTrue(settings.enable("anthropic-key", "m").isSuccess)
        settings.selectProvider(CloudProvider.OPENROUTER)

        assertTrue(settings.enable("", "openai/gpt-6-sol").isFailure)

        assertFalse(settings.enabled.value)
    }

    // -- disclosure and state strings -----------------------------------------------------------

    @Test
    fun `every disclosure and state string names the selected provider`() {
        CloudProvider.entries.forEach { provider ->
            val name = provider.displayName
            listOf(
                assistantDisclosure(provider),
                visionDisclosure(provider),
                assistantButtonLabel(true, provider),
                assistantButtonLabel(false, provider),
                visionButtonLabel(true, provider),
                visionButtonLabel(false, provider),
                visionStatusText(VisionNarrationState.AnalyzingScene(1, photo), provider),
            ).forEach { text -> assertTrue("\"$text\" must name $name", text.contains(name)) }
        }
    }

    @Test
    fun `no disclosure names a vendor other than the selected one`() {
        CloudProvider.entries.forEach { provider ->
            val others = CloudProvider.entries.filter { it != provider }.map { it.displayName }
            listOf(assistantDisclosure(provider), visionDisclosure(provider)).forEach { text ->
                others.forEach { other -> assertFalse("\"$text\" names $other", Regex("\\b$other\\b").containsMatchIn(text)) }
            }
        }
    }

    @Test
    fun `OpenRouter's disclosures say requests are forwarded upstream and a model can be refused`() {
        listOf(assistantDisclosure(CloudProvider.OPENROUTER), visionDisclosure(CloudProvider.OPENROUTER)).forEach { text ->
            assertTrue(text, text.contains("forwards each request to an upstream provider"))
            assertTrue(text, text.contains("don't collect your data"))
            assertTrue(text, text.contains("refused"))
        }
        assertFalse(assistantDisclosure(CloudProvider.OPENAI).contains("upstream"))
    }

    @Test
    fun `disclosures say that changing the provider ends consent`() {
        CloudProvider.entries.forEach { provider ->
            assertTrue(assistantDisclosure(provider).contains("the provider is changed"))
            assertTrue(visionDisclosure(provider).contains("the provider is changed"))
        }
    }

    // -- defaults and production wiring ---------------------------------------------------------

    @Test
    fun `defaults are the documented models, with the cheaper vision-capable tier for vision`() {
        assertEquals("gpt-6-sol", CloudProvider.OPENAI.defaultAssistantModel)
        assertEquals("gpt-6-luna", CloudProvider.OPENAI.defaultVisionModel)
        assertEquals("openai/gpt-6-sol", CloudProvider.OPENROUTER.defaultAssistantModel)
        assertEquals("openai/gpt-6-luna", CloudProvider.OPENROUTER.defaultVisionModel)
        assertEquals(listOf("anthropic", "openai", "openrouter"), CloudProvider.entries.map { it.keyEntry })
    }

    @Test
    fun `production factories build the client for the chosen vendor, OpenRouter with the privacy default and no attribution`() {
        val client = defaultOpenAiCompatHttpClient()

        assertTrue(cloudTextGenerator(CloudProvider.ANTHROPIC, "k", "m", client) is AnthropicTextGenerator)
        assertTrue(cloudImageUnderstanding(CloudProvider.ANTHROPIC, "k", "m", client) is AnthropicImageUnderstanding)

        val openAi = cloudTextGenerator(CloudProvider.OPENAI, "k", "m", client) as OpenAiCompatTextGenerator
        assertEquals(OpenAiCompatPreset.OPENAI, openAi.endpoint.preset)
        val openAiVision = cloudImageUnderstanding(CloudProvider.OPENAI, "k", "m", client) as OpenAiCompatImageUnderstanding
        assertEquals(OpenAiCompatPreset.OPENAI, openAiVision.endpoint.preset)

        val router = cloudTextGenerator(CloudProvider.OPENROUTER, "k", "m", client) as OpenAiCompatTextGenerator
        val routerVision = cloudImageUnderstanding(CloudProvider.OPENROUTER, "k", "m", client) as OpenAiCompatImageUnderstanding
        listOf(router.endpoint, routerVision.endpoint).forEach { endpoint ->
            assertEquals(OpenAiCompatPreset.OPENROUTER, endpoint.preset)
            assertEquals(OpenRouterDataPolicy.DENY_DATA_COLLECTION, endpoint.dataPolicy)
            assertNull("Attribution would create a public app page", endpoint.attribution)
        }
    }
}
