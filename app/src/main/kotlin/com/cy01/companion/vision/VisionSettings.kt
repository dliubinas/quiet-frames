package com.cy01.companion.vision

import com.cy01.ai.CloudRequestConsent
import com.cy01.ai.ImageUnderstanding
import com.cy01.ai.VisionResponse
import com.cy01.companion.cloud.CloudProvider
import com.cy01.data.settings.ApiKeyStore
import com.cy01.model.ImageRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Credentials stay encrypted; upload permission is deliberately process-local and off at startup.
 *
 * The vendor is chosen independently of the assistant's, and changing it closes the gate, for
 * the same reason as [com.cy01.companion.assistant.AssistantSettings.selectProvider]: consent was
 * given for a named vendor. Keys live under [CloudProvider.keyEntry], shared with the assistant
 * only when both use the same vendor.
 */
class VisionSettings(
    private val keys: ApiKeyStore,
    private val factory: (CloudProvider, String, String) -> ImageUnderstanding,
) : ImageUnderstanding {

    /** One factory for every vendor: the shape the gate's tests use, where the vendor doesn't matter. */
    constructor(keys: ApiKeyStore, provider: (String, String) -> ImageUnderstanding) :
        this(keys, { _: CloudProvider, key: String, model: String -> provider(key, model) })

    private val _enabled = MutableStateFlow(false)
    val enabled = _enabled.asStateFlow()
    private val _provider = MutableStateFlow(CloudProvider.DEFAULT)
    val provider: StateFlow<CloudProvider> = _provider.asStateFlow()
    private var model = DEFAULT_MODEL
    private var consentGeneration = 0L
    private val inFlight = mutableSetOf<Job>()

    /** Held while the gate, vendor and model are read or changed together; see `AssistantSettings`. */
    private val lock = Any()

    /** A different vendor **disables** cloud narration and resets the model to that vendor's default. */
    fun selectProvider(next: CloudProvider): Unit = synchronized(lock) {
        if (next == _provider.value) return
        revokeConsent()
        _provider.value = next
        model = next.defaultVisionModel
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

    override suspend fun describe(image: ImageRef, prompt: String): VisionResponse = supervisorScope {
        val (vendor, chosenModel, generation) = synchronized(lock) {
            check(enabled.value) { "Cloud scene narration is disabled" }
            Triple(_provider.value, model, consentGeneration)
        }
        val key = keys.get(vendor.keyEntry)
        check(!key.isNullOrBlank()) { "Configure an ${vendor.displayName} API key in Vision settings" }
        val understanding = factory(vendor, key, chosenModel)
        val consent = CloudRequestConsent { enqueue ->
            synchronized(lock) {
                checkConsentLocked(generation)
                enqueue()
            }
        }
        val call = async(consent, start = CoroutineStart.LAZY) { understanding.describe(image, prompt) }
        synchronized(lock) {
            checkConsentLocked(generation)
            inFlight += call
        }
        try {
            call.await()
        } catch (cancelled: CancellationException) {
            synchronized(lock) {
                checkConsentLocked(generation)
            }
            throw cancelled
        } finally {
            synchronized(lock) { inFlight -= call }
        }
    }

    /** A switch cancels pending calls under the consent lock; the lock never spans network I/O. */
    private fun revokeConsent() {
        _enabled.value = false
        consentGeneration++
        inFlight.toList().forEach { it.cancel() }
    }

    private fun checkConsentLocked(generation: Long) {
        check(_enabled.value && consentGeneration == generation) { "Cloud scene narration is disabled" }
    }

    companion object {
        /** The default vendor's default model. */
        val DEFAULT_MODEL = CloudProvider.DEFAULT.defaultVisionModel
    }
}
