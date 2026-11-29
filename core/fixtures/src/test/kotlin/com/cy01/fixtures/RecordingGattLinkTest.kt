package com.cy01.fixtures

import com.cy01.link.GattLink
import com.cy01.link.WriteResult
import com.cy01.protocol.Cy01NotificationDecoder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.StringWriter
import java.io.Writer

class RecordingGattLinkTest {

    // --- meta / MTU ---

    @Test
    fun metaMtuReflectsTheValueAtFirstRecordedEventNotConstruction() = runBlocking {
        val fake = FakeGattLink(initialMtu = 23)
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(fake, sink, testInfo())

        // Negotiation "completes" only after the decorator is constructed -
        // the exact ordering a real connection produces.
        fake.mtuState.value = 517
        recordingLink.note("first event after negotiation")
        recordingLink.close()

        val session = RecordedSession.parse(sink.toString())
        assertEquals(517, session.meta.mtu)
    }

    @Test
    fun metaIsWrittenExactlyOnceEvenAcrossManyEvents() = runBlocking {
        val fake = FakeGattLink(initialMtu = 517)
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(fake, sink, testInfo())

        recordingLink.note("one")
        recordingLink.note("two")
        recordingLink.close()

        val lines = sink.toString().lineSequence().filter { it.isNotBlank() }.toList()
        assertEquals(1, lines.count { it.contains("\"kind\":\"meta\"") })
    }

    // --- raw taps: notify / write, before any decoding ---

    @Test
    fun notifyPayloadsAreRecordedAsRawBytesRegardlessOfValidity() = runBlocking {
        val validLooking = Hex.decode("BC 73 02 00 C1 80 03 01")
        val garbage = byteArrayOf(0x00, 0x01, 0x02) // not even BC-framed; must still be captured intact
        val fake = FakeGattLink(initialMtu = 517, notifyBytes = listOf(validLooking, garbage))
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(fake, sink, testInfo())

        recordingLink.notifications.toList()
        recordingLink.close()

        val notifies = RecordedSession.parse(sink.toString()).notifies
        assertEquals(2, notifies.size)
        assertArrayEquals(validLooking, notifies[0].bytes())
        assertArrayEquals(garbage, notifies[1].bytes())
    }

    @Test
    fun writePayloadsAreRecordedWithNoNameOrRiskAttached() = runBlocking {
        val fake = FakeGattLink(initialMtu = 517)
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(fake, sink, testInfo())

        recordingLink.write(Hex.decode("BC 42 02 00 01 B0 00 00"))
        recordingLink.close()

        val write = RecordedSession.parse(sink.toString()).writes.single()
        assertEquals("BC 42 02 00 01 B0 00 00", write.hex)
        assertNull(write.name)
        assertNull(write.risk)
    }

    // --- connection-state signals derived from the existing GattLink surface ---

    @Test
    fun nonSuccessWriteResultsAreRecordedAsGattEvents() = runBlocking {
        val fake = FakeGattLink(initialMtu = 517)
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(fake, sink, testInfo())

        fake.nextWriteResult = WriteResult.NotConnected
        recordingLink.write(byteArrayOf(1))
        fake.nextWriteResult = WriteResult.TimedOut
        recordingLink.write(byteArrayOf(2))
        fake.nextWriteResult = WriteResult.Failed(133)
        recordingLink.write(byteArrayOf(3))
        fake.nextWriteResult = WriteResult.Success
        recordingLink.write(byteArrayOf(4))
        recordingLink.close()

        val gattEvents = RecordedSession.parse(sink.toString()).entries.filterIsInstance<RecordedEntry.GattEvent>()
        assertTrue(gattEvents.any { it.event == "writeNotConnected" })
        assertTrue(gattEvents.any { it.event == "writeTimedOut" })
        assertTrue(gattEvents.any { it.event == "writeFailed" && it.status == 133 })
        // a successful write must not have produced a spurious gatt event
        assertEquals(3, gattEvents.count { it.event.startsWith("write") })
    }

