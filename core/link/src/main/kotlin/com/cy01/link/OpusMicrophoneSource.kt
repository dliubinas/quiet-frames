package com.cy01.link

import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * The BLE `0x59` stream as a [MicrophoneSource], decoded through a pluggable seam.
 *
 * This is the second of the two microphone paths, and the one that is not an
 * Android microphone at all: frames arrive as GATT notifications, so there is
 * no `AudioRecord`, no `RECORD_AUDIO`, no `microphone` foreground-service type
 * and no system privacy indicator, so capture requires the app
 * to show its own whenever this path is capturing.
 *
 * It lives in `:core:link` rather than beside `ScoMicrophoneSource` in
 * `:device:audio` because it touches nothing from Android. It is a pure adapter
 * from [Cy01Session.opus] to [PcmChunk], and keeping it in a JVM module is what
 * lets the whole capture path be driven from a recorded session with no
 * emulator and no glasses — the same trade that keeps the session state machine
 * testable.
 *
 * **One frame, one chunk.** Each [OpusFrame] becomes exactly one [PcmChunk],
 * never a coalesced buffer. Batching would destroy the packet boundaries the
 * decoder needs (see [OpusDecoder]) and would decouple each chunk's provenance
 * timestamp from the frame that produced it.
 *
 * The decoder is opened when a capture starts and closed when the flow ends,
 * including on cancellation, so per-capture codec state cannot leak from one
 * recording into the next.
 */
class OpusMicrophoneSource(
    private val session: Cy01Session,
    private val decoders: OpusDecoderFactory,
    private val origin: CaptureOrigin,
) : MicrophoneSource {

    override val quality: MicQuality = MicQuality.WIDEBAND_OPUS

    /**
     * False, and this is the capability that makes the whole path worth
     * building: no Android microphone is open, so nothing here is subject to
     * the while-in-use restriction that stops SCO capture starting from a
     * background callback.
     */
    override val requiresForegroundMicType: Boolean = false

    override fun open(): Flow<PcmChunk> = flow {
        decoders.open().use { decoder ->
            session.opus.collect { frame ->
                emit(
                    PcmChunk(
                        samples = decoder.decode(frame),
                        provenance = Provenance(
                            origin = origin,
                            // The frame's own arrival time, not "now": chunks are
                            // decoded downstream of a buffer that may have held
                            // them, and a capture's provenance should date from
                            // when the audio existed.
                            capturedAtEpochMs = frame.receivedAtEpochMs,
                        ),
                    ),
                )
            }
        }
    }
}
