package com.cy01.companion.cloud

import com.cy01.ai.LlmRequest
import com.cy01.ai.Message
import com.cy01.ai.Role
import com.cy01.ai.llmcloud.AnthropicTextGenerator
import com.cy01.ai.openaicompat.OpenAiCompatEndpoint
import com.cy01.ai.openaicompat.OpenAiCompatImageUnderstanding
import com.cy01.ai.openaicompat.OpenAiCompatTextGenerator
import com.cy01.ai.visioncloud.AnthropicImageUnderstanding
import com.cy01.companion.assistant.AssistantSettings
import com.cy01.companion.vision.VisionSettings
import com.cy01.data.settings.ApiKeyStore
import com.cy01.model.CaptureOrigin
import com.cy01.model.ImageRef
import com.cy01.model.Provenance
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

@RunWith(Parameterized::class)
class CloudConsentTransportTest(private val provider: CloudProvider) {
    @Test
    fun `withdrawal during HTTP call creation prevents assistant completion dispatch`() {
        val transport = FakeTransport(Pause.CREATION)
        val settings = assistant(transport.client)
        val failure = revokeWhilePaused(transport, settings::disable) { settings.complete(request) }

        assertEquals(0, transport.started.get())
        assertDisabled("The cloud assistant is disabled", failure)
    }

    @Test
    fun `provider switch during HTTP call creation prevents vision dispatch`() {
        val transport = FakeTransport(Pause.CREATION)
        val settings = VisionSettings(Keys()) { selected: CloudProvider, key: String, model: String ->
            when (selected) {
                CloudProvider.ANTHROPIC -> AnthropicImageUnderstanding(
                    apiKey = key, model = model, httpClient = transport.client, baseUrl = BASE_URL,
                )
                else -> OpenAiCompatImageUnderstanding(key, model, endpoint(selected), transport.client)
            }
        }
        settings.selectProvider(provider)
        settings.enable("test-credential", "test-model").getOrThrow()
        val failure = revokeWhilePaused(transport, { settings.selectProvider(otherProvider()) }) {
            settings.describe(ImageRef(byteArrayOf(1), "image/jpeg", Provenance(CaptureOrigin.CAPTURED_PHOTO, 0)), "test")
        }

        assertEquals(0, transport.started.get())
        assertDisabled("Cloud scene narration is disabled", failure)
    }

    @Test
    fun `withdrawal during HTTP call creation prevents assistant streaming dispatch`() {
        val transport = FakeTransport(Pause.CREATION)
        val settings = assistant(transport.client)
        val failure = revokeWhilePaused(transport, settings::disable) { settings.stream(request).toList() }

        assertEquals(0, transport.started.get())
        assertDisabled("The cloud assistant is disabled", failure)
    }

    @Test
    fun `provider switch cancels a dispatched stream before its transport can send`() {
        val transport = FakeTransport(Pause.BEFORE_SEND)
        val settings = assistant(transport.client)
        val failure = revokeWhilePaused(transport, { settings.selectProvider(otherProvider()) }) {
            settings.stream(request).toList()
        }

        assertEquals(1, transport.started.get())
        assertTrue(transport.sendChecked.await(5, SECONDS))
        assertEquals(0, transport.sends.get())
        assertDisabled("The cloud assistant is disabled", failure)
    }

    @Test
    fun `withdrawal cancels the HTTP call while streaming response read is blocked`() {
        val transport = FakeTransport(Pause.BODY)
        val settings = assistant(transport.client)
        val failure = revokeWhilePaused(transport, {
            settings.disable()
            assertEquals("Call cancelled before the read was released", 0L, transport.cancelled.count)
        }) { settings.stream(request).toList() }

        assertEquals(1, transport.sends.get())
        assertDisabled("The cloud assistant is disabled", failure)
    }

    private fun otherProvider(): CloudProvider =
        if (provider == CloudProvider.ANTHROPIC) CloudProvider.OPENROUTER else CloudProvider.ANTHROPIC

    private fun assistant(client: OkHttpClient): AssistantSettings {
        val settings = AssistantSettings(Keys()) { selected: CloudProvider, key: String, model: String ->
            when (selected) {
                CloudProvider.ANTHROPIC -> AnthropicTextGenerator(
                    apiKey = key, model = model, httpClient = client, baseUrl = BASE_URL,
                )
                else -> OpenAiCompatTextGenerator(key, model, endpoint(selected), client)
            }
        }
        settings.selectProvider(provider)
        settings.enable("test-credential", "test-model").getOrThrow()
        return settings
    }

    private fun assertDisabled(message: String, failure: Throwable?) {
        assertTrue(failure.toString(), failure is IllegalStateException)
        assertEquals(message, failure?.message)
    }

    private fun revokeWhilePaused(
        transport: FakeTransport,
        revoke: () -> Unit,
        request: suspend () -> Any,
    ): Throwable? {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val pending = worker.submit<Throwable?> {
                runBlocking { runCatching { request() }.exceptionOrNull() }
            }
            assertTrue("Request reached the transport pause", transport.entered.await(5, SECONDS))
            revoke()
            transport.release.countDown()
            return pending.get(5, SECONDS)
        } finally {
            transport.release.countDown()
            worker.shutdownNow()
        }
    }

    private enum class Pause { CREATION, BEFORE_SEND, BODY }

    /** Pauses real OkHttp dispatch and handles every request inside the fake interceptor. */
    private class FakeTransport(pauseAt: Pause) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sendChecked = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val started = AtomicInteger()
        val sends = AtomicInteger()
        val client = OkHttpClient.Builder()
            .eventListenerFactory {
                if (pauseAt == Pause.CREATION) pause()
                object : EventListener() {
                    override fun callStart(call: Call) { started.incrementAndGet() }
                    override fun canceled(call: Call) { cancelled.countDown() }
                }
            }
            .addInterceptor { chain ->
                if (pauseAt == Pause.BEFORE_SEND) pause()
                if (!chain.call().isCanceled()) sends.incrementAndGet()
                sendChecked.countDown()
                if (pauseAt != Pause.BODY) throw IOException("Fake transport stopped the request")
                val source = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        pause()
                        return -1L
                    }
                    override fun timeout() = Timeout.NONE
                    override fun close() = Unit
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(source.buffer().asResponseBody()).build()
            }
            .build()

        private fun pause() {
            entered.countDown()
            check(release.await(5, SECONDS))
        }
    }

    private class Keys : ApiKeyStore {
        private var value: String? = null
        override fun get(provider: String): String? = value
        override fun put(provider: String, key: String) { value = key }
        override fun remove(provider: String) { value = null }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun providers(): List<CloudProvider> = CloudProvider.entries

        private const val BASE_URL = "https://provider.invalid"
        private val request = LlmRequest(messages = listOf(Message(Role.USER, "test")))

        private fun endpoint(provider: CloudProvider): OpenAiCompatEndpoint =
            if (provider == CloudProvider.OPENAI) OpenAiCompatEndpoint.openAi(BASE_URL)
            else OpenAiCompatEndpoint.openRouter(BASE_URL)
    }
}
