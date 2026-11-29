package com.cy01.ai.ondevice

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.Closeable
import java.io.File

/** The offsets are sample positions in the continuous stream, as returned by Silero VAD. */
internal data class SherpaSegment(val samples: FloatArray, val startSample: Long)

/** Native calls stay behind this seam so stream behavior can be tested on a host JVM. */
internal interface SherpaEngine : Closeable {
    fun accept(samples: ShortArray): List<SherpaSegment>
    fun flush(): List<SherpaSegment>
    fun decode(samples: FloatArray): String
}

internal interface SherpaModelHandle : Closeable {
    fun newEngine(): SherpaEngine
}

internal interface SherpaModelLoader {
    fun load(modelDir: File): SherpaModelHandle
}

/** Fixed on-phone benchmark settings, including 512-sample Silero windows. */
object SherpaVadSettings {
    const val THRESHOLD = 0.5f
    const val MIN_SILENCE_SECONDS = 0.5f
    const val MIN_SPEECH_SECONDS = 0.25f
    const val MAX_SPEECH_SECONDS = 30f
    const val WINDOW_SAMPLES = 512
    const val MAX_SEGMENT_SAMPLES = 30 * 16_000
    // Stable model identifier kept for compatibility with stored recognizer records.
    const val MODEL_ID = "parakeet-tdt-ctc-110m-int8+silerovad-t040"
}

internal class DefaultSherpaModelLoader : SherpaModelLoader {
    override fun load(modelDir: File): SherpaModelHandle {
        val required = listOf("model.int8.onnx", "tokens.txt", "silero_vad.onnx")
        if (required.any { !File(modelDir, it).isFile }) throw AsrException.ModelNotFound(modelDir)
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                nemo = OfflineNemoEncDecCtcModelConfig(model = File(modelDir, "model.int8.onnx").absolutePath),
                tokens = File(modelDir, "tokens.txt").absolutePath,
                numThreads = 2,
                provider = "cpu",
                debug = false,
            ),
            decodingMethod = "greedy_search",
        )
        val recognizer = try { OfflineRecognizer(null, config) }
        catch (failure: Exception) { throw AsrException.ModelLoadFailed(modelDir, failure) }
        catch (failure: LinkageError) { throw AsrException.ModelLoadFailed(modelDir, failure) }
        return object : SherpaModelHandle {
            override fun newEngine(): SherpaEngine {
                val vad = Vad(
                    null,
                    VadModelConfig(
                        sileroVadModelConfig = SileroVadModelConfig(
                            model = File(modelDir, "silero_vad.onnx").absolutePath,
                            threshold = SherpaVadSettings.THRESHOLD,
                            minSilenceDuration = SherpaVadSettings.MIN_SILENCE_SECONDS,
                            minSpeechDuration = SherpaVadSettings.MIN_SPEECH_SECONDS,
                            maxSpeechDuration = SherpaVadSettings.MAX_SPEECH_SECONDS,
                            windowSize = SherpaVadSettings.WINDOW_SAMPLES,
                        ),
                        sampleRate = 16_000,
                        numThreads = 1,
                        provider = "cpu",
                        debug = false,
                    ),
                )
                return RealSherpaEngine(recognizer, vad)
            }

            override fun close() = recognizer.release()
        }
    }
}

private class RealSherpaEngine(
    private val recognizer: OfflineRecognizer,
    private val vad: Vad,
) : SherpaEngine {
    private val window = FloatArray(SherpaVadSettings.WINDOW_SAMPLES)
    private var windowSize = 0

    override fun accept(samples: ShortArray): List<SherpaSegment> {
        for (sample in samples) {
            window[windowSize++] = sample / 32768f
            if (windowSize == window.size) {
                vad.acceptWaveform(window.copyOf())
                windowSize = 0
            }
        }
        return drain()
    }

    override fun flush(): List<SherpaSegment> {
        if (windowSize > 0) {
            vad.acceptWaveform(window.copyOf())
            windowSize = 0
        }
        vad.flush()
        return drain()
    }

    private fun drain(): List<SherpaSegment> = buildList {
        while (!vad.empty()) {
            val segment = vad.front()
            add(SherpaSegment(segment.samples, segment.start.toLong()))
            vad.pop()
        }
    }

    override fun decode(samples: FloatArray): String {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, 16_000)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    override fun close() = vad.release()
}
