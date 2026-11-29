package com.cy01.companion.assistant

import com.cy01.ai.CloudRequestConsent
import com.cy01.ai.LlmCapabilities
import com.cy01.ai.LlmDelta
import com.cy01.ai.LlmRequest
import com.cy01.ai.LlmResponse
import com.cy01.ai.TextGenerator
import com.cy01.companion.cloud.CloudProvider
import com.cy01.data.settings.ApiKeyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect

/**
 * Credentials stay encrypted; upload permission is process-local and off at startup.
 *
 * Deliberately the same shape as [com.cy01.companion.vision.VisionSettings]: it *is* the
 * [TextGenerator] the pipeline holds, so there is no path to the provider that skips the
 * enabled check. A caller cannot hold the underlying generator directly, because one is only
 * constructed per request, inside [complete].
 *
 * **Provider.** The owner picks a [CloudProvider]; Anthropic by default. Consent is given for a
 * named vendor, so [selectProvider] with a different vendor closes the gate, and the owner must
 * enable again after reading a disclosure that names the new one.
 *
 * **Keys.** Each vendor has its own [ApiKeyStore] entry ([CloudProvider.keyEntry]). The assistant
 * and vision share an entry when they use the same vendor, since that is the same credential.
 * Enabling one does **not** enable the other: they are separate uploads of separate data, and
 * consent for scene images is not consent for transcripts.
 *
 * The assistant can be enabled with a blank key using a credential the owner entered for vision,
 * and a key entered here **overwrites** the one vision will use on its next call, since vision
 * re-reads the entry every time. Both are pinned by `AssistantSettingsTest`, for Anthropic. For a
 * single-owner sideloaded app calling one vendor with one personal key this is the intended trade;
 * separating the credentials would mean changing those tests deliberately, which is the point of
 * having them.
 */
class AssistantSettings(
    private val keys: ApiKeyStore,
    private val factory: (CloudProvider, String, String) -> TextGenerator,
) : TextGenerator {

    /** One factory for every vendor: the shape the gate's tests use, where the vendor doesn't matter. */
    constructor(keys: ApiKeyStore, provider: (String, String) -> TextGenerator) :
        this(keys, { _: CloudProvider, key: String, model: String -> provider(key, model) })

    private val _enabled = MutableStateFlow(false)
    val enabled = _enabled.asStateFlow()
    private val _provider = MutableStateFlow(CloudProvider.DEFAULT)
    val provider: StateFlow<CloudProvider> = _provider.asStateFlow()
    private var model = DEFAULT_MODEL
    private var consentGeneration = 0L
    private val inFlight = mutableSetOf<Job>()

    /**
     * Held while the gate, vendor and model are read or changed together, so a request can never
     * pass the check under one vendor's consent and then be built for another vendor that was
     * selected in between.
     */
    private val lock = Any()

    /**
     * Switches vendor. A different vendor **disables** the assistant and resets the model to that
     * vendor's default: the consent on record was for the previous vendor. Choosing the current
     * vendor again changes nothing.
     */
    fun selectProvider(next: CloudProvider): Unit = synchronized(lock) {
        if (next == _provider.value) return
        revokeConsent()
        _provider.value = next
        model = next.defaultAssistantModel
    }

    fun enable(key: String, modelId: String): Result<Unit> = synchronized(lock) {
        runCatching {
            revokeConsent()
            val vendor = _provider.value
            require(modelId.isNotBlank()) { "Enter a model ID" }
            if (key.isNotBlank()) keys.put(vendor.keyEntry, key.trim())
            check(!keys.get(vendor.keyEntry).isNullOrBlank()) { "Enter an ${vendor.displayName} API key" }
            model = modelId.trim()
            _enabled.value = true
        }
    }

    fun disable(): Unit = synchronized(lock) {
        revokeConsent()
    }

    override suspend fun complete(request: LlmRequest): LlmResponse = supervisorScope {
        val (generator, generation) = active()
        val call = async(requestConsent(generation), start = CoroutineStart.LAZY) {
            generator.complete(request)
        }
        register(call, generation)
        try {
            call.await()
        } catch (cancelled: CancellationException) {
            checkConsent(generation)
            throw cancelled
        } finally {
            unregister(call)
        }
    }

    override fun stream(request: LlmRequest): Flow<LlmDelta> {
        val (generator, generation) = active()
        return channelFlow {
            supervisorScope {
                val call = async(requestConsent(generation), start = CoroutineStart.LAZY) {
                    generator.stream(request).collect { send(it) }
                }
                register(call, generation)
                try {
                    call.await()
                } catch (cancelled: CancellationException) {
                    checkConsent(generation)
                    throw cancelled
                } finally {
                    unregister(call)
                }
            }
        }
    }

    private fun active(): Pair<TextGenerator, Long> {
        val (vendor, chosenModel, generation) = synchronized(lock) {
            check(enabled.value) { "The cloud assistant is disabled" }
            Triple(_provider.value, model, consentGeneration)
        }
        val key = keys.get(vendor.keyEntry)
        check(!key.isNullOrBlank()) { "Configure an ${vendor.displayName} API key in assistant settings" }
        return factory(vendor, key, chosenModel) to generation
    }

    /**
     * Register the pending call under the same lock as a vendor switch.
     * Await starts the lazy call after this lock has been released.
     */
    private fun register(call: Job, generation: Long): Unit = synchronized(lock) {
        checkConsentLocked(generation)
        inFlight += call
    }

    private fun requestConsent(generation: Long) = CloudRequestConsent { enqueue ->
        synchronized(lock) {
            checkConsentLocked(generation)
            enqueue()
        }
    }

    private fun unregister(call: Job): Unit = synchronized(lock) {
        inFlight -= call
    }

    private fun revokeConsent() {
        _enabled.value = false
        consentGeneration++
        inFlight.toList().forEach { it.cancel() }
    }

    private fun checkConsent(generation: Long): Unit = synchronized(lock) {
        checkConsentLocked(generation)
    }

    private fun checkConsentLocked(generation: Long) {
        check(_enabled.value && consentGeneration == generation) { "The cloud assistant is disabled" }
    }

    /**
     * Reported without consulting [enabled]: capabilities describe what the provider *is*, not
     * whether it may currently be used, and a disabled assistant is not an on-device one.
     */
    override val capabilities = LlmCapabilities(
        streaming = true,
        onDevice = false,
        maxContextTokens = 1_000_000,
    )

    companion object {
        /** The default vendor's default model. */
        val DEFAULT_MODEL = CloudProvider.DEFAULT.defaultAssistantModel
    }
}
