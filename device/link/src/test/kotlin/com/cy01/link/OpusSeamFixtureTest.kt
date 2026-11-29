package com.cy01.link

import com.cy01.fixtures.FixtureGattLink
import com.cy01.fixtures.RecordedEntry
import com.cy01.fixtures.RecordedSession
import com.cy01.link.session.Cy01LinkException
import com.cy01.link.session.Cy01SessionImpl
import com.cy01.link.session.ReconnectPolicy
import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Residency
import com.cy01.protocol.Cy01CommandRisk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end verification of the Opus decoder seam against the real 6 September 2026
 * stand-in for the hardware burst ([MIC_BURST]).
 *
 * Drives [OpusMicrophoneSource] through a real [Cy01SessionImpl] wired to [FixtureGattLink],
 * proving that:
 * 1. The 40-frame BLE `0x59` burst yields exactly 40 [PcmChunk]s in order.
 * 2. Notification boundaries are strictly preserved: every 40-byte Opus packet is handed
 *    to the decoder intact with its padding bytes, never coalesced or stripped.
 * 3. Chunks are 16 kHz mono wideband, tagged [CaptureOrigin.AMBIENT] and [Residency.ON_DEVICE_ONLY].
 * 4. The decoder lifecycle is strictly confined to the capture flow.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OpusSeamFixtureTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Test
    fun `the 40-frame stand-in decodes to 40 16-kHz PCM chunks`() = runTest(dispatcher) {
        val session = session(connectOnce { FixtureGattLink.fromResource(MIC_BURST) })
        val source = OpusMicrophoneSource(
            session = session,
            decoders = SilentOpusDecoders,
            origin = CaptureOrigin.AMBIENT,
        )

        val chunks = mutableListOf<PcmChunk>()
        // Subscribe before session.start() because the event flow does not replay earlier frames.
        backgroundScope.launch { source.open().collect { chunks.add(it) } }

        session.start()

        assertEquals("generated burst carries exactly 40 Opus frames", 40, chunks.size)
        assertTrue("all chunks must contain 320 samples", chunks.all { it.samples.size == OpusDecoder.SAMPLES_PER_FRAME })
        assertTrue("placeholder samples must be silence (0)", chunks.all { chunk -> chunk.samples.all { it.toInt() == 0 } })
        assertTrue("chunks must be 16 kHz mono", chunks.all { it.sampleRateHz == PcmChunk.SAMPLE_RATE_HZ && it.channels == 1 })
        assertTrue("ambient audio must be on-device only", chunks.all {
            it.provenance.origin == CaptureOrigin.AMBIENT && it.provenance.residency == Residency.ON_DEVICE_ONLY
        })
    }

    @Test
    fun `notification boundaries and raw payloads are preserved byte-for-byte`() = runTest(dispatcher) {
        val decoder = InspectingDecoder()
        val session = session(connectOnce { FixtureGattLink.fromResource(MIC_BURST) })
        val source = OpusMicrophoneSource(
            session = session,
            decoders = { decoder },
            origin = CaptureOrigin.AMBIENT,
        )

        val chunks = mutableListOf<PcmChunk>()
        backgroundScope.launch { source.open().collect { chunks.add(it) } }

        session.start()

        // Extract expected payloads directly from the raw NDJSON resource
        val expectedPayloads = RecordedSession.loadResource(MIC_BURST).entries
            .filterIsInstance<RecordedEntry.Notify>()
            .map { it.bytes() }
            .filter { it.size >= 2 && (it[1].toInt() and 0xFF) == 0x59 }
            // Drop protocol header (opcode 0x59 + len16 + crc16 = 6 bytes)
            .map { it.copyOfRange(6, it.size) }

        assertEquals(40, expectedPayloads.size)
        assertEquals(40, decoder.receivedFrames.size)

        for (i in 0 until 40) {
            assertArrayEquals(
                "frame $i must match the raw fixture payload without truncation or coalescing",
                expectedPayloads[i],
                decoder.receivedFrames[i],
            )
        }
    }

    @Test
    fun `decoder lifecycle is tied to the capture collection`() = runTest(dispatcher) {
        val decoder = InspectingDecoder()
        val session = session(connectOnce { FixtureGattLink.fromResource(MIC_BURST) })
        val source = OpusMicrophoneSource(
            session = session,
            decoders = { decoder },
            origin = CaptureOrigin.AMBIENT,
        )

        val chunks = mutableListOf<PcmChunk>()
        val job = backgroundScope.launch { source.open().collect { chunks.add(it) } }

        session.start()

        job.cancel()
        assertEquals("decoder must be closed exactly once when capture concludes", 1, decoder.closedCount)
    }

    // --- harness -------------------------------------------------------------

    private fun TestScope.session(
        connect: suspend (Boolean) -> Result<GattLink>,
    ) = Cy01SessionImpl(
        scope = backgroundScope,
        connect = connect,
        policy = ReconnectPolicy(),
        clock = { testScheduler.currentTime },
        permittedRisks = setOf(Cy01CommandRisk.READ_ONLY),
    )

    private fun connectOnce(link: () -> GattLink): suspend (Boolean) -> Result<GattLink> {
        var served = false
        return {
            if (served) {
                Result.failure(Cy01LinkException(DisconnectCause.LocalRequest))
            } else {
                served = true
                Result.success(link())
            }
        }
    }

    private class InspectingDecoder : OpusDecoder {
        val receivedFrames = mutableListOf<ByteArray>()
        var closedCount = 0
            private set

        override fun decode(frame: OpusFrame): ShortArray {
            receivedFrames.add(frame.bytes.clone())
            return ShortArray(OpusDecoder.SAMPLES_PER_FRAME)
        }

        override fun close() {
            closedCount++
        }
    }

    private companion object {
        const val MIC_BURST = "fixtures/microphone-burst-start-to-stop.ndjson"
    }
}
