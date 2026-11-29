package com.cy01.link

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusMode
import io.github.jaredmdobson.concentus.OpusSignal
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The real decoder, tested on a bare JVM.
 *
 * Generated 40-byte packets exercise the padded SILK wideband format observed on the
 * glasses. Concentus round trips with a known input signal exercise signal level and gain.
 */
class ConcentusOpusDecoderTest {

    // --- generated padded packets --------------------------------------------

    @Test
    fun `decodes a generated packet to exactly one 20 ms frame`() {
        val samples = ConcentusOpusDecoder().decode(frame(GENERATED_OPUS_PACKET))

        assertEquals(OpusDecoder.SAMPLES_PER_FRAME, samples.size)
    }

    @Test
    fun `decodes the generated packet whole, padding included`() {
        // The padding is declared inside the packet, so stripping it corrupts the
        // packet rather than tidying it. If this ever starts passing on a
        // stripped packet, the layout assumption in OpusDecoder's KDoc has moved.
        val padding = GENERATED_OPUS_PACKET[2].toInt()
        val stripped = GENERATED_OPUS_PACKET.copyOf(GENERATED_OPUS_PACKET.size - padding)

        ConcentusOpusDecoder().decode(frame(GENERATED_OPUS_PACKET))

        assertThrows(OpusDecodeException::class.java) {
            ConcentusOpusDecoder().decode(frame(stripped))
        }
    }

    @Test
    fun `returns a fresh array per packet`() {
        // The decoder reuses one internal buffer, so a caller holding the result
        // of an earlier packet must not see it overwritten by a later one.
        val decoder = ConcentusOpusDecoder()

        val first = decoder.decode(frame(GENERATED_OPUS_PACKET))
        val second = decoder.decode(frame(SECOND_GENERATED_OPUS_PACKET))

        assertTrue("each decode must return its own array", first !== second)
    }

    // --- audio, via a known signal ----------------------------------------

    @Test
    fun `reproduces a known signal at its original level when gain is off`() {
        val input = tone()
        val packets = encode(input)
        val decoder = ConcentusOpusDecoder(gainDb = 0)

        val output = packets.flatMap { decoder.decode(frame(it)).asList() }.toShortArray()

        // Opus is lossy, so this asserts the level survives, not the samples.
        val ratio = rms(output) / rms(input)
        assertTrue("expected level to survive decoding, got ratio $ratio", ratio in 0.7..1.3)
    }

    @Test
    fun `decodes at unity by default, leaving level to the caller`() {
        // Regression for a real defect. This defaulted to +54 dB to compensate
        // for how quiet the device is, and a listening test found the result
        // sounded worse than unity-plus-normalise because it was clipping.
        val input = tone()
        val packets = encode(input)

        val byDefault = ConcentusOpusDecoder()
            .let { d -> packets.flatMap { d.decode(frame(it)).asList() } }.toShortArray()
        val explicitUnity = ConcentusOpusDecoder(gainDb = 0)
            .let { d -> packets.flatMap { d.decode(frame(it)).asList() } }.toShortArray()

        assertEquals(
            "the default must not apply gain of its own",
            rms(explicitUnity), rms(byDefault), 0.001,
        )
    }

    @Test
    fun `applies gain when a caller asks for it, without clipping a quiet capture`() {
        val input = tone(amplitude = 16.0)
        val packets = encode(input)

        val plain = ConcentusOpusDecoder(gainDb = 0)
            .let { d -> packets.flatMap { d.decode(frame(it)).asList() } }.toShortArray()
        val amplified = ConcentusOpusDecoder(gainDb = 40)
            .let { d -> packets.flatMap { d.decode(frame(it)).asList() } }.toShortArray()

        assertTrue("the quiet decode should stay near the noise floor", rms(plain) < 20)
        assertTrue(
            "requested gain should lift it clear of that, got ${rms(amplified)}",
            rms(amplified) > 200,
        )
        assertTrue(
            "40 dB on a capture this quiet should not reach the rail",
            amplified.none { it.toInt() == Short.MAX_VALUE.toInt() || it.toInt() == Short.MIN_VALUE.toInt() },
        )
    }

