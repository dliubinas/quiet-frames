package com.cy01.link

import io.github.jaredmdobson.concentus.OpusException
import io.github.jaredmdobson.concentus.OpusDecoder as ConcentusDecoder

/**
 * The real [OpusDecoder], backed by [Concentus](https://github.com/lostromb/concentus),
 * a pure-Java port of the Opus reference implementation.
 *
 * It is pure Java rather than `MediaCodec` or a JNI build of libopus so that it
 * can live here in `:core:link` beside the seam it implements. That keeps the
 * whole capture path — transport, session, frame ordering, this decoder, and
 * [OpusMicrophoneSource] above it — runnable on a bare JVM, which matters more
 * than usual in this project because the glasses are the scarce resource and an
 * Android-only decoder could only ever be tested on them.
 *
 * ### Why gain is a parameter with no default
 *
 * The CY01's BLE microphone delivers audio roughly 55 dB below the level the
 * SCO route produces, so it is tempting to correct that here. An earlier version
 * of this class did, defaulting to +54 dB, and it was wrong twice over.
 *
 * It was wrong in fact: a listening test found the gain-corrected file sounded
 * worse than the same audio decoded at unity and normalised afterwards. +54 dB
 * is a factor of 501, which drives a peak of 344 to about 172,000 and hard-clips
 * against the 16-bit ceiling. The clipped-sample count under-reported this
 * because it only counts samples at the rail, not the compression below it.
 *
 * It was wrong in principle for a more useful reason: the right gain depends on
 * the capture, not on the codec. Two bursts from this device minutes apart
 * differed by more than 20 dB in peak. A decoder that bakes in one number
 * cannot be right for both, and a fixed gain that clips is worse than no gain at
 * all, because clipping destroys information that scaling later would have kept.
 *
 * So this decodes faithfully and leaves level to the capture pipeline, which can
 * see more than one frame and adapt. Callers who want Opus's own decoder gain
 * can pass [gainDb]; it is applied inside the decoder before the 16-bit output
 * stage, which is the one thing that genuinely belongs here, since scaling
 * afterwards would amplify output quantisation instead.
 *
 * ### What it does not do
 *
 * There is no packet-loss concealment, for the reason [OpusDecoder] gives: the
 * `0x59` payload carries no sequence number, so nothing in the captured data can
 * distinguish a dropped frame from a late one, and a `conceal()` call that
 * nobody could know when to make would be inventing protocol.
 */
class ConcentusOpusDecoder(
    gainDb: Int = DEFAULT_GAIN_DB,
) : OpusDecoder {

    private val decoder = ConcentusDecoder(PCM_SAMPLE_RATE_HZ, CHANNELS).apply {
        // Opus expresses decoder gain in Q8 dB: 256 units to the decibel.
        if (gainDb != 0) gain = gainDb * Q8_PER_DB
    }

    /**
     * Reused across calls. Decoding is single-threaded per capture by
     * construction — [OpusDecoderFactory] hands each capture its own decoder —
     * so one buffer per instance is safe and avoids allocating 640 bytes fifty
     * times a second.
     */
    private val buffer = ShortArray(OpusDecoder.SAMPLES_PER_FRAME)

    override fun decode(frame: OpusFrame): ShortArray {
        val bytes = frame.bytes
        if (bytes.isEmpty()) {
            throw OpusDecodeException("Opus packet is empty")
        }
        val decoded = try {
            decoder.decode(bytes, 0, bytes.size, buffer, 0, buffer.size, false)
        } catch (failure: OpusException) {
            throw OpusDecodeException(
                "Could not decode a ${bytes.size}-byte Opus packet with TOC " +
                    "0x${"%02X".format(bytes[0])}",
                failure,
            )
        }
        // A short read means the packet declared a different duration to the one
        // every captured 0x59 packet has used. Returning it would silently
        // desynchronise the audio from the frame timestamps that produced it,
        // which is far harder to notice than a failure.
        if (decoded != OpusDecoder.SAMPLES_PER_FRAME) {
            throw OpusDecodeException(
                "Opus packet decoded to $decoded samples, expected " +
                    "${OpusDecoder.SAMPLES_PER_FRAME} (20 ms at $PCM_SAMPLE_RATE_HZ Hz)",
            )
        }
        return buffer.copyOf()
    }

    companion object {
        private const val PCM_SAMPLE_RATE_HZ = 16_000
        private const val CHANNELS = 1
        private const val Q8_PER_DB = 256

        /**
         * No gain. See the class KDoc: a fixed correction cannot suit captures
         * that differ by more than 20 dB, and the one that was tried clipped.
         */
        const val DEFAULT_GAIN_DB: Int = 0
    }
}

/** Opens a [ConcentusOpusDecoder] per capture, decoding faithfully with no gain. */
val ConcentusOpusDecoders = OpusDecoderFactory { ConcentusOpusDecoder() }
