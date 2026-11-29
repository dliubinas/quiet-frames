package com.cy01.companion.trace

import com.cy01.fixtures.*
import com.cy01.link.GattLink
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LiveSessionNotesTest {
    @Test
    fun `capture record without an active hardware trace signals failure`() {
        val notes = LiveSessionNotes()
        val failure = runCatching { notes.recordCapture(RecordedEntry.Capture(0, "routeChanged", "capture-1")) }
        assertTrue(failure.isFailure)
        assertTrue(failure.exceptionOrNull()?.message?.contains("No active hardware trace") == true)
    }
    @get:Rule val temp = TemporaryFolder()

    private fun info() = RecordingGattLink.Info(
        sessionId = "test", startedAt = "2026-09-09T00:00:00Z",
        device = DeviceInfo("fixture", "unknown"), phone = PhoneInfo("JVM", 35),
        app = "test", provenance = Provenance.SYNTHETIC,
    )

    @Test
    fun `capture route change and stop survive hardware trace round trip`() = runTest {
        val notes = LiveSessionNotes()
        val file = File(temp.root, "capture.ndjson")
        val link = notes.record(FixtureGattLink.fromResource("fixtures/safe-query-responses.ndjson"), file, info())
        try {
            notes.recordCapture(RecordedEntry.Capture(0, "start", "capture-1"))
            notes.recordCapture(RecordedEntry.Capture(0, "routeChanged", "capture-1",
                "inputRouteChanged", "BLUETOOTH_SCO -> OTHER"))
            notes.recordCapture(RecordedEntry.Capture(0, "stop", "capture-1", "inputRouteChanged"))
            val events = RecordedSession.parse(file.readText()).entries.filterIsInstance<RecordedEntry.Capture>()
            assertEquals(listOf("start", "routeChanged", "stop"), events.map { it.event })
            assertEquals("BLUETOOTH_SCO -> OTHER", events[1].route)
            assertEquals("inputRouteChanged", events[2].cause)
            assertTrue(events.all { it.t >= 0 })
            assertTrue(events.all { it.captureId == "capture-1" })
        } finally { link.close() }
    }

    @Test
    fun `raw notifications and notes share trace with explicit provenance`() = runTest {
        val notes = LiveSessionNotes()
        assertTrue(notes.addNote("not connected").isFailure)
        val file = File(temp.root, "session.ndjson")
        val link = notes.record(FixtureGattLink.fromResource("fixtures/safe-query-responses.ndjson"), file, info())
        try {
            val notifications = link.notifications.toList()
            assertTrue(notes.addNote("operator note").isSuccess)
            val parsed = RecordedSession.parse(file.readText())
            assertEquals(Provenance.SYNTHETIC, parsed.meta.provenance)
            val recorded = parsed.entries.filterIsInstance<RecordedEntry.Notify>()
            assertEquals(notifications.size, recorded.size)
            notifications.zip(recorded).forEach { (bytes, entry) -> assertArrayEquals(bytes, entry.bytes()) }
            assertEquals("operator note", parsed.entries.filterIsInstance<RecordedEntry.Note>().single().text)
        } finally { link.close() }
        assertTrue(notes.addNote("after close").isFailure)
    }

    @Test
    fun `replacement fails closes incoming transport and preserves original notes`() = runTest {
        val notes = LiveSessionNotes()
        val file = File(temp.root, "original.ndjson")
        val first = notes.record(FixtureGattLink.fromResource("fixtures/safe-query-responses.ndjson"), file, info())
        var incomingClosed = false
        val incoming = object : GattLink by FixtureGattLink.fromResource("fixtures/safe-query-responses.ndjson") {
            override fun close() { incomingClosed = true }
        }
        try {
            val replacement = runCatching { notes.record(incoming, File(temp.root, "replacement.ndjson"), info()) }
            assertTrue(replacement.isFailure)
            assertTrue(incomingClosed)
            assertTrue(notes.addNote("still original").isSuccess)
            assertEquals("still original", RecordedSession.parse(file.readText()).entries.filterIsInstance<RecordedEntry.Note>().single().text)
        } finally { first.close() }
    }
}
