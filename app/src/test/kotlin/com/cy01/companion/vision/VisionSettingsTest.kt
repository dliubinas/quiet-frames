package com.cy01.companion.vision

import com.cy01.ai.ImageUnderstanding
import com.cy01.ai.VisionResponse
import com.cy01.ai.AiProvenance
import com.cy01.companion.cloud.CloudProvider
import com.cy01.data.settings.ApiKeyStore
import com.cy01.model.ImageRef
import com.cy01.model.Provenance
import com.cy01.model.CaptureOrigin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class VisionSettingsTest {
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `provider switch or disable cancels description suspended before transport`() = runTest {
        val image = ImageRef(byteArrayOf(1), "image/jpeg", Provenance(CaptureOrigin.CAPTURED_PHOTO, 0))
        for (disable in listOf(false, true)) {
            var entered = false
            val resume = CompletableDeferred<Unit>()
            val sent = AtomicInteger()
            val settings = VisionSettings(Keys()) { _: CloudProvider, _: String, _: String ->
                object : ImageUnderstanding {
                    override suspend fun describe(image: ImageRef, prompt: String): VisionResponse {
                        entered = true
                        resume.await()
                        sent.incrementAndGet()
                        error("request reached transport")
                    }
                }
            }
            assertTrue(settings.enable("fake-key", "model").isSuccess)
            val pending = async { runCatching { settings.describe(image, "describe") }.exceptionOrNull() }
            runCurrent()
            assertTrue(entered)
            if (disable) settings.disable() else settings.selectProvider(CloudProvider.OPENROUTER)
            resume.complete(Unit)
            assertEquals("Cloud scene narration is disabled", pending.await()?.message)
            assertEquals(0, sent.get())
        }
    }
    @Test
    fun `provider switch or disable during construction cannot dispatch description`() {
        val image = ImageRef(byteArrayOf(1), "image/jpeg", Provenance(CaptureOrigin.CAPTURED_PHOTO, 0))
        for (disable in listOf(false, true)) {
            val constructing = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val sent = AtomicInteger()
            val settings = VisionSettings(Keys()) { _: CloudProvider, _: String, _: String ->
                constructing.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                object : ImageUnderstanding {
                    override suspend fun describe(image: ImageRef, prompt: String): VisionResponse {
                        sent.incrementAndGet()
                        error("request reached transport")
                    }
                }
            }
            assertTrue(settings.enable("fake-key", "model").isSuccess)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val pending = executor.submit<Throwable?> {
                    runBlocking { runCatching { settings.describe(image, "describe") }.exceptionOrNull() }
                }
                assertTrue(constructing.await(5, TimeUnit.SECONDS))
                if (disable) settings.disable() else settings.selectProvider(CloudProvider.OPENROUTER)
                resume.countDown()
                val failure = pending.get(5, TimeUnit.SECONDS)
                assertEquals("Cloud scene narration is disabled", failure?.message)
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

    @Test fun `permission starts off and credentials are refreshed without process restart`() = runTest {
        val keys = Keys()
        val calls = mutableListOf<Pair<String, String>>()
        val settings = VisionSettings(keys) { key, model ->
            calls += key to model
            object : ImageUnderstanding {
                override suspend fun describe(image: ImageRef, prompt: String) =
                    VisionResponse("Scene", AiProvenance("test", model, 0, image.provenance.residency))
            }
        }
        val image = ImageRef(byteArrayOf(1), "image/jpeg", Provenance(CaptureOrigin.CAPTURED_PHOTO, 0))
        assertFalse(settings.enabled.value)
        assertTrue(runCatching { settings.describe(image, "describe") }.isFailure)
        assertTrue(calls.isEmpty())
        assertTrue(settings.enable("first", "model-a").isSuccess)
        settings.describe(image, "describe")
        assertTrue(settings.enable("second", "model-b").isSuccess)
        settings.describe(image, "describe")
        assertEquals(listOf("first" to "model-a", "second" to "model-b"), calls)
        settings.disable()
        assertTrue(runCatching { settings.describe(image, "describe") }.isFailure)
        assertEquals(2, calls.size)
    }

    @Test fun `missing key or encrypted storage failure cannot enable cloud`() {
        val keys = Keys()
        val settings = VisionSettings(keys) { _, _ -> error("No provider should be constructed") }
        assertTrue(settings.enable("", "model").isFailure)
        assertFalse(settings.enabled.value)
        assertTrue(settings.enable("key", "model").isSuccess)
        keys.broken = true
        assertTrue(settings.enable("", "model").isFailure)
        assertFalse(settings.enabled.value)
    }
}
