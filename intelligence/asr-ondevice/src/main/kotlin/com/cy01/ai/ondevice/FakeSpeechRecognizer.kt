package com.cy01.ai.ondevice

import com.cy01.ai.AsrCapabilities
import com.cy01.ai.SpeechRecognizer
import com.cy01.ai.TranscriptChunk
import com.cy01.model.PcmChunk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * A [SpeechRecognizer] that replays a scripted sequence of transcripts instead
 * of running real recognition.
 *
 * Lives in `src/main`, not `src/test`, because it needs to be constructible
 * from *other* modules — the assistant-loop code that consumes ASR output, and
 * any Compose previews of it, need to build and exercise their pipeline long
 * before a real Vosk model is bundled into any build or device. Depend on
 * `:ai:asr-ondevice` and construct this directly rather than standing up a
 * [VoskSpeechRecognizer] with a fixture model.
 *
 * ### Pairing with the input stream
 *
 * Each element of [script] is emitted after this recognizer has collected one
 * more chunk from the input [PcmChunk] flow — so if a caller feeds audio
 * incrementally, scripted partials/finals surface at roughly the same cadence
 * a real recogniser would produce them. Once the input flow completes, any
 * remaining scripted entries are flushed immediately. That also means a caller
 * that doesn't care about timing (e.g. `emptyFlow()` as input, or a flow that
 * completes immediately) still gets the entire script, all at once, at the end
 * — this class never drops a scripted entry regardless of how much audio it's
 * given.
 */
class FakeSpeechRecognizer(
    private val script: List<TranscriptChunk>,
    override val capabilities: AsrCapabilities = DEFAULT_CAPABILITIES,
) : SpeechRecognizer {

    override fun transcribe(audio: Flow<PcmChunk>): Flow<TranscriptChunk> = flow {
        var nextIndex = 0
        audio.collect {
            if (nextIndex < script.size) {
                emit(script[nextIndex])
                nextIndex++
            }
        }
        while (nextIndex < script.size) {
            emit(script[nextIndex])
            nextIndex++
        }
    }

    companion object {
        val DEFAULT_CAPABILITIES = AsrCapabilities(
            languages = setOf("en-US"),
            streaming = true,
            diarization = false,
            onDevice = true,
        )
    }
}
