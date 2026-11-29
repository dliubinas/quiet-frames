package com.cy01.companion.vision

import com.cy01.ai.ImageUnderstanding
import com.cy01.ai.SpeechPreflight
import com.cy01.ai.SpeechSynthesizer
import com.cy01.ai.VoiceSpec
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.GestureRouter
import com.cy01.link.MediaControlIntent
import com.cy01.link.SpeakerSink
import com.cy01.model.CaptureOrigin
import com.cy01.model.ImageRef
import com.cy01.model.Provenance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

data class SavedPhotoAnswer(val description: String, val provenance: com.cy01.ai.AiProvenance,
    val completedAt: Long, val save: com.cy01.companion.assistant.AnswerSave, val turnId: Long? = null)

sealed interface VisionNarrationState {
    data object Idle : VisionNarrationState
    data object LocalPreviewArmed : VisionNarrationState
    data class LocalPreview(val photoId: Int, val jpeg: ByteArray) : VisionNarrationState
    data class AssemblingThumbnail(val photoId: Int, val fragmentsReceived: Int) : VisionNarrationState
    data class AnalyzingScene(val photoId: Int, val image: ImageRef) : VisionNarrationState
    data class Narrating(val photoId: Int, val description: String) : VisionNarrationState
    data class Completed(val photoId: Int, val description: String) : VisionNarrationState
    data class Failed(
        val photoId: Int?,
        val reason: String,
        val description: String? = null,
    ) : VisionNarrationState
}

/**
 * App-layer orchestration for the BLE thumbnail -> scene description -> speaker path.
 *
 * Device access stays behind [Cy01Session]: requests are risk-typed, responses arrive as
 * CRC-checked frames, and the fragment chase is bounded by local state. Keeping this class in
 * `:app` also preserves the module rule that `:core:link` must not depend on AI providers.
 */