    @Test
    fun explicitGattEventsFromTheCallerAreRecorded() = runBlocking {
        val fake = FakeGattLink(initialMtu = 517)
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(fake, sink, testInfo())

        // What a device/link BluetoothGattCallback.onConnectionStateChange would call.
        recordingLink.recordGattEvent("connectionStateChange", status = 0, state = 2)
        recordingLink.close()

        val gatt = RecordedSession.parse(sink.toString())
            .entries.filterIsInstance<RecordedEntry.GattEvent>()
            .first { it.event == "connectionStateChange" }
        assertEquals(0, gatt.status)
        assertEquals(2, gatt.state)
    }

    @Test
    fun closeRecordsALocalCloseEventExactlyOnce() = runBlocking {
        val fake = FakeGattLink(initialMtu = 517)
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(fake, sink, testInfo())
        recordingLink.note("hi")

        recordingLink.close()
        recordingLink.close() // idempotent: must not duplicate the event

        val gattEvents = RecordedSession.parse(sink.toString()).entries.filterIsInstance<RecordedEntry.GattEvent>()
        assertEquals(1, gattEvents.count { it.event == "localClose" })
        assertTrue(fake.closeCalled)
    }

    // --- operator notes ---

    @Test
    fun noteRoundTripsExactly() = runBlocking {
        val fake = FakeGattLink(initialMtu = 517)
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(fake, sink, testInfo())

        recordingLink.note("pressed top button once")
        recordingLink.close()

        val note = RecordedSession.parse(sink.toString()).entries.filterIsInstance<RecordedEntry.Note>().single()
        assertEquals("pressed top button once", note.text)
    }

    // --- never breaks the underlying link ---

