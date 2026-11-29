package com.cy01.link

import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Residency
import com.cy01.protocol.Cy01Command
import com.cy01.protocol.Cy01Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Opus seam, exercised without a transport.
 *
 * Generated packets preserve the observed padded SILK wideband layout.
 * See OpusSeamFixtureTest for delivery through a full replayed burst.
 */
class OpusSeamTest {

    // --- the decoder that ships -------------------------------------------

    @Test
    fun `the silent decoder returns one frame of silence per packet`() {
        val samples = SilentOpusDecoder().decode(frame(GENERATED_OPUS_PACKET))

        assertEquals(OpusDecoder.SAMPLES_PER_FRAME, samples.size)
        assertTrue("a placeholder must be audibly nothing", samples.all { it.toInt() == 0 })
    }

    /**
     * The mistake this catches is a real one: `Cy01SessionImpl` emits
     * `frame.payload()`, and handing over the whole protocol frame instead
     * would put `BC` in the TOC position, where it reads as code 0.
     */
    @Test
    fun `a whole protocol frame is rejected rather than decoded as audio`() {
        val wholeFrame = byteArrayOf(0xBC.toByte(), 0x59, 0x28, 0x00, 0x3F, 0x4A) + GENERATED_OPUS_PACKET

        val error = assertThrows(OpusDecodeException::class.java) {
            SilentOpusDecoder().decode(frame(wholeFrame))
        }

        assertTrue("should name the TOC it saw: ${error.message}", error.message!!.contains("0xBC"))
    }

    @Test
    fun `a truncated packet is rejected`() {
        assertThrows(OpusDecodeException::class.java) {
            SilentOpusDecoder().decode(frame(byteArrayOf(0x4B, 0x41)))
        }
    }

    /**
     * Padding is part of the packet: the `0x14` after the frame-count byte
     * declares 20 bytes of it, so a caller that helpfully trims the zeros
     * leaves the length byte lying about what follows.
     */
    @Test
    fun `the generated packet declares padding that accounts for its trailing zeros`() {
        val declaredPadding = GENERATED_OPUS_PACKET[2].toInt()
        val audioBytes = GENERATED_OPUS_PACKET.size - PACKET_HEADER_BYTES - declaredPadding

        assertEquals(40, GENERATED_OPUS_PACKET.size)
        assertEquals(20, declaredPadding)
        assertEquals(17, audioBytes)
        assertTrue(
            "the declared padding should be exactly the trailing zeros",
            GENERATED_OPUS_PACKET.takeLast(declaredPadding).all { it.toInt() == 0 },
        )
    }

    // --- the microphone adapter -------------------------------------------

    @Test
    fun `every frame becomes exactly one chunk, in order`() = runTest {
        val packets = listOf(GENERATED_OPUS_PACKET, SECOND_GENERATED_OPUS_PACKET, GENERATED_OPUS_PACKET)
        val source = OpusMicrophoneSource(
            session = sessionEmitting(packets.mapIndexed { i, p -> OpusFrame(p, 1_000L + i) }),
            decoders = SilentOpusDecoders,
            origin = CaptureOrigin.AMBIENT,
        )

        val chunks = source.open().toList()

        assertEquals("one chunk per packet, never coalesced", packets.size, chunks.size)
        assertTrue(chunks.all { it.samples.size == OpusDecoder.SAMPLES_PER_FRAME })
        assertEquals(listOf(1_000L, 1_001L, 1_002L), chunks.map { it.provenance.capturedAtEpochMs })
    }

    @Test
    fun `chunks are 16 kHz mono, matching the packet's wideband TOC`() = runTest {
        val source = OpusMicrophoneSource(
            session = sessionEmitting(listOf(OpusFrame(GENERATED_OPUS_PACKET, 1L))),
            decoders = SilentOpusDecoders,
            origin = CaptureOrigin.AMBIENT,
        )

        val chunk = source.open().toList().single()

        assertEquals(PcmChunk.SAMPLE_RATE_HZ, chunk.sampleRateHz)
        assertEquals(1, chunk.channels)
    }

    /**
     * The BLE path can start without a foreground user act, so what it captures
     * is ambient by default - and ambient audio must never leave the phone.
     */
    @Test
    fun `ambient capture is tagged on-device-only`() = runTest {
        val source = OpusMicrophoneSource(
            session = sessionEmitting(listOf(OpusFrame(GENERATED_OPUS_PACKET, 1L))),
            decoders = SilentOpusDecoders,
            origin = CaptureOrigin.AMBIENT,
        )

        val chunk = source.open().toList().single()

        assertEquals(CaptureOrigin.AMBIENT, chunk.provenance.origin)
        assertEquals(Residency.ON_DEVICE_ONLY, chunk.provenance.residency)
    }

