package com.cy01.ai.ondevice

import com.cy01.ai.TranscriptChunk
import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoskSpeechRecognizerTest {

    private fun pcm(vararg samples: Short) = PcmChunk(
        samples = samples,
        provenance = Provenance(CaptureOrigin.AMBIENT, capturedAtEpochMs = 0L),
    )

    // 100ms of audio at 16kHz = 1600 samples.
    private fun frame(fill: Short = 1): ShortArray = ShortArray(1600) { fill }

    @Test
    fun `emits partial then final transcripts with millisecond timestamps`() = runTest {
        val engine = ScriptedEngine(
            steps = listOf(
                EngineStep(finalReady = false, partial = "hel"),
                EngineStep(finalReady = true, result = "hello"),
            )
        )
        val loader = FakeModelLoader(FakeModelHandle { engine })
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("irrelevant-because-fake-loader"),
            languages = setOf("en-US"),
            modelLoader = loader,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        val audio = flow {
            emit(pcm(*frame()))
            emit(pcm(*frame()))
        }

        val chunks = recognizer.transcribe(audio).toList()

        assertEquals(
            listOf(
                TranscriptChunk(text = "hel", isFinal = false, startMs = 0L, endMs = 100L),
                TranscriptChunk(text = "hello", isFinal = true, startMs = 0L, endMs = 200L),
            ),
            chunks.map { it.copy(provenance = null) },
        )
        assertTrue(chunks.all { it.provenance?.providerId == "vosk" && it.provenance?.modelId == "vosk-owner-imported" })
        assertTrue("recognizer must be closed once the stream completes", engine.closed)
    }

    @Test
    fun `flushes a trailing partial as final when the input stream ends`() = runTest {
        val engine = ScriptedEngine(
            steps = listOf(EngineStep(finalReady = false, partial = "unfinished")),
            finalTranscript = "unfinished tail",
        )
        val loader = FakeModelLoader(FakeModelHandle { engine })
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("x"),
            languages = setOf("en-US"),
            modelLoader = loader,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        val chunks = recognizer.transcribe(flow { emit(pcm(*frame())) }).toList()

        assertEquals(2, chunks.size)
        assertEquals(TranscriptChunk("unfinished", false, 0L, 100L), chunks[0].copy(provenance = null))
        assertEquals(TranscriptChunk("unfinished tail", true, 0L, 100L), chunks[1].copy(provenance = null))
        assertTrue(engine.closed)
    }

    @Test
    fun `empty partial and final results are not emitted`() = runTest {
        val engine = ScriptedEngine(
            steps = listOf(EngineStep(finalReady = false, partial = "")),
            finalTranscript = "",
        )
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("x"),
            languages = setOf("en-US"),
            modelLoader = FakeModelLoader(FakeModelHandle { engine }),
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        val chunks = recognizer.transcribe(flow { emit(pcm(*frame())) }).toList()

        assertTrue(chunks.isEmpty())
    }

    @Test
    fun `missing model surfaces as a typed AsrException, not a crash`() = runTest {
        val loader = FakeModelLoader(handleOrNull = null, exceptionToThrow = AsrException.ModelNotFound(File("nope")))
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("nope"),
            languages = setOf("en-US"),
            modelLoader = loader,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        var caught: AsrException? = null
        recognizer.transcribe(flow { emit(pcm(*frame())) })
            .catch { e -> caught = e as? AsrException ?: throw e }
            .toList()

        assertTrue(caught is AsrException.ModelNotFound)
    }

    @Test
    fun `model is loaded once and reused across multiple transcribe calls`() = runTest {
        var loadCount = 0
        val loader = object : VoskModelLoader {
            override fun load(modelDir: File): VoskModelHandle {
                loadCount++
                return FakeModelHandle { ScriptedEngine(steps = listOf(EngineStep(finalReady = true, result = "hi"))) }
            }
        }
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("x"),
            languages = setOf("en-US"),
            modelLoader = loader,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        recognizer.transcribe(flow { emit(pcm(*frame())) }).toList()
        recognizer.transcribe(flow { emit(pcm(*frame())) }).toList()

        assertEquals(1, loadCount)
    }

    @Test
    fun `each transcribe call gets its own recognizer session`() = runTest {
        val createdEngines = mutableListOf<ScriptedEngine>()
        val handle = FakeModelHandle {
            ScriptedEngine(steps = listOf(EngineStep(finalReady = true, result = "hi"))).also { createdEngines += it }
        }
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("x"),
            languages = setOf("en-US"),
            modelLoader = FakeModelLoader(handle),
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        recognizer.transcribe(flow { emit(pcm(*frame())) }).toList()
        recognizer.transcribe(flow { emit(pcm(*frame())) }).toList()

        assertEquals(2, createdEngines.size)
        assertTrue(createdEngines.all { it.closed })
    }

    @Test
    fun `cancelling the collector still closes the recognizer engine`() = runTest {
        val engine = ScriptedEngine(steps = List(10) { EngineStep(finalReady = false, partial = "p$it") })
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("x"),
            languages = setOf("en-US"),
            modelLoader = FakeModelLoader(FakeModelHandle { engine }),
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        val neverEndingAudio = flow<PcmChunk> {
            while (true) {
                emit(pcm(*frame()))
            }
        }

        var seen = 0
        try {
            recognizer.transcribe(neverEndingAudio).collect {
                seen++
                if (seen == 3) throw CancellationException("test done")
            }
            fail("expected cancellation to propagate")
        } catch (e: CancellationException) {
            // expected
        }

        assertTrue(seen >= 3)
        assertTrue("engine must be closed even though the collector cancelled mid-stream", engine.closed)
    }

    @Test
    fun `closing the recognizer releases the model and rejects further use`() = runTest {
        val handle = FakeModelHandle { ScriptedEngine(steps = emptyList()) }
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("x"),
            languages = setOf("en-US"),
            modelLoader = FakeModelLoader(handle),
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        // Force the model to load once.
        recognizer.transcribe(flow { }).toList()
        recognizer.close()

        assertTrue(handle.closed)

        var caught: AsrException? = null
        recognizer.transcribe(flow { })
            .catch { e -> caught = e as? AsrException ?: throw e }
            .toList()
        assertTrue(caught is AsrException.RecognizerClosed)
    }

    @Test
    fun `closing while a transcription is active defers model release until cleanup`() = runTest {
        val handle = FakeModelHandle { ScriptedEngine(steps = emptyList()) }
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("x"),
            languages = setOf("en-US"),
            modelLoader = FakeModelLoader(handle),
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        val keepAudioOpen = CompletableDeferred<Unit>()
        val job = launch {
            recognizer.transcribe(flow { keepAudioOpen.await() }).collect()
        }
        runCurrent()

        recognizer.close()
        assertFalse("an active recognizer still owns the model", handle.closed)

        job.cancelAndJoin()
        assertTrue("model closes after the active recognizer cleans up", handle.closed)
    }

    @Test
    fun `native model linkage failure is surfaced as a typed model error`() = runTest {
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("x"),
            languages = setOf("en-US"),
            modelLoader = object : VoskModelLoader {
                override fun load(modelDir: File): VoskModelHandle = throw UnsatisfiedLinkError("missing vosk JNI")
            },
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        var caught: AsrException? = null
        recognizer.transcribe(flow { emit(pcm(*frame())) })
            .catch { e -> caught = e as? AsrException ?: throw e }
            .toList()

        assertTrue(caught is AsrException.ModelLoadFailed)
        assertTrue(caught?.cause is UnsatisfiedLinkError)
    }

    @Test
    fun `native recognizer linkage failure is surfaced as a typed creation error`() = runTest {
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("x"),
            languages = setOf("en-US"),
            modelLoader = FakeModelLoader(object : VoskModelHandle {
                override fun newRecognizer(sampleRateHz: Float): VoskRecognizerEngine =
                    throw UnsatisfiedLinkError("missing vosk JNI")
                override fun close() = Unit
            }),
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        var caught: AsrException? = null
        recognizer.transcribe(flow { emit(pcm(*frame())) })
            .catch { e -> caught = e as? AsrException ?: throw e }
            .toList()

        assertTrue(caught is AsrException.RecognizerCreationFailed)
        assertTrue(caught?.cause is UnsatisfiedLinkError)
    }

    @Test
    fun `mismatched sample rate is rejected rather than silently mis-recognised`() = runTest {
        val recognizer = VoskSpeechRecognizer(
            modelDir = File("x"),
            languages = setOf("en-US"),
            modelLoader = FakeModelLoader(FakeModelHandle { ScriptedEngine(steps = emptyList()) }),
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        val badChunk = PcmChunk(
            samples = shortArrayOf(1, 2, 3),
            sampleRateHz = 8000,
            provenance = Provenance(CaptureOrigin.AMBIENT, 0L),
        )

        var threw = false
        try {
            recognizer.transcribe(flow { emit(badChunk) }).toList()
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    // --- fakes -------------------------------------------------------------

    private class EngineStep(
        val finalReady: Boolean,
        val partial: String = "",
        val result: String = "",
    )

    private class ScriptedEngine(
        private val steps: List<EngineStep>,
        private val finalTranscript: String = "",
    ) : VoskRecognizerEngine {
        private val index = AtomicInteger(0)
        private var lastPartial = ""
        private var lastResult = ""
        var closed = false
            private set

        override fun acceptWaveForm(samples: ShortArray, length: Int): Boolean {
            val i = index.getAndIncrement()
            if (i >= steps.size) return false
            val step = steps[i]
            lastPartial = step.partial
            lastResult = if (step.finalReady) """{"text" : "${step.result}"}""" else lastResult
            return step.finalReady
        }

        override fun partialResult(): String = """{"partial" : "$lastPartial"}"""
        override fun result(): String = lastResult
        override fun finalResult(): String = """{"text" : "$finalTranscript"}"""
        override fun close() {
            closed = true
        }
    }

    private class FakeModelHandle(private val engineFactory: () -> VoskRecognizerEngine) : VoskModelHandle {
        var closed = false
            private set

        override fun newRecognizer(sampleRateHz: Float): VoskRecognizerEngine = engineFactory()
        override fun close() {
            closed = true
        }
    }

    private class FakeModelLoader(
        private val handleOrNull: VoskModelHandle?,
        private val exceptionToThrow: AsrException? = null,
    ) : VoskModelLoader {
        override fun load(modelDir: File): VoskModelHandle =
            handleOrNull ?: throw (exceptionToThrow ?: error("no handle and no exception configured"))
    }
}
