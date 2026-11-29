package com.cy01.fixtures

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecordedSessionEncoderTest {

    @Test
    fun metaLineRoundTripsThroughTheLoader() {
        val meta = SessionMeta(
            v = 1,
            sessionId = "s1",
            startedAt = "2026-09-05T00:00:00Z",
            device = DeviceInfo(name = "CY 01_0000", fw = "1.00.00_00000"),
            phone = PhoneInfo(model = "Test Phone", sdk = 36),
            app = "0.4.0",
            mtu = 517,
            provenance = Provenance.HARDWARE,
        )

        val session = RecordedSession.parse(RecordedSessionEncoder.metaLine(meta))

        assertEquals(meta, session.meta)
    }

    @Test
    fun notifyLineRoundTripsTheExactBytes() {
        val bytes = Hex.decode("BC 73 02 00 C1 80 03 01")
        val ndjson = minimalMeta() + "\n" + RecordedSessionEncoder.notifyLine(1234L, "de5bf729", bytes)

        val notify = RecordedSession.parse(ndjson).notifies.single()

        assertEquals(1234L, notify.t)
        assertEquals("de5bf729", notify.char)
        assertEquals("BC 73 02 00 C1 80 03 01", notify.hex)
    }

    @Test
    fun writeLineRoundTripsWithNoNameOrRisk() {
        val bytes = Hex.decode("BC 42 02 00 01 B0 00 00")
        val ndjson = minimalMeta() + "\n" + RecordedSessionEncoder.writeLine(5L, "de5bf72a", bytes)

        val write = RecordedSession.parse(ndjson).writes.single()

        assertEquals("de5bf72a", write.char)
        assertEquals("BC 42 02 00 01 B0 00 00", write.hex)
        // A live capture has no way to know the human-readable name or risk
        // classification of a write, only its raw bytes; that annotation is
        // added later, by hand, when a raw capture is curated into a fixture.
        assertNull(write.name)
        assertNull(write.risk)
    }

    @Test
    fun gattLineRoundTripsNullableFields() {
        val ndjson = minimalMeta() + "\n" + RecordedSessionEncoder.gattLine(0L, "connectionStateChange", status = 0, state = 2)

        val gatt = RecordedSession.parse(ndjson).entries.single() as RecordedEntry.GattEvent

        assertEquals("connectionStateChange", gatt.event)
        assertEquals(0, gatt.status)
        assertEquals(2, gatt.state)
    }

    @Test
    fun gattLineWithNullStatusAndStateRoundTrips() {
        val ndjson = minimalMeta() + "\n" + RecordedSessionEncoder.gattLine(0L, "localClose", status = null, state = null)

        val gatt = RecordedSession.parse(ndjson).entries.single() as RecordedEntry.GattEvent

        assertEquals("localClose", gatt.event)
        assertNull(gatt.status)
        assertNull(gatt.state)
    }

    @Test
    fun noteLineEscapesQuotesAndNewlines() {
        val text = "operator said \"top button\"\nthen waited"
        val ndjson = minimalMeta() + "\n" + RecordedSessionEncoder.noteLine(0L, text)

        val note = RecordedSession.parse(ndjson).entries.single() as RecordedEntry.Note

        assertEquals(text, note.text)
    }

    private fun minimalMeta(): String =
        """{"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23}"""
}