    @Test
    fun `gain is a decoder setting, not a multiplication of the output`() {
        // Scaling the returned samples instead would produce values that are all
        // multiples of the gain factor, because it would be stretching the same
        // sixteen-bit steps. Applying it inside the decoder does not.
        val input = tone(amplitude = 16.0)
        val packets = encode(input)
        val decoder = ConcentusOpusDecoder(gainDb = 40)

        val output = packets.flatMap { decoder.decode(frame(it)).asList() }
            .filter { it.toInt() != 0 }

        val factor = 1 shl 7 // roughly +40 dB, if it had been a shift
        assertTrue(
            "output should not be quantised to multiples of a gain factor",
            output.any { it.toInt() % factor != 0 },
        )
    }

    // --- failure modes ----------------------------------------------------

    @Test
    fun `rejects an empty packet`() {
        assertThrows(OpusDecodeException::class.java) {
            ConcentusOpusDecoder().decode(frame(ByteArray(0)))
        }
    }

    @Test
    fun `cannot detect two packets handed over as one buffer`() {
        // This documents a limitation rather than a guarantee, because the
        // limitation is the reason a rule exists elsewhere.
        //
        // A code-3 packet declares its padding but not its frame length: the
        // frame is however many bytes are left over. Hand the decoder two
        // packets concatenated and it reads the surplus as a longer frame,
        // which is structurally valid, decodes without complaint, and yields
        // one frame of wrong audio. Nothing in the byte stream marks where the
        // first packet ended, so no decoder can catch this.
        //
        // That is why "one packet in, one packet out" is enforced upstream by
        // OpusMicrophoneSource's one-frame-one-chunk rule and by OpusDecoder's
        // interface taking an OpusFrame rather than a stream. If this test ever
        // starts throwing, the protection has improved and the KDoc on
        // OpusDecoder should say so.
        val coalesced = GENERATED_OPUS_PACKET + SECOND_GENERATED_OPUS_PACKET

        val samples = ConcentusOpusDecoder().decode(frame(coalesced))

        assertEquals(
            "a coalesced buffer still decodes to one frame, undetectably",
            OpusDecoder.SAMPLES_PER_FRAME,
            samples.size,
        )
    }

    @Test
    fun `carries per-capture state, so a factory hands out fresh decoders`() {
        val first = ConcentusOpusDecoders.open()
        val second = ConcentusOpusDecoders.open()

        assertNotEquals(first, second)
    }

    // --- harness ----------------------------------------------------------

    private fun frame(bytes: ByteArray) = OpusFrame(bytes, receivedAtEpochMs = 0L)

    /** A voice-like signal: a fundamental with two formants above it. */
    private fun tone(amplitude: Double = 8192.0): ShortArray {
        val samples = ShortArray(OpusDecoder.SAMPLES_PER_FRAME * FRAMES)
        for (i in samples.indices) {
            val t = i / SAMPLE_RATE_HZ.toDouble()
            val v = 0.5 * kotlin.math.sin(2 * Math.PI * 200 * t) +
                0.3 * kotlin.math.sin(2 * Math.PI * 700 * t) +
                0.2 * kotlin.math.sin(2 * Math.PI * 1200 * t)
            samples[i] = (v * amplitude).toInt().toShort()
        }
        return samples
    }

    /** Encodes at the configuration the CY01's packets declare: SILK wideband, 20 ms, mono. */
    private fun encode(input: ShortArray): List<ByteArray> {
        val encoder = OpusEncoder(SAMPLE_RATE_HZ, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
            bitrate = DEVICE_BITRATE
            forceMode = OpusMode.MODE_SILK_ONLY
            signalType = OpusSignal.OPUS_SIGNAL_VOICE
            useVBR = false
        }
        return input.indices.step(OpusDecoder.SAMPLES_PER_FRAME).mapNotNull { offset ->
            if (offset + OpusDecoder.SAMPLES_PER_FRAME > input.size) return@mapNotNull null
            val buffer = ByteArray(MAX_PACKET_BYTES)
            val written = encoder.encode(
                input, offset, OpusDecoder.SAMPLES_PER_FRAME, buffer, 0, buffer.size,
            )
            buffer.copyOf(written)
        }
    }

    private fun rms(samples: ShortArray): Double =
        sqrt(samples.sumOf { it.toDouble() * it.toDouble() } / samples.size)

    private fun rms(samples: List<Short>): Double =
        sqrt(samples.sumOf { it.toDouble() * it.toDouble() } / samples.size)

    private companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val FRAMES = 50
        const val MAX_PACKET_BYTES = 1275

        /** What the glasses were measured emitting: constant bitrate, about 15.6 kbit/s. */
        const val DEVICE_BITRATE = 15_600
    }
}

private fun List<Short>.toShortArray(): ShortArray = ShortArray(size) { this[it] }
