package com.cy01.ai

import com.cy01.model.PcmChunk
import kotlinx.coroutines.flow.Flow

/** A partial or final piece of recognised speech. */
data class TranscriptChunk(
    val text: String,
    val isFinal: Boolean,
    val startMs: Long,
    val endMs: Long,
    val speakerId: String? = null,
    /** The recognizer that produced this chunk; absent only from older fakes and fixtures. */
    val provenance: AiProvenance? = null,
)

data class AsrCapabilities(
    val languages: Set<String>,
    val streaming: Boolean,
    val diarization: Boolean,
    val onDevice: Boolean,
)

/**
 * Speech recognition over the normalised audio stream.
 *
 * **There is deliberately no cloud implementation of this interface, and there
 * should never be one.** That absence — not a runtime flag — is what makes
 * "ambient audio never leaves the phone" a structural property: audio has
 * nowhere to go but an on-device recogniser. Every other AI interface here
 * takes text or a deliberately captured image, never raw audio.
 *
 * Note that Android's platform `SpeechRecognizer` cannot satisfy this contract:
 * it insists on owning the microphone and will not accept a PCM stream. An
 * on-device implementation therefore uses a local recognizer such as Vosk or
 * sherpa-onnx, each receiving only the caller's PCM stream.
 */
interface SpeechRecognizer {
    fun transcribe(audio: Flow<PcmChunk>): Flow<TranscriptChunk>

    val capabilities: AsrCapabilities
}