    @Test
    fun aFailingSinkNeverBreaksNotificationsOrWrites() = runBlocking {
        val fake = FakeGattLink(
            initialMtu = 517,
            notifyBytes = listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5, 6)),
        )
        var reportedFailures = 0
        val recordingLink = RecordingGattLink(
            delegate = fake,
            sink = ThrowingWriter(),
            info = testInfo(),
            onRecordingFailure = { reportedFailures++ },
        )

        val notifications = recordingLink.notifications.toList()
        assertEquals(2, notifications.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), notifications[0])
        assertArrayEquals(byteArrayOf(4, 5, 6), notifications[1])

        assertEquals(WriteResult.Success, recordingLink.write(byteArrayOf(9)))
        assertEquals(1, fake.writesReceived.size)

        recordingLink.close()
        assertTrue("the real link must still be closed even though the sink is broken", fake.closeCalled)
        assertTrue("every failed sink write should have been reported", reportedFailures > 0)
    }

    // --- round trip: record -> load -> replay ---

    @Test
    fun recordingAReplayedFixtureProducesAnIdenticalNotificationSequenceOnRoundTrip() = runBlocking {
        val original = RecordedSession.loadResource("fixtures/top-button-single-press-mic-start.ndjson")
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(FixtureGattLink(original), sink, infoFrom(original))

        val recorded = recordingLink.notifications.toList()
        recordingLink.close()

        val reloaded = RecordedSession.parse(sink.toString())
        assertEquals(original.meta.mtu, reloaded.meta.mtu)

        val replayed = FixtureGattLink(reloaded).notifications.toList()

        assertEquals(recorded.map { Hex.encode(it) }, replayed.map { Hex.encode(it) })
        val recordedKinds = recorded.map { Cy01NotificationDecoder.decode(it).event().kind() }
        val replayedKinds = replayed.map { Cy01NotificationDecoder.decode(it).event().kind() }
        assertEquals(recordedKinds, replayedKinds)
    }

    @Test
    fun recordingWritesRoundTripsAndReplaysSuccessfully() = runBlocking {
        val original = RecordedSession.loadResource("fixtures/safe-queries-battery-media-volume.ndjson")
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(FixtureGattLink(original), sink, infoFrom(original))

        for (recordedWrite in original.writes) {
            assertEquals(WriteResult.Success, recordingLink.write(recordedWrite.bytes()))
        }
        val notifications = recordingLink.notifications.toList()
        recordingLink.close()

        val reloaded = RecordedSession.parse(sink.toString())
        val replay = FixtureGattLink(reloaded)
        for (reloadedWrite in reloaded.writes) {
            assertEquals(WriteResult.Success, replay.write(reloadedWrite.bytes()))
        }
        assertTrue(replay.allRecordedWritesConsumed())
        assertEquals(notifications.map { Hex.encode(it) }, replay.notifications.toList().map { Hex.encode(it) })
    }

    // --- crash tolerance ---

    @Test
    fun aRecordingTruncatedMidLineStillLoadsEveryCompleteLineBeforeIt() = runBlocking {
        val fake = FakeGattLink(initialMtu = 517)
        val sink = StringWriter()
        val recordingLink = RecordingGattLink(fake, sink, testInfo())

        recordingLink.note("one")
        recordingLink.note("two")
        recordingLink.recordGattEvent("connectionStateChange", status = 0, state = 2) // the "crash" happens mid-way through this line

        val fullText = sink.toString()
        val withoutTrailingNewline = fullText.removeSuffix("\n")
        val lastLineStart = withoutTrailingNewline.lastIndexOf('\n') + 1
        val midpointOfLastLine = lastLineStart + (withoutTrailingNewline.length - lastLineStart) / 2
        val truncated = withoutTrailingNewline.substring(0, midpointOfLastLine)

        val recovered = RecordedSession.parse(truncated)

        assertEquals(2, recovered.entries.size)
        assertEquals("one", (recovered.entries[0] as RecordedEntry.Note).text)
        assertEquals("two", (recovered.entries[1] as RecordedEntry.Note).text)
    }

    // --- append-only file sink ---

    @Test
    fun toFileFactoryAppendsRatherThanTruncates() = runBlocking {
        val tempFile = File.createTempFile("recording-gatt-link-test", ".ndjson")
        tempFile.deleteOnExit()
        try {
            val firstLink = RecordingGattLink.toFile(FakeGattLink(initialMtu = 517), tempFile, testInfo())
            firstLink.note("first open")
            firstLink.close()

            val secondLink = RecordingGattLink.toFile(FakeGattLink(initialMtu = 517), tempFile, testInfo())
            secondLink.note("second open, appended")
            secondLink.close()

            // Two opens against the same file must both be present, not the second overwriting the first.
            val lineCount = tempFile.readText().lineSequence().count { it.isNotBlank() }
            assertEquals(6, lineCount) // (meta + note + localClose), twice
        } finally {
            tempFile.delete()
        }
    }

    /** Wrapped around a [FakeGattLink] in every test here, so nothing it records is a measurement. */
    private fun testInfo(): RecordingGattLink.Info = RecordingGattLink.Info(
        sessionId = "test-session",
        startedAt = "2026-09-05T00:00:00Z",
        device = DeviceInfo(name = "CY 01_0000", fw = "1.00.00_00000"),
        phone = PhoneInfo(model = "Test Phone", sdk = 36),
        app = "0.4.0",
        provenance = Provenance.SYNTHETIC,
    )

    /**
     * Re-recording a replayed session carries the original's provenance
     * forward: replaying a hardware capture through [FixtureGattLink] does not
     * make the copy synthetic, and replaying an authored one does not make it
     * measured.
     */
    private fun infoFrom(session: RecordedSession): RecordingGattLink.Info = RecordingGattLink.Info(
        sessionId = "round-trip-of-${session.meta.sessionId}",
        startedAt = session.meta.startedAt,
        device = session.meta.device,
        phone = session.meta.phone,
        app = session.meta.app,
        provenance = session.meta.provenance,
    )

    /** A [Writer] that always fails, standing in for a full disk or a revoked storage permission. */
    private class ThrowingWriter : Writer() {
        override fun write(cbuf: CharArray, off: Int, len: Int): Unit = throw IOException("disk full")
        override fun flush(): Unit = throw IOException("disk full")
        override fun close(): Unit = throw IOException("disk full")
    }

    /** A minimal, fully controllable [GattLink] test double. */
    private class FakeGattLink(
        initialMtu: Int,
        private val notifyBytes: List<ByteArray> = emptyList(),
    ) : GattLink {
        val mtuState = MutableStateFlow(initialMtu)
        override val mtu: StateFlow<Int> = mtuState

        var nextWriteResult: WriteResult = WriteResult.Success
        val writesReceived = mutableListOf<ByteArray>()

        var closeCalled = false
            private set

        override val notifications: Flow<ByteArray> = flow {
            for (bytes in notifyBytes) emit(bytes)
        }

        override suspend fun write(bytes: ByteArray): WriteResult {
            writesReceived.add(bytes)
            return nextWriteResult
        }

        override fun close() {
            closeCalled = true
        }
    }
}