class VisionNarrationPipeline(
    private val gestureRouter: GestureRouter,
    private val session: Cy01Session,
    private val imageUnderstanding: ImageUnderstanding,
    private val speechPreflight: SpeechPreflight,
    private val speechSynthesizer: SpeechSynthesizer,
    private val speakerSink: SpeakerSink,
    private val voiceSpec: VoiceSpec = VoiceSpec(languageTag = "en-US"),
    private val prompt: String = DEFAULT_SCENE_NARRATION_PROMPT,
    private val scope: CoroutineScope,
    private val timeProvider: () -> Long = System::currentTimeMillis,
    private val captureAllowed: () -> Boolean = { true },
    private val saveAnswer: suspend (Int, ImageRef, String, com.cy01.ai.VisionResponse, Long, Long) -> Long? = { _, _, _, _, _, _ -> null },
) {
    private val _answer = MutableStateFlow<SavedPhotoAnswer?>(null)
    val answer = _answer.asStateFlow()
    private val _state = MutableStateFlow<VisionNarrationState>(VisionNarrationState.Idle)
    val state: StateFlow<VisionNarrationState> = _state.asStateFlow()

    private val thumbnailChase = ThumbnailFragmentChase(session, scope)
    private var expectedPhotoId: Int? = null
    private var generation = 0L
    private var processingJob: Job? = null
    private var deadlineJob: Job? = null
    private var localPreview = false
    private var visionRetrieving = false
    private val operationJobs = com.cy01.companion.shell.OperationJobs()
    val busy = kotlinx.coroutines.flow.combine(operationJobs.busy, thumbnailChase.busy) { work, chase -> work || chase }
    var startsAllowed: () -> Boolean = { true }
    private val _uploadProvider = MutableStateFlow<String?>(null)
    val uploadProvider = _uploadProvider.asStateFlow()
    private val _uploads = MutableStateFlow<Map<Long, String>>(emptyMap())
    val uploads = _uploads.asStateFlow()
    var providerName: () -> String = { "the selected image provider" }

    suspend fun cancelAndJoin() {
        if (isActive() || operationJobs.busy.value) cancel()
        thumbnailChase.cancelAndJoin()
        operationJobs.cancelAndJoin()
    }

    /** One foreground opt-in, consumed by the next recognition report. No capture write. */
    fun armLocalPreview() {
        if (!startsAllowed()) return
        cancel()
        if (captureAllowed() || session.state.value !is Cy01ConnectionState.Ready) {
            failCapture(null, "Connect glasses and disable cloud narration before local preview")
            return
        }
        _state.value = VisionNarrationState.LocalPreviewArmed
        deadlineJob = operationJobs.launch(scope) {
            delay(60_000L)
            cancel("Local preview expired; arm it again when ready")
        }
    }

    init {
        scope.launch {
            gestureRouter.intents
                .filterIsInstance<MediaControlIntent.TriggerPhotoCapture>()
                .collect { handlePhotoCaptureIntent(it.photoId) }
        }
        scope.launch {
            session.thumbnailFrames.collect(thumbnailChase::onFrame)
        }
        scope.launch {
            session.state.collect { connection ->
                if (connection !is Cy01ConnectionState.Ready && isActive()) {
                    cancel("Glasses disconnected; narration stopped")
                }
            }
        }
    }

    fun handlePhotoCaptureIntent(photoId: Int? = null) {
        if (!startsAllowed()) return
        // A second hardware report must not replace or extend this one-image request.
        if (localPreview && thumbnailChase.active) return
        val localRequested = _state.value is VisionNarrationState.LocalPreviewArmed
        if (visionRetrieving) thumbnailChase.cancel()
        visionRetrieving = false
        processingJob?.cancel()
        deadlineJob?.cancel()
        generation++
        localPreview = localRequested
        if (!localRequested && !captureAllowed()) {
            failCapture(photoId, "Enable cloud scene narration in Vision settings first")
            return
        }
        if (photoId == null || photoId <= 0) {
            expectedPhotoId = null
            _state.value = VisionNarrationState.Failed(
                photoId,
                "A positive recognition photo id is required before thumbnail retrieval",
            )
            return
        }
        expectedPhotoId = photoId
        visionRetrieving = true
        thumbnailChase.start(photoId, object : ThumbnailFragmentChase.Listener {
            override fun progress(photoId: Int, fragmentsReceived: Int) {
                _state.value = VisionNarrationState.AssemblingThumbnail(photoId, fragmentsReceived)
            }
            override fun complete(photoId: Int, jpeg: ByteArray) {
                visionRetrieving = false
                if (localPreview) {
                    _state.value = VisionNarrationState.LocalPreview(photoId, jpeg)
                    return
                }
                val imageRef = ImageRef(
                    bytes = jpeg,
                    mimeType = "image/jpeg",
                    provenance = Provenance(CaptureOrigin.CAPTURED_PHOTO, timeProvider()),
                )
                processImage(photoId, imageRef)
            }
            override fun failed(photoId: Int?, reason: String) {
                visionRetrieving = false
                failCapture(photoId, reason)
            }
        })
    }

    private fun processImage(photoId: Int, image: ImageRef) {
        val previous = processingJob
        previous?.cancel()
        val captureGeneration = generation
        processingJob = operationJobs.launch(scope) {
            previous?.join()
            _answer.value = null
            var description: String? = null
            try {
                withTimeout(NARRATION_TIMEOUT_MS) {
                    speechPreflight.check(voiceSpec).getOrThrow()
                    _uploadProvider.value = providerName()
                    _uploads.value = _uploads.value + (captureGeneration to _uploadProvider.value!!)
                    _state.value = VisionNarrationState.AnalyzingScene(photoId, image)
                    val requestedAt = timeProvider()
                    val payload = image.copy(bytes = image.bytes.copyOf())
                    val frozenPayload = payload.copy(bytes = payload.bytes.copyOf())
                    val response = try { imageUnderstanding.describe(payload, prompt) }
                    finally { _uploads.value = _uploads.value - captureGeneration }
                    coroutineContext.ensureActive()
                    if (generation != captureGeneration) return@withTimeout
                    check(response.description.isNotBlank()) { "Vision provider returned no scene description" }
                    val returnedDescription = response.description
                    description = returnedDescription
                    val completedAt = timeProvider()
                    _answer.value = SavedPhotoAnswer(returnedDescription, response.provenance, completedAt,
                        com.cy01.companion.assistant.AnswerSave.Saving)
                    val saved = try {
                        withTimeout(10_000) { saveAnswer(photoId, frozenPayload, prompt, response, requestedAt, completedAt) }
                    } catch (_: TimeoutCancellationException) { null
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        null
                    }
                    _answer.value = _answer.value?.copy(save = if (saved != null)
                        com.cy01.companion.assistant.AnswerSave.Saved else com.cy01.companion.assistant.AnswerSave.NotSaved,
                        turnId = saved)
                    _state.value = VisionNarrationState.Narrating(photoId, returnedDescription)
                    speakerSink.play(speechSynthesizer.synthesize(returnedDescription, voiceSpec))
                    _state.value = VisionNarrationState.Completed(photoId, returnedDescription)
                }
            } catch (_: TimeoutCancellationException) {
                if (generation == captureGeneration) {
                    failCapture(photoId, "Scene narration timed out", description)
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (generation == captureGeneration) {
                    failCapture(photoId, failure.message ?: "Scene narration failed", description)
                }
            }
        }
        processingJob?.invokeOnCompletion {
            if (_answer.value?.save == com.cy01.companion.assistant.AnswerSave.Saving)
                _answer.value = _answer.value?.copy(save = com.cy01.companion.assistant.AnswerSave.NotSaved)
        }
    }

    private fun failCapture(photoId: Int?, reason: String, description: String? = null) {
        if (visionRetrieving) thumbnailChase.cancel()
        visionRetrieving = false
        deadlineJob?.cancel()
        generation++
        _state.value = VisionNarrationState.Failed(photoId, reason, description)
    }

    fun dismissPreview() {
        if (_state.value is VisionNarrationState.LocalPreview) _state.value = VisionNarrationState.Idle
    }

    fun cancel(reason: String = "Scene narration cancelled") {
        localPreview = false
        processingJob?.cancel()
        failCapture(expectedPhotoId, reason)
    }

    private fun isActive() = when (_state.value) {
        is VisionNarrationState.LocalPreviewArmed,
        is VisionNarrationState.AssemblingThumbnail,
        is VisionNarrationState.AnalyzingScene,
        is VisionNarrationState.Narrating -> true
        else -> false
    }

    companion object {
        const val DEFAULT_SCENE_NARRATION_PROMPT =
            "Describe what you see concisely in one or two sentences for an audio wearer."
        internal const val MAX_FRAGMENT_REQUESTS = ThumbnailFragmentChase.MAX_FRAGMENT_REQUESTS
        internal const val THUMBNAIL_TIMEOUT_MS = ThumbnailFragmentChase.THUMBNAIL_TIMEOUT_MS
        internal const val NARRATION_TIMEOUT_MS = 90_000L
    }
}
