package com.cy01.fixtures

import com.cy01.protocol.Cy01Event
import com.cy01.protocol.Cy01FrameAssembler
import com.cy01.protocol.Cy01NotificationDecoder
import com.cy01.protocol.Cy01ThumbnailAssembler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline regression tests exercise the production decoders and assembler using generated
 * stand-ins for recorded query, microphone and thumbnail sessions. Packet layouts, notification
 * boundaries and timing are the test inputs. Device information, counts, audio and JPEG data are
 * generated.
 */
class HardwareSessionFixtureTest {

    /**
     * Decodes every whole-packet notification in a recorded session, dropping
     * fragments the strict whole-packet decoder must reject. This is the
     * probe's own pipeline, so these tests exercise exactly the code a live
     * session runs.
     */
    private fun decodedEvents(path: String): List<Cy01Event> =
        RecordedSession.loadResource(path).entries
            .filterIsInstance<RecordedEntry.Notify>()
            .map { Cy01NotificationDecoder.decode(it.bytes()) }
            .filter { it.valid }
            .map { it.event() }

    /** The generated solicited responses use the same opcodes as their requests. */
    @Test
    fun `safe queries are answered on the opcode they were sent with`() {
        val session = RecordedSession.loadResource("fixtures/safe-query-responses.ndjson")

        val requested = session.writes.map { it.bytes()[1].toInt() and 0xff }
        val answered = session.entries
            .filterIsInstance<RecordedEntry.Notify>()
            .map { it.bytes()[1].toInt() and 0xff }
            .filter { it != 0x73 }

        assertEquals(listOf(0x42, 0x43, 0x41, 0x51), requested)
        assertEquals("each response echoes its request opcode", requested, answered)
    }

    /**
     * Every generated solicited response decodes to a named event with the stand-in values.
     */
    @Test
    fun `every solicited response in the fixture decodes to a named event`() {
        val events = decodedEvents("fixtures/safe-query-responses.ndjson")

        assertEquals(4, events.size)
        assertTrue(
            "no fixture response should decode as unknown",
            events.none { it.kind() == Cy01Event.Kind.UNKNOWN },
        )

        val battery = events[0]
        assertEquals(Cy01Event.Kind.BATTERY, battery.kind())
        assertEquals(100, battery.values()["percent"])
        assertEquals(0, battery.values()["charging"])

        val deviceInfo = events[1]
        assertEquals(Cy01Event.Kind.DEVICE_INFO, deviceInfo.kind())
        assertEquals("DEMO_FW_1.00.00_00000", deviceInfo.text()["mainFirmware"])
        assertEquals("DEMO_HW_1.0", deviceInfo.text()["hardware"])
        assertEquals("DEMO_WIFI_FW_1.00.00_00000000", deviceInfo.text()["wifiFirmware"])
        assertEquals("DEMO_WIFI_HW_V1", deviceInfo.text()["wifiHardware"])

        val mediaCounts = events[2]
        assertEquals(Cy01Event.Kind.MEDIA_COUNTS, mediaCounts.kind())
        assertEquals(7, mediaCounts.values()["photos"])
        assertEquals(2, mediaCounts.values()["videos"])
        assertEquals(4, mediaCounts.values()["recordings"])

        val volume = events[3]
        assertEquals(Cy01Event.Kind.VOLUME, volume.kind())
        assertEquals(11, volume.values()["music"])
        assertEquals(15, volume.values()["call"])
        assertEquals(10, volume.values()["system"])
        assertEquals(3, volume.values()["activeMode"])
    }

    /**
     * The device-information payload is a length-prefixed block of four strings,
     * with the same little-endian lengths and ASCII encoding as the observed response.
     */
    @Test
    fun `device information decodes to the four firmware and hardware strings`() {
        val session = RecordedSession.loadResource("fixtures/safe-query-responses.ndjson")
        val payload = session.entries
            .filterIsInstance<RecordedEntry.Notify>()
            .map { it.bytes() }
            .first { it[1].toInt() and 0xff == 0x43 }
            .drop(6)

        // Layout: discriminator, then four little-endian 16-bit lengths, then the
        // strings concatenated with no separators.
        val lengths = (0 until 4).map {
            (payload[1 + it * 2].toInt() and 0xff) or ((payload[2 + it * 2].toInt() and 0xff) shl 8)
        }
        assertEquals(listOf(21, 11, 29, 15), lengths)

        var offset = 9
        val strings = lengths.map { length ->
            String(payload.subList(offset, offset + length).toByteArray(), Charsets.US_ASCII)
                .also { offset += length }
        }
        assertEquals(
            listOf(
                "DEMO_FW_1.00.00_00000",
                "DEMO_HW_1.0",
                "DEMO_WIFI_FW_1.00.00_00000000",
                "DEMO_WIFI_HW_V1",
            ),
            strings,
        )
    }

    /**
     * The generated burst preserves the recorded opening and closing report shapes. In the
     * live record, the stop report followed the final captured audio frame.
     */
    @Test
    fun `the generated microphone burst starts with 03 01 and ends with 0A 01`() {
        val session = RecordedSession.loadResource(
            "fixtures/microphone-burst-start-to-stop.ndjson",
        )
        val notifies = session.entries.filterIsInstance<RecordedEntry.Notify>()

        assertEquals("BC 73 02 00 C0 80 03 01", notifies.first().hex)
        assertEquals("BC 73 02 00 C6 D0 0A 01", notifies.last().hex)
    }

