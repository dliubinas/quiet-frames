package com.cy01.companion.fake

import com.cy01.ai.AsrCapabilities
import com.cy01.ai.SpeechRecognizer
import com.cy01.ai.TranscriptChunk
import com.cy01.model.PcmChunk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * A scriptable [SpeechRecognizer] for the voice screens: it ignores the audio
 * content and emits a rotating script of transcript chunks, paced by the
 * audio chunks it receives rather than by its own timer.
 *
 * Pacing from the audio is deliberate: one clock drives the whole pipeline in
 * tests (the fake microphone's `delay`s advance the same virtual scheduler),
 * and if the microphone stops, transcripts stop with it — the cancellation
 * behaviour the real recogniser will inherit from the same contract.
 *
 * @param script the chunks to emit, in order, looping; each entry takes
 *   [audioChunksPerTranscript] audio chunks to arrive.
 */
class FakeSpeechRecognizer(
    private val script: List<TranscriptChunk> = DEFAULT_SCRIPT,
    private val audioChunksPerTranscript: Int = DEFAULT_AUDIO_CHUNKS_PER_TRANSCRIPT,
) : SpeechRecognizer {

    override val capabilities: AsrCapabilities = AsrCapabilities(
        languages = setOf("en"),
        streaming = true,
        diarization = false,
        onDevice = true,
    )

    override fun transcribe(audio: Flow<PcmChunk>): Flow<TranscriptChunk> = flow {
        var audioChunks = 0
        audio.collect { chunk ->
            audioChunks++
            val position = audioChunks % audioChunksPerTranscript
            val index = (audioChunks - 1) / audioChunksPerTranscript
            val entry = script.getOrNull(index % script.size) ?: return@collect
            if (position == audioChunksPerTranscript - 1) {
                emit(entry)
            }
        }
    }

    private companion object {
        /**
         * The honest default: the fake says it is a fake, so nobody mistakes
         * scripted output for recognition.
         */
        val DEFAULT_SCRIPT = listOf(
            TranscriptChunk(text = "Voice mode is running against a fake microphone…", isFinal = false, startMs = 0, endMs = 0),
            TranscriptChunk(
                text = "Voice mode is running against a fake microphone. No hardware is connected in this build.",
                isFinal = true,
                startMs = 0,
                endMs = 0,
            ),
        )

        /** One transcript every ~2 s at the fake microphone's 100 ms cadence. */
        const val DEFAULT_AUDIO_CHUNKS_PER_TRANSCRIPT = 20
    }
}
