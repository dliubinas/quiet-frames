package com.cy01.ai.tts

import com.cy01.ai.SpeechSynthesizer
import com.cy01.ai.SpeechPreflight
import com.cy01.ai.VoiceSpec
import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.File

/**
 * [SpeechSynthesizer] over a [TtsEngine].
 *
 * Renders to a file and emits the decoded PCM rather than letting the engine
 * play the audio itself. That matters on this hardware: the caller owns audio
 * routing, and speech destined for the glasses has to pass through the route
 * arbiter, because opening SCO for the microphone and playing high-quality
 * audio over A2DP are mutually exclusive. An engine that played directly would
 * bypass that arbitration entirely.
 *
 * Emitted chunks carry the engine's *actual* sample rate rather than being
 * resampled to [PcmChunk.SAMPLE_RATE_HZ]. Most engines render at 22.05 or
 * 24 kHz, and a naive downsampler here would degrade playback for no benefit —
 * the 16 kHz constant describes the glasses' microphone, which is an input
 * constraint, not an output one. Routing handles rate conversion.
 */
class EngineSpeechSynthesizer(
    private val engine: TtsEngine,
    private val workingDirectory: File,
    private val chunkSamples: Int = DEFAULT_CHUNK_SAMPLES,
    private val now: () -> Long = System::currentTimeMillis,
) : SpeechSynthesizer, SpeechPreflight {

    override suspend fun check(voice: VoiceSpec): Result<Unit> = engine.prepare(voice)

    override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> = flow {
        engine.prepare(voice).getOrThrow()

        if (!workingDirectory.isDirectory && !workingDirectory.mkdirs()) {
            throw TtsFailure.SynthesisFailed("could not create ${workingDirectory.path}")
        }
        val destination = File(workingDirectory, "tts-${now()}-${text.hashCode()}.wav")

        try {
            engine.synthesizeToFile(text, voice, destination).getOrThrow()
            val audio = WavReader.read(destination).getOrThrow()
            // PcmChunk rejects anything but mono in its own init, so catch it here
            // and report it as a typed failure rather than a raw argument error.
            if (audio.channels != 1) {
                throw TtsFailure.SynthesisFailed(
                    "expected mono audio, engine produced ${audio.channels} channels",
                )
            }

            val provenance = Provenance(
                // Synthesised output, not captured input. USER_INITIATED keeps it
                // ON_DEVICE_ONLY, which is the conservative reading for audio the
                // app produced and has no reason to upload.
                origin = CaptureOrigin.USER_INITIATED,
                capturedAtEpochMs = now(),
            )

            var offset = 0
            while (offset < audio.samples.size) {
                val end = minOf(offset + chunkSamples, audio.samples.size)
                emit(
                    PcmChunk(
                        samples = audio.samples.copyOfRange(offset, end),
                        sampleRateHz = audio.sampleRateHz,
                        channels = audio.channels,
                        provenance = provenance,
                    ),
                )
                offset = end
            }
        } finally {
            // Runs on cancellation too, so an abandoned utterance does not leave
            // rendered speech sitting in the cache.
            destination.delete()
        }
    }

    private companion object {
        /** ~20 ms at 24 kHz; small enough to start playback promptly. */
        const val DEFAULT_CHUNK_SAMPLES = 512
    }
}
