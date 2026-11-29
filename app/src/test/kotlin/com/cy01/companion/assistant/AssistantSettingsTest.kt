package com.cy01.companion.assistant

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
import com.cy01.companion.vision.VisionSettings
import com.cy01.data.settings.ApiKeyStore
import com.cy01.model.CaptureOrigin
import com.cy01.model.ImageRef
import com.cy01.model.Provenance
import com.cy01.model.Residency
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import com.cy01.companion.cloud.CloudProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The consent gate on the cloud assistant.
 *
 * Verify the assistant starts with consent off and refuses requests until enabled.
 * This catches regressions both in the default state and at the call boundary.
 */
class AssistantSettingsTest {

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `provider switch cancels a stream suspended before transport`() = runTest {
        var entered = false
        val resume = CompletableDeferred<Unit>()
        val sent = AtomicInteger()
        val settings = AssistantSettings(Keys()) { _: CloudProvider, _: String, _: String ->
            object : TextGenerator {
                override suspend fun complete(request: LlmRequest) = error("unused")
                override fun stream(request: LlmRequest): Flow<LlmDelta> = flow {
                    entered = true
                    resume.await()
                    sent.incrementAndGet()
                    emit(LlmDelta("sent"))
                }
                override val capabilities = LlmCapabilities(true, false, 1)
            }
        }
        assertTrue(settings.enable("fake-key", "model").isSuccess)
        val pending = async { runCatching { settings.stream(request()).toList() }.exceptionOrNull() }
        runCurrent()
        assertTrue(entered)
        settings.selectProvider(CloudProvider.OPENROUTER)
        resume.complete(Unit)
        assertEquals("The cloud assistant is disabled", pending.await()?.message)
        assertEquals(0, sent.get())
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `provider switch or disable cancels a call suspended before transport`() = runTest {
        for (disable in listOf(false, true)) {
            var entered = false
            val resume = CompletableDeferred<Unit>()
            val sent = AtomicInteger()
            val settings = AssistantSettings(Keys()) { _: CloudProvider, _: String, _: String ->
                object : TextGenerator {
                    override suspend fun complete(request: LlmRequest): LlmResponse {
                        entered = true
                        resume.await()
                        sent.incrementAndGet()
                        error("request reached transport")
                    }
                    override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
                    override val capabilities = LlmCapabilities(false, false, 1)
                }
            }
            assertTrue(settings.enable("fake-key", "model").isSuccess)
            val pending = async { runCatching { settings.complete(request()) }.exceptionOrNull() }
            runCurrent()
            assertTrue(entered)
            if (disable) settings.disable() else settings.selectProvider(CloudProvider.OPENROUTER)
            resume.complete(Unit)
            assertEquals("The cloud assistant is disabled", pending.await()?.message)
            assertEquals(0, sent.get())
        }
    }

    @Test
    fun `stream created before consent withdrawal cannot dispatch on collection`() = runTest {
        val sent = AtomicInteger()
        val settings = AssistantSettings(Keys()) { _: CloudProvider, _: String, _: String ->
            object : TextGenerator {
                override suspend fun complete(request: LlmRequest) = error("unused")
                override fun stream(request: LlmRequest): Flow<LlmDelta> {
                    sent.incrementAndGet()
                    return emptyFlow()
                }
                override val capabilities = LlmCapabilities(true, false, 1)
            }
        }
        assertTrue(settings.enable("fake-key", "model").isSuccess)
        val pending = settings.stream(request())
        settings.selectProvider(CloudProvider.OPENROUTER)
        assertEquals("The cloud assistant is disabled", runCatching { pending.toList() }.exceptionOrNull()?.message)
        assertEquals(0, sent.get())
    }

    @Test
    fun `provider switch or disable during construction cannot dispatch complete`() {
        for (disable in listOf(false, true)) {
            val constructing = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val sent = AtomicInteger()
            val settings = AssistantSettings(Keys()) { _: CloudProvider, _: String, _: String ->
                constructing.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                object : TextGenerator {
                    override suspend fun complete(request: LlmRequest): LlmResponse {
                        sent.incrementAndGet()
                        error("request reached transport")
                    }
                    override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
                    override val capabilities = LlmCapabilities(false, false, 1)
                }
            }
            assertTrue(settings.enable("fake-key", "model").isSuccess)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val pending = executor.submit<Throwable?> {
                    runBlocking { runCatching { settings.complete(request()) }.exceptionOrNull() }
                }
                assertTrue(constructing.await(5, TimeUnit.SECONDS))
                if (disable) settings.disable() else settings.selectProvider(CloudProvider.OPENROUTER)
                resume.countDown()
                val failure = pending.get(5, TimeUnit.SECONDS)
                assertEquals("The cloud assistant is disabled", failure?.message)
                assertEquals(0, sent.get())
            } finally {
                resume.countDown()
                executor.shutdownNow()
            }
        }
    }

