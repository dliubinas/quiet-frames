package com.cy01.fixtures

import com.cy01.protocol.Cy01CommandRisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordedSessionLoaderTest {
    @Test
    fun parsesMetaAndEveryEntryKind() {
        val ndjson = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"2026-08-28T09:00:00Z","device":{"name":"CY 01_0000","fw":"1.00.00_00000"},"phone":{"model":"Test Phone","sdk":36},"app":"0.3.0","mtu":517}
            {"t":0,"kind":"gatt","event":"connectionStateChange","status":0,"state":2}
            {"t":1234,"kind":"notify","char":"de5bf729","hex":"BC 73 03 00 74 A1 05 32 00"}
            {"t":1250,"kind":"write","char":"de5bf72a","hex":"BC 42 02 00 01 B0 00 00","name":"battery","risk":"READ_ONLY"}
            {"t":1400,"kind":"note","text":"pressed top button once"}
        """.trimIndent()

        val session = RecordedSession.parse(ndjson)

        assertEquals(1, session.meta.v)
        assertEquals("s1", session.meta.sessionId)
        assertEquals("CY 01_0000", session.meta.device.name)
        assertEquals("1.00.00_00000", session.meta.device.fw)
        assertEquals("Test Phone", session.meta.phone.model)
        assertEquals(36, session.meta.phone.sdk)
        assertEquals("0.3.0", session.meta.app)
        assertEquals(517, session.meta.mtu)
        // Older metadata can omit provenance. Load it as unspecified so replay
        // can distinguish it from a measured trace.
        assertEquals(Provenance.UNSPECIFIED, session.meta.provenance)

        assertEquals(4, session.entries.size)

        val gatt = session.entries[0] as RecordedEntry.GattEvent
        assertEquals(0L, gatt.t)
        assertEquals("connectionStateChange", gatt.event)
        assertEquals(0, gatt.status)
        assertEquals(2, gatt.state)

        val notify = session.entries[1] as RecordedEntry.Notify
        assertEquals(1234L, notify.t)
        assertEquals("de5bf729", notify.char)
        assertEquals("BC 73 03 00 74 A1 05 32 00", notify.hex)

        val write = session.entries[2] as RecordedEntry.Write
        assertEquals(1250L, write.t)
        assertEquals("de5bf72a", write.char)
        assertEquals("battery", write.name)
        assertEquals(Cy01CommandRisk.READ_ONLY, write.risk)

        val note = session.entries[3] as RecordedEntry.Note
        assertEquals(1400L, note.t)
        assertEquals("pressed top button once", note.text)

        assertEquals(listOf(notify), session.notifies)
        assertEquals(listOf(write), session.writes)
    }

    @Test
    fun notifyBytesDecodeTheRecordedHex() {
        val session = minimalSessionWithOneNotify("BC 73 03 00 74 A1 05 32 00")

        val bytes = session.notifies.single().bytes()

        assertEquals(9, bytes.size)
        assertEquals(0xBC.toByte(), bytes[0])
    }

    @Test
    fun optionalGattFieldsAreNullWhenAbsent() {
        val ndjson = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23}
            {"t":0,"kind":"gatt","event":"boundaryLost","status":null,"state":null}
        """.trimIndent()

        val session = RecordedSession.parse(ndjson)

        val gatt = session.entries.single() as RecordedEntry.GattEvent
        assertNull(gatt.status)
        assertNull(gatt.state)
    }

    @Test
    fun writeWithoutNameOrRiskParsesWithNullOptionalFields() {
        val ndjson = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23}
            {"t":0,"kind":"write","char":"de5bf72a","hex":"BC 42 02 00 01 B0 00 00"}
        """.trimIndent()

        val write = RecordedSession.parse(ndjson).writes.single()

        assertNull(write.name)
        assertNull(write.risk)
    }

    @Test
    fun firstLineMustBeMeta() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            RecordedSession.parse("""{"t":0,"kind":"note","text":"oops"}""")
        }
        assertTrue("message should mention meta", error.message!!.contains("meta"))
    }

    @Test
    fun unknownEntryKindIsRejectedRatherThanSkipped() {
        val ndjson = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23}
            {"t":0,"kind":"mystery"}
        """.trimIndent()

        assertThrows(IllegalArgumentException::class.java) { RecordedSession.parse(ndjson) }
    }

    @Test
    fun unknownRiskValueIsRejected() {
        val ndjson = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23}
            {"t":0,"kind":"write","char":"de5bf72a","hex":"BC 42 02 00 01 B0 00 00","name":"battery","risk":"DELETES_EVERYTHING"}
        """.trimIndent()

        assertThrows(IllegalArgumentException::class.java) { RecordedSession.parse(ndjson) }
    }

    @Test
    fun provenanceIsReadFromTheMetaLine() {
        val hardware = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23,"provenance":"HARDWARE"}
        """.trimIndent()
        val synthetic = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23,"provenance":"SYNTHETIC"}
        """.trimIndent()

        assertEquals(Provenance.HARDWARE, RecordedSession.parse(hardware).meta.provenance)
        assertEquals(Provenance.SYNTHETIC, RecordedSession.parse(synthetic).meta.provenance)
    }

    @Test
    fun unknownProvenanceValueIsRejectedRatherThanDowngradedToUnspecified() {
        // Reject typos so a misspelled hardware label cannot silently turn a
        // measured trace into one of unknown origin.
        val ndjson = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23,"provenance":"HARDWAR"}
        """.trimIndent()

        val error = assertThrows(IllegalArgumentException::class.java) { RecordedSession.parse(ndjson) }

        assertTrue("message should name the bad value", error.message!!.contains("HARDWAR"))
    }

    @Test
    fun aTruncatedFinalLineIsDroppedButEverythingBeforeItStillLoads() {
        // Simulates a process death partway through writing the last line: the
        // file ends mid-string, with no closing quote or brace.
        val ndjson = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23}
            {"t":0,"kind":"note","text":"hello"}
            {"t":10,"kind":"notify","char":"de5bf729","hex":"BC 42
        """.trimIndent()

        val session = RecordedSession.parse(ndjson)

        assertEquals(1, session.entries.size)
        assertEquals("hello", (session.entries.single() as RecordedEntry.Note).text)
    }

    @Test
    fun aTruncatedLineThatIsNotLastStillFailsLoudly() {
        // Only the very last line can be a crash-truncated partial write; a
        // broken line anywhere else is genuine corruption and must not be
        // silently swallowed.
        val ndjson = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23}
            {"t":0,"kind":"note","text":"hello
            {"t":10,"kind":"note","text":"world"}
        """.trimIndent()

        assertThrows(IllegalArgumentException::class.java) { RecordedSession.parse(ndjson) }
    }

    @Test
    fun blankLinesBetweenEntriesAreIgnored() {
        val ndjson = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23}

            {"t":0,"kind":"note","text":"hello"}

        """.trimIndent()

        val session = RecordedSession.parse(ndjson)

        assertEquals(1, session.entries.size)
    }

    @Test
    fun loadsABundledFixtureResource() {
        val session = RecordedSession.loadResource("fixtures/probe-offline-replay-demo.ndjson")

        assertEquals("fixture-probe-offline-replay-demo", session.meta.sessionId)
        assertEquals(517, session.meta.mtu)
        assertEquals(8, session.notifies.size)
    }

    @Test
    fun missingResourceThrowsAClearError() {
        assertThrows(java.io.FileNotFoundException::class.java) {
            RecordedSession.loadResource("fixtures/does-not-exist.ndjson")
        }
    }

    private fun minimalSessionWithOneNotify(hex: String): RecordedSession {
        val ndjson = """
            {"v":1,"kind":"meta","sessionId":"s1","startedAt":"t","device":{"name":"n","fw":"f"},"phone":{"model":"m","sdk":1},"app":"a","mtu":23}
            {"t":0,"kind":"notify","char":"de5bf729","hex":"$hex"}
        """.trimIndent()
        return RecordedSession.parse(ndjson)
    }
}
