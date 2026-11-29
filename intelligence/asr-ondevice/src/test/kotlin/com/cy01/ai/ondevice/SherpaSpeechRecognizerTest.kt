package com.cy01.ai.ondevice

import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SherpaSpeechRecognizerTest {
    private fun pcm(n: Int) = PcmChunk(ShortArray(n), provenance = Provenance(CaptureOrigin.AMBIENT, 0))

    private class FakeEngine(
        val onAccept: (ShortArray) -> List<SherpaSegment>,
        val onFlush: () -> List<SherpaSegment> = { emptyList() },
    ) : SherpaEngine {
        var decoded = 0
        var closed = false
        override fun accept(samples: ShortArray) = onAccept(samples)
        override fun flush() = onFlush()
        override fun decode(samples: FloatArray): String { decoded++; return if (samples[0] == 1f) "hello" else "world" }
        override fun close() { closed = true }
    }

    private class FakeLoader(private val engine: SherpaEngine) : SherpaModelLoader {
        var closed = false
        override fun load(modelDir: File) = object : SherpaModelHandle {
            override fun newEngine() = engine
            override fun close() { closed = true }
        }
    }

    @Test fun `VAD cuts continuous PCM into timestamped finals with Parakeet provenance`() = runTest {
        var feeds = 0
        val engine = FakeEngine(onAccept = {
            feeds++
            if (feeds == 1) emptyList() else listOf(SherpaSegment(FloatArray(800) { 1f }, 800),
                SherpaSegment(FloatArray(800) { 2f }, 2400))
        })
        val recognizer = SherpaSpeechRecognizer(File("unused"), FakeLoader(engine), StandardTestDispatcher(testScheduler))
        val results = recognizer.transcribe(flow { emit(pcm(1600)); emit(pcm(1600)) }).toList()
        assertEquals(listOf("hello", "world"), results.map { it.text })
        assertEquals(listOf(50L, 150L), results.map { it.startMs })
        assertEquals(listOf(100L, 200L), results.map { it.endMs })
        assertTrue(results.all { it.isFinal && it.provenance?.providerId == "sherpa-onnx" &&
            it.provenance?.modelId == SherpaVadSettings.MODEL_ID })
        assertEquals(2, engine.decoded)
        assertTrue(engine.closed)
    }

    @Test fun `flush decodes trailing VAD segment and empty segment is skipped`() = runTest {
        val engine = FakeEngine(onAccept = { listOf(SherpaSegment(floatArrayOf(), 0)) },
            onFlush = { listOf(SherpaSegment(floatArrayOf(1f), 0)) })
        val recognizer = SherpaSpeechRecognizer(File("unused"), FakeLoader(engine), StandardTestDispatcher(testScheduler))
        val result = recognizer.transcribe(flow { emit(pcm(1600)) }).toList()
        assertEquals(1, result.size)
        assertEquals(1, engine.decoded)
        assertEquals(0L, result.single().startMs)
        assertTrue(engine.closed)
    }

    @Test fun `cancellation closes native session and propagates to source`() = runTest {
        val engine = FakeEngine(onAccept = { listOf(SherpaSegment(floatArrayOf(1f), 0)) })
        val loader = FakeLoader(engine)
        val recognizer = SherpaSpeechRecognizer(File("unused"), loader, StandardTestDispatcher(testScheduler))
        var sourceClosed = false
        try {
            recognizer.transcribe(flow {
                try { while (true) emit(pcm(1600)) }
                finally { sourceClosed = true }
            }).collect { throw CancellationException("stop") }
            fail("expected cancellation")
        } catch (_: CancellationException) { }
        assertTrue(sourceClosed)
        assertTrue(engine.closed)
        recognizer.close()
        assertTrue(loader.closed)
    }

    @Test fun `30 second VAD segment is allowed and an oversize segment is rejected`() = runTest {
        val maximum = SherpaVadSettings.MAX_SEGMENT_SAMPLES
        val exact = FakeEngine(onAccept = { listOf(SherpaSegment(FloatArray(maximum) { 1f }, 0)) })
        val recognizer = SherpaSpeechRecognizer(File("unused"), FakeLoader(exact), StandardTestDispatcher(testScheduler))
        assertEquals(1, recognizer.transcribe(flow { emit(pcm(maximum)) }).toList().size)
        val tooLong = FakeEngine(onAccept = { listOf(SherpaSegment(FloatArray(maximum + 1) { 1f }, 0)) })
        val rejecting = SherpaSpeechRecognizer(File("unused"), FakeLoader(tooLong), StandardTestDispatcher(testScheduler))
        try {
            rejecting.transcribe(flow { emit(pcm(maximum + 1)) }).toList()
            fail("expected size guard")
        } catch (_: IllegalArgumentException) { }
        assertTrue(tooLong.closed)
    }
}