    @Test
    fun `this path needs no microphone foreground type`() {
        val source = OpusMicrophoneSource(
            session = sessionEmitting(emptyList()),
            decoders = SilentOpusDecoders,
            origin = CaptureOrigin.AMBIENT,
        )

        assertEquals(false, source.requiresForegroundMicType)
        assertEquals(MicQuality.WIDEBAND_OPUS, source.quality)
    }

    // --- decoder lifecycle ------------------------------------------------

    @Test
    fun `the decoder is closed when the capture ends`() = runTest {
        val decoder = RecordingDecoder()
        val source = OpusMicrophoneSource(
            session = sessionEmitting(listOf(OpusFrame(GENERATED_OPUS_PACKET, 1L))),
            decoders = { decoder },
            origin = CaptureOrigin.AMBIENT,
        )

        source.open().toList()

        assertEquals("codec state must not outlive the capture", 1, decoder.closes)
    }

    /**
     * Cancellation is the normal way a capture ends - the user switches voice
     * mode off - so it is the path that actually has to release the decoder.
     */
    @Test
    fun `the decoder is closed when the capture is cancelled`() = runTest {
        val decoder = RecordingDecoder()
        val opened = CompletableDeferred<Unit>()
        val source = OpusMicrophoneSource(
            session = sessionEmitting(neverEnding(opened)),
            decoders = { decoder },
            origin = CaptureOrigin.AMBIENT,
        )

        val collecting = async { source.open().toList() }
        opened.await()
        collecting.cancel()
        collecting.join()

        assertEquals(1, decoder.closes)
    }

    /**
     * Opus carries prediction state between frames, so two captures sharing one
     * decoder would bleed the tail of the first into the head of the second.
     */
    @Test
    fun `each capture opens its own decoder`() = runTest {
        val opened = mutableListOf<RecordingDecoder>()
        val source = OpusMicrophoneSource(
            session = sessionEmitting(listOf(OpusFrame(GENERATED_OPUS_PACKET, 1L))),
            decoders = { RecordingDecoder().also { opened.add(it) } },
            origin = CaptureOrigin.AMBIENT,
        )

        source.open().toList()
        source.open().toList()

        assertEquals(2, opened.size)
        assertNotSame(opened[0], opened[1])
    }

    @Test
    fun `the decoder is handed the payload unchanged, padding included`() = runTest {
        val decoder = RecordingDecoder()
        val source = OpusMicrophoneSource(
            session = sessionEmitting(listOf(OpusFrame(GENERATED_OPUS_PACKET, 1L))),
            decoders = { decoder },
            origin = CaptureOrigin.AMBIENT,
        )

        source.open().toList()

        assertEquals(1, decoder.seen.size)
        assertTrue(
            "the seam must not strip padding or re-frame the packet",
            decoder.seen.single().contentEquals(GENERATED_OPUS_PACKET),
        )
    }

    // --- harness ----------------------------------------------------------

    private fun frame(bytes: ByteArray) = OpusFrame(bytes, receivedAtEpochMs = 0L)

    private class RecordingDecoder : OpusDecoder {
        val seen = mutableListOf<ByteArray>()
        var closes = 0
            private set

        override fun decode(frame: OpusFrame): ShortArray {
            seen.add(frame.bytes)
            return ShortArray(OpusDecoder.SAMPLES_PER_FRAME)
        }

        override fun close() {
            closes++
        }
    }

    private fun neverEnding(opened: CompletableDeferred<Unit>): Flow<OpusFrame> = flow {
        opened.complete(Unit)
        awaitCancellation()
    }

    private fun sessionEmitting(frames: List<OpusFrame>): Cy01Session =
        sessionEmitting(flow { frames.forEach { emit(it) } })

    private fun sessionEmitting(frames: Flow<OpusFrame>): Cy01Session = object : Cy01Session {
        override val state: StateFlow<Cy01ConnectionState> =
            MutableStateFlow(Cy01ConnectionState.Idle)
        override val events: SharedFlow<Cy01DomainEvent> =
            MutableSharedFlow<Cy01DomainEvent>().asSharedFlow()
        override val telemetry: StateFlow<Cy01Telemetry> = MutableStateFlow(Cy01Telemetry.Empty)
        override val opus: Flow<OpusFrame> = frames
        override val thumbnailFrames: Flow<Cy01Frame> = emptyFlow()
        override suspend fun send(command: Cy01Command): SendResult =
            SendResult.Rejected("no transport in this test")
    }

    private companion object {
        /** TOC, frame-count byte, padding-length byte. */
        const val PACKET_HEADER_BYTES = 3
    }
}