    private class Keys : ApiKeyStore {
        var value: String? = null
        var broken = false
        override fun get(provider: String): String? { check(!broken); return value }
        override fun put(provider: String, key: String) { check(!broken); value = key }
        override fun remove(provider: String) { value = null }
    }

    private class Recorder {
        val constructed = mutableListOf<Pair<String, String>>()
        val completed = mutableListOf<LlmRequest>()
    }

    private fun generator(recorder: Recorder): (String, String) -> TextGenerator = { key, model ->
        recorder.constructed += key to model
        object : TextGenerator {
            override suspend fun complete(request: LlmRequest): LlmResponse {
                recorder.completed += request
                return LlmResponse("reply", AiProvenance("fake", model, 1, Residency.CLOUD_ALLOWED))
            }
            override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
            override val capabilities = LlmCapabilities(false, false, 1024)
        }
    }

    private fun request() = LlmRequest(messages = listOf(Message(Role.USER, "hello")))

    // --- The gate itself ----------------------------------------------------------------------

    @Test
    fun `consent is off at startup and no provider is reachable`() = runTest {
        val recorder = Recorder()
        val settings = AssistantSettings(Keys().apply { value = "a-stored-key" }, generator(recorder))

        assertFalse("The assistant must never be enabled at process start", settings.enabled.value)
        assertTrue(runCatching { settings.complete(request()) }.isFailure)
        assertTrue(
            "No provider may be constructed while consent is off",
            recorder.constructed.isEmpty(),
        )
        assertTrue("No request may reach a provider while consent is off", recorder.completed.isEmpty())
    }

    /** `stream` is a second, independent route to the provider and is gated by the same check. */
    @Test
    fun `streaming is gated too`() {
        val recorder = Recorder()
        val settings = AssistantSettings(Keys().apply { value = "a-stored-key" }, generator(recorder))

        assertTrue(runCatching { settings.stream(request()) }.isFailure)
        assertTrue(recorder.constructed.isEmpty())
    }

    @Test
    fun `disable closes the gate again`() = runTest {
        val recorder = Recorder()
        val settings = AssistantSettings(Keys(), generator(recorder))

        assertTrue(settings.enable("a-key", "model-a").isSuccess)
        settings.complete(request())
        assertEquals(1, recorder.completed.size)

        settings.disable()
        assertFalse(settings.enabled.value)
        assertTrue(runCatching { settings.complete(request()) }.isFailure)
        assertEquals("No further request may reach the provider", 1, recorder.completed.size)
    }

    @Test
    fun `credentials refresh without a process restart`() = runTest {
        val recorder = Recorder()
        val settings = AssistantSettings(Keys(), generator(recorder))

        assertTrue(settings.enable("first", "model-a").isSuccess)
        settings.complete(request())
        assertTrue(settings.enable("second", "model-b").isSuccess)
        settings.complete(request())

        assertEquals(listOf("first" to "model-a", "second" to "model-b"), recorder.constructed)
    }

    // --- Enabling preconditions ---------------------------------------------------------------

    @Test
    fun `a blank model id cannot enable`() {
        val settings = AssistantSettings(Keys().apply { value = "k" }) { _, _ ->
            error("No provider should be constructed")
        }
        assertTrue(settings.enable("k", "   ").isFailure)
        assertFalse(settings.enabled.value)
    }

    @Test
    fun `no key at all cannot enable`() {
        val settings = AssistantSettings(Keys()) { _, _ -> error("No provider should be constructed") }
        assertTrue(settings.enable("", "model").isFailure)
        assertFalse(settings.enabled.value)
    }

    @Test
    fun `a broken key store cannot enable`() {
        val keys = Keys()
        val settings = AssistantSettings(keys) { _, _ -> error("No provider should be constructed") }

        assertTrue(settings.enable("key", "model").isSuccess)
        keys.broken = true
        assertTrue(settings.enable("", "model").isFailure)
        assertFalse("A storage failure must leave the gate shut", settings.enabled.value)
    }

