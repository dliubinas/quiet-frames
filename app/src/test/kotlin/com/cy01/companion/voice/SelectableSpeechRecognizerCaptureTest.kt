package com.cy01.companion.voice

import com.cy01.ai.AsrCapabilities
import com.cy01.ai.SpeechRecognizer
import com.cy01.ai.TranscriptChunk
import com.cy01.model.PcmChunk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * An in-flight capture keeps its original engine. A new capture uses the
 * current engine selection.
 */
class SelectableSpeechRecognizerCaptureTest {

    private class RecordingRecognizer(private val name: String) : SpeechRecognizer {
        override val capabilities = AsrCapabilities(setOf("en"), streaming = false, diarization = false, onDevice = true)
        val gate = CompletableDeferred<Unit>()
        var started = false
            private set

        override fun transcribe(audio: Flow<PcmChunk>): Flow<TranscriptChunk> = flow {
            started = true
            gate.await()
            emit(TranscriptChunk(name, isFinal = true, startMs = 0, endMs = 1))
        }
    }

    @Test fun `an in-flight capture keeps the engine it started with`() = runTest {
        val vosk = RecordingRecognizer("vosk")
        val parakeet = RecordingRecognizer("parakeet")
        val selected = SelectableSpeechRecognizer(vosk, parakeet, initial = VoiceEngine.VOSK)

        val received = mutableListOf<String>()
        val job = launch { selected.transcribe(flowOf()).collect { received += it.text } }
        runCurrent()

        selected.select(VoiceEngine.PARAKEET)
        vosk.gate.complete(Unit)
        job.join()

        assertEquals(listOf("vosk"), received)
        assertFalse("the newly selected engine must not join the in-flight capture", parakeet.started)
    }
}
