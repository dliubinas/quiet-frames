package com.cy01.ai.ondevice

import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import com.cy01.model.Residency
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks model identity, engine lifetime, ordered delivery to a slow collector,
 * typed failures and the sample-rate guard. [SherpaEngine] owns the windowing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SherpaSpeechRecognizerLifecycleTest {

    private fun pcm(samples: Int) =
        PcmChunk(ShortArray(samples), provenance = Provenance(CaptureOrigin.AMBIENT, capturedAtEpochMs = 0L))

    private fun recognizer(
        engine: SherpaEngine,
        loader: SherpaModelLoader = FakeLoader(FakeHandle { engine }),
        dispatcher: TestDispatcher,
    ) = SherpaSpeechRecognizer(
        modelDir = File("unused-because-fake-loader"),
        loader = loader,
        dispatcher = dispatcher,
    )

    @Test
    fun `every final carries on-device provenance and a non-negative engine latency`() = runTest {
        val engine = ScriptedEngine(onFlush = { listOf(SherpaSegment(floatArrayOf(1f), 0L)) })
        val recognizer = recognizer(engine, dispatcher = StandardTestDispatcher(testScheduler))

        val chunk = recognizer.transcribe(flow { emit(pcm(1600)) }).toList().single()

        val provenance = chunk.provenance!!
        assertEquals("sherpa-onnx", provenance.providerId)
        assertEquals(SherpaVadSettings.MODEL_ID, provenance.modelId)
        assertEquals(Residency.ON_DEVICE_ONLY, provenance.residency)
        assertTrue("engine time is recorded, never negative", provenance.latencyMs >= 0)
        assertTrue(chunk.isFinal)
    }

    @Test
    fun `mismatched sample rate is rejected rather than silently mis-recognised`() = runTest {
        val recognizer = recognizer(ScriptedEngine(), dispatcher = StandardTestDispatcher(testScheduler))
        val badChunk = PcmChunk(
            samples = shortArrayOf(1, 2, 3),
            sampleRateHz = 8000,
            provenance = Provenance(CaptureOrigin.AMBIENT, 0L),
        )

        var threw = false
        try {
            recognizer.transcribe(flow { emit(badChunk) }).toList()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun `missing model surfaces as a typed AsrException, not a crash`() = runTest {
        val loader = FakeLoader(failure = AsrException.ModelNotFound(File("nope")))
        val recognizer = recognizer(ScriptedEngine(), loader = loader, dispatcher = StandardTestDispatcher(testScheduler))

        var caught: AsrException? = null
        recognizer.transcribe(flow { emit(pcm(1600)) })
            .catch { failure -> caught = failure as? AsrException ?: throw failure }
            .toList()

        assertTrue(caught is AsrException.ModelNotFound)
    }

    @Test
    fun `model is loaded once and reused across transcribe calls`() = runTest {
        val loader = FakeLoader(FakeHandle { ScriptedEngine(onFlush = { listOf(SherpaSegment(floatArrayOf(1f), 0)) }) })
        val recognizer = recognizer(ScriptedEngine(), loader = loader, dispatcher = StandardTestDispatcher(testScheduler))

        recognizer.transcribe(flow { emit(pcm(1600)) }).toList()
        recognizer.transcribe(flow { emit(pcm(1600)) }).toList()

        assertEquals(1, loader.loadCount)
    }

    @Test
    fun `each transcribe call gets its own engine session and closes it`() = runTest {
        val engines = mutableListOf<ScriptedEngine>()
        val handle = FakeHandle {
            ScriptedEngine(onFlush = { listOf(SherpaSegment(floatArrayOf(1f), 0)) }).also { engines += it }
        }
        val recognizer = recognizer(ScriptedEngine(), loader = FakeLoader(handle), dispatcher = StandardTestDispatcher(testScheduler))

        recognizer.transcribe(flow { emit(pcm(1600)) }).toList()
        recognizer.transcribe(flow { emit(pcm(1600)) }).toList()

        assertEquals(2, engines.size)
        assertTrue(engines.all { it.closed })
    }

    @Test
    fun `closing the recognizer releases the model and rejects further use`() = runTest {
        val handle = FakeHandle { ScriptedEngine() }
        val recognizer = recognizer(ScriptedEngine(), loader = FakeLoader(handle), dispatcher = StandardTestDispatcher(testScheduler))

        recognizer.transcribe(flow { }).toList()
        recognizer.close()
        assertTrue(handle.closed)

        var caught: AsrException? = null
        recognizer.transcribe(flow { })
            .catch { failure -> caught = failure as? AsrException ?: throw failure }
            .toList()

        assertTrue(caught is AsrException.RecognizerClosed)
    }

    @Test
    fun `closing while a transcription is active defers model release until cleanup`() = runTest {
        val handle = FakeHandle { ScriptedEngine() }
        val recognizer = recognizer(ScriptedEngine(), loader = FakeLoader(handle), dispatcher = StandardTestDispatcher(testScheduler))
        val keepAudioOpen = CompletableDeferred<Unit>()

        val job = launch { recognizer.transcribe(flow { keepAudioOpen.await() }).collect() }
        runCurrent()

        recognizer.close()
        assertFalse("an active session still owns the model", handle.closed)

        job.cancelAndJoin()
        assertTrue("the model closes after the active session cleans up", handle.closed)
    }

    @Test
    fun `a slow collector still receives every final in order`() = runTest {
        val engine = ScriptedEngine(
            onAccept = {
                listOf(SherpaSegment(floatArrayOf(1f), 0L), SherpaSegment(floatArrayOf(2f), 1599L))
            },
            text = { samples -> if (samples[0] == 1f) "one" else "two" },
        )
        val recognizer = recognizer(engine, dispatcher = StandardTestDispatcher(testScheduler))

        val received = mutableListOf<String>()
        recognizer.transcribe(flow { emit(pcm(1600)) }).collect {
            delay(50)
            received += it.text
        }

        assertEquals(listOf("one", "two"), received)
    }

    private class ScriptedEngine(
        private val onAccept: (ShortArray) -> List<SherpaSegment> = { emptyList() },
        private val onFlush: () -> List<SherpaSegment> = { emptyList() },
        private val text: (FloatArray) -> String = { "text" },
    ) : SherpaEngine {
        var decoded = 0
        var closed = false

        override fun accept(samples: ShortArray) = onAccept(samples)
        override fun flush() = onFlush()
        override fun decode(samples: FloatArray): String {
            decoded++
            return text(samples)
        }
        override fun close() {
            closed = true
        }
    }

    private class FakeHandle(private val engineFactory: () -> SherpaEngine) : SherpaModelHandle {
        var closed = false
            private set

        override fun newEngine(): SherpaEngine = engineFactory()
        override fun close() {
            closed = true
        }
    }

    private class FakeLoader(
        private val handle: SherpaModelHandle? = null,
        private val failure: AsrException? = null,
    ) : SherpaModelLoader {
        var loadCount = 0
            private set

        override fun load(modelDir: File): SherpaModelHandle {
            loadCount++
            failure?.let { throw it }
            return handle ?: error("no handle and no failure configured")
        }
    }
}
