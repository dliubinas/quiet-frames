package com.cy01.ai.tts

import com.cy01.ai.VoiceSpec
import java.io.File

/** Typed failures, so a caller never has to catch an exception from an arbitrary point. */
sealed class TtsFailure(message: String) : Exception(message) {
    class EngineUnavailable(detail: String) : TtsFailure("Text-to-speech engine unavailable: $detail")
    class LanguageUnsupported(languageTag: String) : TtsFailure("Language not supported: $languageTag")
    class SynthesisFailed(detail: String) : TtsFailure("Synthesis failed: $detail")
    class OutputUnreadable(detail: String) : TtsFailure("Could not read synthesised audio: $detail")
}

/**
 * The narrow slice of Android's `TextToSpeech` this module needs.
 *
 * Extracted as an interface for one reason: `TextToSpeech` initialises
 * asynchronously, renders to a file, and holds native resources, none of which
 * can be driven from a host-JVM unit test. Everything worth testing — stream
 * assembly, error mapping, cancellation, resource release — sits above this
 * seam and is covered against a fake.
 */
interface TtsEngine {
    /**
     * Suspends until the engine reports it is ready, then verifies [voice].
     *
     * Initialisation is asynchronous and can fail outright. Language data can
     * also be absent, which is why this is a suspending [Result] rather than
     * something checked after paid provider work has started.
     */
    suspend fun prepare(voice: VoiceSpec): Result<Unit>

    /** Renders [text] to [destination] as a WAV file. */
    suspend fun synthesizeToFile(
        text: String,
        voice: VoiceSpec,
        destination: File,
    ): Result<Unit>

    /** Releases the native engine. A leaked TextToSpeech is a real resource leak. */
    fun shutdown()
}