    /** The decoder sees start and stop reports around the generated Opus frames. */
    @Test
    fun `the generated microphone burst decodes as started, an Opus run, then stopped`() {
        val events = decodedEvents("fixtures/microphone-burst-start-to-stop.ndjson")

        assertEquals(Cy01Event.Kind.MICROPHONE_STARTED, events.first().kind())
        assertEquals(Cy01Event.Kind.MICROPHONE_STOPPED, events.last().kind())
        assertTrue(
            "everything between the two reports should be Opus frames",
            events.drop(1).dropLast(1).all { it.kind() == Cy01Event.Kind.OPUS_AUDIO },
        )
    }

    /**
     * The recognition report carries generated photo id 66, the same id the `0xFD`
     * fragments echo in their headers, as the reassembly test below verifies
     * against the same fixture. That id, not a constant, is what ties a
     * thumbnail fetch to its photo.
     */
    @Test
    fun `the recognition report decodes with the photo id its fragments echo`() {
        val events = decodedEvents("fixtures/recognition-photo-thumbnail-384x288.ndjson")

        assertEquals(1, events.size)
        assertEquals(Cy01Event.Kind.RECOGNITION_PHOTO_READY, events[0].kind())
        assertEquals(66, events[0].values()["photoId"])
    }

    /**
     * The generated stream uses 40-byte Opus payloads and preserves the roughly 20 ms average
     * recorded interval.
     */
    @Test
    fun `generated opus frames preserve payload size and average interval`() {
        val session = RecordedSession.loadResource(
            "fixtures/microphone-burst-start-to-stop.ndjson",
        )
        val opus = session.entries
            .filterIsInstance<RecordedEntry.Notify>()
            .filter { it.bytes()[1].toInt() and 0xff == 0x59 }

        assertTrue("expected a run of Opus frames, got ${opus.size}", opus.size >= 20)
        assertTrue(
            "every frame should carry a 40-byte payload",
            opus.all { it.bytes().size == 46 },
        )

        val span = opus.last().t - opus.first().t
        val perFrame = span.toDouble() / (opus.size - 1)
        assertTrue("expected ~20ms per frame, measured $perFrame", perFrame in 15.0..25.0)
    }

    /**
     * The end-to-end thumbnail path through the production assembler: the
     * recognition event, then 25 fragments that reassemble into a complete
     * 384x288 JPEG.
     *
     * The response was about 1 KB in the live capture, larger than one
     * notification at MTU 517. The whole-packet decoder requires reassembly.
     * This offline regression uses a generated JPEG with the observed
     * fragment layout and resolution.
     */
    @Test
    fun `generated fragments assemble through Cy01ThumbnailAssembler into a complete 384x288 jpeg`() {
        val session = RecordedSession.loadResource(
            "fixtures/recognition-photo-thumbnail-384x288.ndjson",
        )

        val frameAssembler = Cy01FrameAssembler()
        val thumbnailAssembler = Cy01ThumbnailAssembler()
        var result = thumbnailAssembler.result()
        for (notify in session.entries.filterIsInstance<RecordedEntry.Notify>()) {
            for (outcome in frameAssembler.accept(notify.bytes())) {
                val frame = outcome.frame()
                if (outcome.crcFailed() || frame == null) {
                    continue
                }
                result = thumbnailAssembler.accept(frame)
            }
        }

        assertEquals(Cy01ThumbnailAssembler.Status.COMPLETE, result.status())
        assertEquals("photo id carried by the recognition event", 66, result.photoId())
        assertEquals(25, result.fragmentsReceived())
        assertEquals(24, result.highestContiguousIndex())
        assertEquals("every fixture fragment must parse", 0, thumbnailAssembler.malformedFragmentCount())
        assertEquals(0, thumbnailAssembler.noPendingPhotoCount())
        assertEquals(0, thumbnailAssembler.foreignFragmentCount())

        val jpeg = result.jpeg()!!
        assertEquals(24_984, jpeg.size)
        assertEquals("JPEG start of image", 0xFF to 0xD8, (jpeg[0].toInt() and 0xff) to (jpeg[1].toInt() and 0xff))
        assertEquals(
            "JPEG end of image",
            0xFF to 0xD9,
            (jpeg[jpeg.size - 2].toInt() and 0xff) to (jpeg[jpeg.size - 1].toInt() and 0xff),
        )
        assertEquals(384 to 288, jpegDimensions(jpeg))
    }

    /** Reads width and height out of the JPEG start-of-frame segment. */
    private fun jpegDimensions(jpeg: ByteArray): Pair<Int, Int> {
        var i = 2
        while (i < jpeg.size - 1) {
            if ((jpeg[i].toInt() and 0xff) != 0xFF) {
                i++
                continue
            }
            val marker = jpeg[i + 1].toInt() and 0xff
            if (marker == 0xD8 || marker == 0xD9 || marker in 0xD0..0xD7) {
                i += 2
                continue
            }
            val segmentLength = ((jpeg[i + 2].toInt() and 0xff) shl 8) or (jpeg[i + 3].toInt() and 0xff)
            if (marker in 0xC0..0xC2) {
                val height = ((jpeg[i + 5].toInt() and 0xff) shl 8) or (jpeg[i + 6].toInt() and 0xff)
                val width = ((jpeg[i + 7].toInt() and 0xff) shl 8) or (jpeg[i + 8].toInt() and 0xff)
                return width to height
            }
            i += 2 + segmentLength
        }
        throw AssertionError("no start-of-frame marker found")
    }
}
