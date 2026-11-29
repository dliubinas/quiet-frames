package com.cy01.ai.ondevice

import java.io.Closeable
import java.io.File

/**
 * The seam between [VoskSpeechRecognizer]'s stream orchestration and Vosk's
 * native JNI recogniser.
 *
 * Vosk's own `Model`/`Recognizer` classes ([org.vosk.Model], [org.vosk.Recognizer])
 * load a native library and hold a native pointer apiece — they cannot be
 * constructed or driven in a plain JVM unit test. Everything in this file below
 * [DefaultVoskModelLoader] is untested by design; all the logic worth testing
 * (timestamp bookkeeping, partial/final handling, error mapping, resource
 * cleanup on completion and cancellation) lives in [VoskSpeechRecognizer] and is
 * exercised against fakes of these three interfaces instead.
 */
internal interface VoskRecognizerEngine : Closeable {
    /**
     * Feeds one chunk of 16-bit PCM samples. Mirrors `Recognizer.acceptWaveForm`:
     * returns `true` once Vosk considers the current utterance complete, meaning
     * [result] now holds a final transcript and Vosk has reset for the next one.
     * Returns `false` while [partialResult] should be used instead.
     */
    fun acceptWaveForm(samples: ShortArray, length: Int): Boolean

    /** The in-progress guess for the current, not-yet-finalised utterance. */
    fun partialResult(): String

    /** The finalised transcript for the utterance that just ended (valid only right after [acceptWaveForm] returns `true`). */
    fun result(): String

    /** Flushes and finalises whatever audio has been fed but not yet finalised. Call once, at stream end. */
    fun finalResult(): String
}

/** One loaded Vosk model, capable of producing fresh recognition sessions against it. */
internal interface VoskModelHandle : Closeable {
    /** @throws AsrException.RecognizerCreationFailed if Vosk refuses to open a session. */
    fun newRecognizer(sampleRateHz: Float): VoskRecognizerEngine
}

/** Loads a Vosk model directory into memory. */
internal interface VoskModelLoader {
    /**
     * @throws AsrException.ModelNotFound if [modelDir] doesn't look like a model.
     * @throws AsrException.ModelLoadFailed if Vosk rejects the directory's contents.
     */
    fun load(modelDir: File): VoskModelHandle
}

/** Loads real Vosk models via the `com.alphacephei:vosk-android` native library. */
internal class DefaultVoskModelLoader : VoskModelLoader {
    override fun load(modelDir: File): VoskModelHandle {
        if (!modelDir.isDirectory) {
            throw AsrException.ModelNotFound(modelDir)
        }
        val model = try {
            org.vosk.Model(modelDir.absolutePath)
        } catch (e: Exception) {
            // org.vosk.Model(String) declares `throws IOException`, but the JNA
            // layer beneath it can also throw unchecked errors (e.g. a
            // corrupt/partial download) — catch broadly so those still surface
            // as AsrException rather than crashing the caller's collector.
            throw AsrException.ModelLoadFailed(modelDir, e)
        } catch (e: LinkageError) {
            throw AsrException.ModelLoadFailed(modelDir, e)
        }
        return RealVoskModelHandle(model)
    }
}

private class RealVoskModelHandle(private val model: org.vosk.Model) : VoskModelHandle {
    override fun newRecognizer(sampleRateHz: Float): VoskRecognizerEngine {
        val recognizer = try {
            org.vosk.Recognizer(model, sampleRateHz)
        } catch (e: Exception) {
            throw AsrException.RecognizerCreationFailed(e)
        } catch (e: LinkageError) {
            throw AsrException.RecognizerCreationFailed(e)
        }
        return RealVoskRecognizerEngine(recognizer)
    }

    override fun close() = model.close()
}

private class RealVoskRecognizerEngine(private val recognizer: org.vosk.Recognizer) : VoskRecognizerEngine {
    override fun acceptWaveForm(samples: ShortArray, length: Int): Boolean =
        recognizer.acceptWaveForm(samples, length)

    override fun partialResult(): String = recognizer.partialResult
    override fun result(): String = recognizer.result
    override fun finalResult(): String = recognizer.finalResult
    override fun close() = recognizer.close()
}
