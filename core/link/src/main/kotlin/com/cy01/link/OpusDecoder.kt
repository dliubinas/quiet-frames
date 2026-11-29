package com.cy01.link

/**
 * Turns one BLE `0x59` Opus packet into 16 kHz mono PCM.
 *
 * The seam exists so the transport, the session and the microphone adapter can
 * all be built and tested before any decoder implementation lands. Nothing in
 * this repository decodes Opus yet: [SilentOpusDecoder] is what ships, and it
 * is deliberately incapable of being mistaken for one.
 *
 * **One packet in, one packet out.** [decode] takes an [OpusFrame], not a byte
 * stream, and that is the whole point of the interface's shape. Each `0x59`
 * payload is exactly one self-contained Opus packet; concatenating two of them
 * into a buffer makes both undecodable, because nothing in the byte stream
 * marks where one ends. An implementation must never buffer across calls, and
 * a caller must never coalesce frames before handing them over. This is the
 * "preserve notification boundaries" constraint, expressed as a type.
 *
 * **Pass the payload whole, padding included.** The captured packets are code-3
 * Opus with explicit padding: TOC `0x4B` (SILK wideband, 20 ms, mono), a
 * frame-count byte `0x41` (CBR, padding present, one frame), a padding-length
 * byte of 30 or 31, six or seven bytes of compressed audio, and that many zero
 * bytes. The padding length is part of the packet, so stripping the zeros
 * before decoding would corrupt it. Hand over [OpusFrame.bytes] unchanged.
 *
 * **Instances are stateful and belong to one capture.** Opus carries prediction
 * state between frames, so a decoder opened through [OpusDecoderFactory] must
 * not be shared across captures or reused after [close]; doing so bleeds the
 * tail of one recording into the head of the next.
 *
 * **There is no packet-loss concealment call, deliberately.** Real Opus
 * pipelines conceal dropped packets, but the `0x59` payload carries no sequence
 * number, so nothing in the captured data can tell a dropped frame from a late
 * one. Adding a `conceal()` an implementation could never know when to call
 * guess at packet loss. Confirming duplicate deliveries needs live evidence
 * from a speech capture.
 */
interface OpusDecoder : AutoCloseable {

    /**
     * Decodes one packet into [SAMPLES_PER_FRAME] signed 16-bit samples.
     *
     * Implementations should throw [OpusDecodeException] rather than return a
     * short or empty array: a caller that silently accepted a wrong-length
     * result would produce audio that drifts out of sync with the timestamps
     * on the frames that produced it, which is far harder to notice than a
     * failure.
     */
    fun decode(frame: OpusFrame): ShortArray

    /** Releases whatever the implementation holds. Idempotent; the default does nothing. */
    override fun close() {}

    companion object {
        /**
         * 20 ms, read from the packet's own TOC byte rather than from arrival
         * timing: config 9 is SILK wideband at 20 ms, and the codec's statement
         * about itself does not depend on how bursty BLE delivery was.
         */
        const val FRAME_DURATION_MS: Int = 20

        /** 16 kHz for 20 ms. Wideband, so this agrees with `PcmChunk.SAMPLE_RATE_HZ`. */
        const val SAMPLES_PER_FRAME: Int = 320
    }
}

/**
 * Opens one [OpusDecoder] per capture.
 *
 * A factory rather than a decoder instance, because decoder state is
 * per-capture: the microphone adapter opens one when a capture starts and
 * closes it when the flow ends, so no caller has to remember to reset.
 */
fun interface OpusDecoderFactory {
    fun open(): OpusDecoder
}

/** Thrown when a packet cannot be decoded. */
class OpusDecodeException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The decoder that ships until a real one does: correct shape, no sound.
 *
 * Emits [OpusDecoder.SAMPLES_PER_FRAME] zeros per packet, so the whole pipeline
 * above the codec — frame ordering, chunk boundaries, provenance tagging,
 * capture lifecycle — can be built and tested end to end against a recorded
 * session. What it cannot do is produce audio, and that is the point: a
 * placeholder that returned plausible-sounding noise would let a broken
 * integration look like it worked.
 *
 * It validates the packet header before discarding it, so a caller that
 * mangles a frame — strips the padding, coalesces two packets, hands over a
 * whole protocol frame instead of its payload — fails here rather than at
 * whatever point a real decoder is finally plugged in.
 */
class SilentOpusDecoder : OpusDecoder {

    override fun decode(frame: OpusFrame): ShortArray {
        val bytes = frame.bytes
        if (bytes.size < MINIMUM_PACKET_BYTES) {
            throw OpusDecodeException(
                "Opus packet is ${bytes.size} bytes; a code-3 packet needs at least $MINIMUM_PACKET_BYTES",
            )
        }
        val code = bytes[0].toInt() and CODE_MASK
        if (code != CODE_3) {
            throw OpusDecodeException(
                "TOC 0x${"%02X".format(bytes[0])} is code $code; every captured 0x59 packet is code 3",
            )
        }
        return ShortArray(OpusDecoder.SAMPLES_PER_FRAME)
    }

    private companion object {
        /** TOC, frame-count byte, and at least one byte of something. */
        const val MINIMUM_PACKET_BYTES = 3

        /** The low two bits of the TOC hold the frame-packing code. */
        const val CODE_MASK = 0x03
        const val CODE_3 = 3
    }
}

/** Opens a [SilentOpusDecoder] per capture. The default wiring until a real decoder lands. */
val SilentOpusDecoders = OpusDecoderFactory { SilentOpusDecoder() }
