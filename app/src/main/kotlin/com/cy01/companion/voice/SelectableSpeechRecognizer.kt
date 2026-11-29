package com.cy01.companion.voice

import com.cy01.ai.AsrCapabilities
import com.cy01.ai.SpeechRecognizer
import com.cy01.ai.TranscriptChunk
import com.cy01.model.PcmChunk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** Resolves one engine per capture; switching affects the next capture, never an in-flight one. Defaults to Parakeet. */
class SelectableSpeechRecognizer(
    private val vosk: SpeechRecognizer,
    private val parakeet: SpeechRecognizer,
    initial: VoiceEngine = VoiceEngine.PARAKEET,
) : SpeechRecognizer {
    private val selected = MutableStateFlow(initial)
    val activeEngine: StateFlow<VoiceEngine> = selected

    fun select(engine: VoiceEngine) { selected.value = engine }

    private fun current(): SpeechRecognizer = when (selected.value) {
        VoiceEngine.VOSK -> vosk
        VoiceEngine.PARAKEET -> parakeet
    }

    override val capabilities: AsrCapabilities get() = current().capabilities

    override fun transcribe(audio: Flow<PcmChunk>): Flow<TranscriptChunk> = flow {
        emitAll(current().transcribe(audio))
    }
}
