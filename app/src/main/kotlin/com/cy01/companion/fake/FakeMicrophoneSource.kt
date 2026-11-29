package com.cy01.companion.fake

import com.cy01.link.MicrophoneSource
import com.cy01.link.MicQuality
import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

/**
 * A scriptable [MicrophoneSource] for testing the voice screens without SCO.
 *
 * Each chunk is separated by a cancellable [delay], so tests can drive the
 * source with the caller's coroutine scheduler and avoid a busy loop.
 *
 * Chunks carry [CaptureOrigin.USER_INITIATED] provenance: voice mode is
 * started by an explicit user act, which is also what keeps the audio
 * on-device-only.
 */
class FakeMicrophoneSource(
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val chunkSamples: Int = DEFAULT_CHUNK_SAMPLES,
    private val clock: () -> Long = System::currentTimeMillis,
) : MicrophoneSource {

    /** This is a fixture-driven source, not an Android microphone. */
    override val quality: MicQuality = MicQuality.FIXTURE

    /** Fixture audio opens no `AudioRecord`, so no foreground mic type applies. */
    override val requiresForegroundMicType: Boolean = false

    override fun open(): Flow<PcmChunk> = flow {
        while (currentCoroutineContext().isActive) {
            emit(
                PcmChunk(
                    samples = ShortArray(chunkSamples),
                    provenance = Provenance(CaptureOrigin.USER_INITIATED, clock()),
                ),
            )
            delay(intervalMs)
        }
    }

    private companion object {
        /** 100 ms of 16 kHz audio per chunk: one chunk = 1,600 samples. */
        const val DEFAULT_INTERVAL_MS = 100L
        const val DEFAULT_CHUNK_SAMPLES = 1_600
    }
}
