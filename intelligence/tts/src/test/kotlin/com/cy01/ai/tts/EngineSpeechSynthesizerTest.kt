package com.cy01.ai.tts

import com.cy01.ai.VoiceSpec
import com.cy01.model.Residency
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EngineSpeechSynthesizerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val voice = VoiceSpec(languageTag = "en-AU")

    @Test
    fun `emits the rendered audio as chunks in order`() = runTest {
        val samples = ShortArray(1100) { it.toShort() }
        val engine = FakeTtsEngine(wav(samples, sampleRateHz = 24_000))
        val synthesizer = synthesizer(engine, chunkSamples = 512)

        val chunks = synthesizer.synthesize("hello", voice).toList()

        assertEquals(listOf(512, 512, 76), chunks.map { it.samples.size })
        val reassembled = chunks.fold(ShortArray(0)) { acc, chunk -> acc + chunk.samples }
        assertTrue(samples.contentEquals(reassembled))
    }

    /**
     * The engine's own rate is carried through rather than resampled to 16 kHz:
     * that constant describes the glasses' microphone, which is an input
     * constraint. Downsampling playback to match it would only lose quality.
     */
    @Test
    fun `carries the engine sample rate rather than forcing 16 kHz`() = runTest {
        val engine = FakeTtsEngine(wav(ShortArray(64), sampleRateHz = 22_050))

        val chunk = synthesizer(engine).synthesize("hello", voice).toList().single()

        assertEquals(22_050, chunk.sampleRateHz)
        assertEquals(1, chunk.channels)
    }

    @Test
    fun `synthesised audio is tagged on-device only`() = runTest {
        val engine = FakeTtsEngine(wav(ShortArray(32), sampleRateHz = 24_000))

        val chunk = synthesizer(engine).synthesize("hello", voice).toList().single()

        assertEquals(Residency.ON_DEVICE_ONLY, chunk.provenance.residency)
    }

    @Test
    fun `an engine that never becomes ready fails typed`() = runTest {
        val engine = FakeTtsEngine(
            wavBytes = ByteArray(0),
            readyResult = Result.failure(TtsFailure.EngineUnavailable("init status -1")),
        )

        val failure = runCatching { synthesizer(engine).synthesize("hello", voice).toList() }

        assertTrue(failure.exceptionOrNull() is TtsFailure.EngineUnavailable)
    }

    @Test
    fun `preflight reports an unavailable engine without rendering`() = runTest {
        val engine = FakeTtsEngine(
            wavBytes = ByteArray(0),
            readyResult = Result.failure(TtsFailure.EngineUnavailable("init status -1")),
        )

        val result = synthesizer(engine).check(voice)

        assertTrue(result.exceptionOrNull() is TtsFailure.EngineUnavailable)
        assertEquals(0, engine.synthesizeCalls)
    }

    @Test
    fun `a rendering failure surfaces as a typed failure`() = runTest {
        val engine = FakeTtsEngine(
            wavBytes = ByteArray(0),
            synthesizeResult = Result.failure(TtsFailure.LanguageUnsupported("en-AU")),
        )

        val failure = runCatching { synthesizer(engine).synthesize("hello", voice).toList() }

        assertTrue(failure.exceptionOrNull() is TtsFailure.LanguageUnsupported)
    }

    @Test
    fun `unreadable output surfaces as a typed failure rather than a parse error`() = runTest {
        val engine = FakeTtsEngine("not a wav file".toByteArray())

        val failure = runCatching { synthesizer(engine).synthesize("hello", voice).toList() }

        assertTrue(failure.exceptionOrNull() is TtsFailure.OutputUnreadable)
    }

    @Test
    fun `stereo output is rejected with a typed failure`() = runTest {
        val engine = FakeTtsEngine(wav(ShortArray(64), sampleRateHz = 24_000, channels = 2))

        val failure = runCatching { synthesizer(engine).synthesize("hello", voice).toList() }

        assertTrue(failure.exceptionOrNull() is TtsFailure.SynthesisFailed)
    }

    /** An abandoned utterance must not leave rendered speech in the cache. */
    @Test
    fun `the rendered file is deleted once the stream completes`() = runTest {
        val directory = temporaryFolder.newFolder("tts")
        val engine = FakeTtsEngine(wav(ShortArray(64), sampleRateHz = 24_000))

        EngineSpeechSynthesizer(engine, directory).synthesize("hello", voice).toList()

        assertFalse(directory.listFiles().orEmpty().any { it.extension == "wav" })
    }

    @Test
    fun `the rendered file is deleted even when rendering fails`() = runTest {
        val directory = temporaryFolder.newFolder("tts-failure")
        val engine = FakeTtsEngine("not a wav file".toByteArray())

        runCatching {
            EngineSpeechSynthesizer(engine, directory).synthesize("hello", voice).toList()
        }

        assertFalse(directory.listFiles().orEmpty().any { it.extension == "wav" })
    }

    private fun synthesizer(engine: TtsEngine, chunkSamples: Int = 512) =
        EngineSpeechSynthesizer(
            engine = engine,
            workingDirectory = temporaryFolder.newFolder(),
            chunkSamples = chunkSamples,
        )

    /** A fake that writes canned bytes where the real engine would render audio. */
    private class FakeTtsEngine(
        private val wavBytes: ByteArray,
        private val readyResult: Result<Unit> = Result.success(Unit),
        private val synthesizeResult: Result<Unit> = Result.success(Unit),
    ) : TtsEngine {
        var shutdownCount = 0
            private set
        var synthesizeCalls = 0
            private set

        override suspend fun prepare(voice: VoiceSpec): Result<Unit> = readyResult

        override suspend fun synthesizeToFile(
            text: String,
            voice: VoiceSpec,
            destination: File,
        ): Result<Unit> {
            synthesizeCalls++
            if (synthesizeResult.isSuccess) destination.writeBytes(wavBytes)
            return synthesizeResult
        }

        override fun shutdown() {
            shutdownCount++
        }
    }

    private fun wav(samples: ShortArray, sampleRateHz: Int, channels: Int = 1): ByteArray {
        val dataBytes = samples.size * 2
        val out = ByteArrayOutputStream()

        fun int(value: Int) = out.write(
            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array(),
        )

        fun short(value: Int) = out.write(
            ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value.toShort()).array(),
        )

        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        int(36 + dataBytes)
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        int(16)
        short(1) // uncompressed PCM
        short(channels)
        int(sampleRateHz)
        int(sampleRateHz * channels * 2) // byte rate
        short(channels * 2) // block align
        short(16) // bits per sample
        out.write("data".toByteArray(Charsets.US_ASCII))
        int(dataBytes)
        val body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { body.putShort(it) }
        out.write(body.array())
        return out.toByteArray()
    }
}
