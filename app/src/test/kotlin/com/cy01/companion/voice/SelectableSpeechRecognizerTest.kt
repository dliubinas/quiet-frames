package com.cy01.companion.voice

import com.cy01.ai.AsrCapabilities
import com.cy01.ai.SpeechRecognizer
import com.cy01.ai.TranscriptChunk
import com.cy01.model.PcmChunk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class SelectableSpeechRecognizerTest {
    private fun fake(name: String) = object : SpeechRecognizer {
        override val capabilities = AsrCapabilities(setOf("en"), false, false, true)
        override fun transcribe(audio: Flow<PcmChunk>): Flow<TranscriptChunk> =
            flowOf(TranscriptChunk(name, true, 0, 1))
    }

    @Test fun `Parakeet is default and owner choice applies to the next capture`() = runTest {
        val selected = SelectableSpeechRecognizer(fake("vosk"), fake("parakeet"))
        val pending = selected.transcribe(flowOf())
        assertEquals("parakeet", pending.toList().single().text)
        selected.select(VoiceEngine.VOSK)
        assertEquals("vosk", selected.transcribe(flowOf()).toList().single().text)
        selected.select(VoiceEngine.PARAKEET)
        assertEquals("parakeet", selected.transcribe(flowOf()).toList().single().text)
    }
}