    /** A failed `enable` must not leave a previously-open gate open. */
    @Test
    fun `a failed enable closes a previously open gate`() {
        val settings = AssistantSettings(Keys()) { _, _ ->
            object : TextGenerator {
                override suspend fun complete(request: LlmRequest) = error("unused")
                override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
                override val capabilities = LlmCapabilities(false, false, 1)
            }
        }
        assertTrue(settings.enable("key", "model").isSuccess)
        assertTrue(settings.enabled.value)

        assertTrue(settings.enable("key", "").isFailure)
        assertFalse(settings.enabled.value)
    }

    // --- The shared key store, pinned as it actually behaves -----------------------------------

    /**
     * Both features can reuse the owner's credential for the same vendor.
     * Test both directions so sharing is explicit.
     */
    @Test
    fun `the assistant can be enabled on a key entered for vision`() {
        val keys = Keys()
        val vision = VisionSettings(keys) { _, _ ->
            object : ImageUnderstanding {
                override suspend fun describe(image: ImageRef, prompt: String) =
                    VisionResponse("scene", AiProvenance("v", "m", 0, Residency.CLOUD_ALLOWED))
            }
        }
        val assistant = AssistantSettings(keys) { _, _ ->
            object : TextGenerator {
                override suspend fun complete(request: LlmRequest) = error("unused")
                override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
                override val capabilities = LlmCapabilities(false, false, 1)
            }
        }

        assertTrue(vision.enable("vision-key", "vision-model").isSuccess)
        // No assistant key is ever entered; the stored vision credential satisfies the check.
        assertTrue(assistant.enable("", AssistantSettings.DEFAULT_MODEL).isSuccess)
        assertTrue(assistant.enabled.value)
    }

    @Test
    fun `an assistant key overwrites the shared entry`() {
        val keys = Keys()
        val assistant = AssistantSettings(keys) { _, _ ->
            object : TextGenerator {
                override suspend fun complete(request: LlmRequest) = error("unused")
                override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
                override val capabilities = LlmCapabilities(false, false, 1)
            }
        }
        keys.put("anthropic", "vision-key")
        assertTrue(assistant.enable("assistant-key", "model").isSuccess)
        assertEquals(
            "The entry is shared, so the later key wins for both features",
            "assistant-key",
            keys.value,
        )
    }

    /**
     * The credential is shared. Consent is independent because images and
     * transcripts are separate uploads.
     */
    @Test
    fun `enabling vision does not enable the assistant`() {
        val keys = Keys()
        val vision = VisionSettings(keys) { _, _ ->
            object : ImageUnderstanding {
                override suspend fun describe(image: ImageRef, prompt: String) =
                    VisionResponse("scene", AiProvenance("v", "m", 0, Residency.CLOUD_ALLOWED))
            }
        }
        val recorder = Recorder()
        val assistant = AssistantSettings(keys, generator(recorder))

        assertTrue(vision.enable("shared-key", "vision-model").isSuccess)
        assertTrue(vision.enabled.value)
        assertFalse("Vision consent must not become assistant consent", assistant.enabled.value)
        assertTrue(runCatching { assistant.stream(request()) }.isFailure)
        assertTrue(recorder.constructed.isEmpty())
    }

    @Test
    fun `disabling one does not disable the other`() {
        val keys = Keys()
        val vision = VisionSettings(keys) { _, _ ->
            object : ImageUnderstanding {
                override suspend fun describe(image: ImageRef, prompt: String) =
                    VisionResponse("scene", AiProvenance("v", "m", 0, Residency.CLOUD_ALLOWED))
            }
        }
        val assistant = AssistantSettings(keys, generator(Recorder()))

        assertTrue(vision.enable("shared-key", "vision-model").isSuccess)
        assertTrue(assistant.enable("", AssistantSettings.DEFAULT_MODEL).isSuccess)

        assistant.disable()
        assertFalse(assistant.enabled.value)
        assertTrue("Disabling the assistant must not revoke vision consent", vision.enabled.value)
    }

    // --- Capabilities --------------------------------------------------------------------------

    /** Capabilities describe the provider, not the gate. A disabled assistant is not on-device. */
    @Test
    fun `capabilities do not claim on-device while disabled`() {
        val settings = AssistantSettings(Keys(), generator(Recorder()))
        assertFalse(settings.enabled.value)
        assertFalse(
            "A disabled cloud assistant must never report itself as on-device",
            settings.capabilities.onDevice,
        )
    }
}
