package com.cy01.companion.trace

import com.cy01.fixtures.RecordedEntry
import com.cy01.fixtures.RecordedSession
import com.cy01.fixtures.SessionMeta
import com.cy01.fixtures.DeviceInfo
import com.cy01.fixtures.PhoneInfo
import com.cy01.fixtures.Provenance
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The whole point of writing notes through the shared NDJSON encoder is that
 * the app's trace files load back through the same loader as the committed
 * fixtures — so every test here round-trips through `RecordedSession.parse`
 * rather than asserting on raw file text.
 */
class NdjsonSessionNotesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun meta(sessionId: String = "test-session") = SessionMeta(
        v = 1,
        sessionId = sessionId,
        startedAt = "2026-09-06T00:00:00Z",
        device = DeviceInfo(name = "CY 01_0000", fw = "1.00.00_00000"),
        phone = PhoneInfo(model = "Test Phone", sdk = 36),
        app = "0.1-companion",
        mtu = 517,
        provenance = Provenance.SYNTHETIC,
    )

    @Test
    fun `an empty trace is still a well-formed session`() {
        val notes = NdjsonSessionNotes(directory = tempFolder.root, meta = meta())

        val parsed = RecordedSession.parse(notes.target.readText())

        assertEquals(meta(), parsed.meta)
        assertTrue(parsed.entries.isEmpty())
    }

    @Test
    fun `notes round-trip through the shared session format with their timestamps`() {
        var now = 1_000L
        val notes = NdjsonSessionNotes(
            directory = tempFolder.root,
            meta = meta(),
            clock = { now },
        )

        now = 2_000L
        runBlocking { assertTrue(notes.addNote("wearing the glasses now").isSuccess) }
        now = 9_000L
        runBlocking { assertTrue(notes.addNote("removed the glasses").isSuccess) }

        val parsed = RecordedSession.parse(notes.target.readText())
        val noteEntries = parsed.entries.filterIsInstance<RecordedEntry.Note>()
        assertEquals(
            listOf("wearing the glasses now" to 2_000L, "removed the glasses" to 9_000L),
            noteEntries.map { it.text to it.t },
        )
    }

    @Test
    fun `an io failure is returned not thrown`() {
        val notes = NdjsonSessionNotes(directory = tempFolder.root, meta = meta())

        // Sabotage the trace file path by putting a directory where the file
        // should be: deterministic on every filesystem, no locks needed. The
        // writer holds no open handle (each append opens, writes, closes), so
        // the file can be removed first.
        notes.target.delete()
        File(tempFolder.root, notes.target.name).mkdirs()

        val result = runBlocking { notes.addNote("this will fail") }

        // Reaching this line at all is half the assertion: a thrown I/O
        // exception would have failed the test instead of returning a value
        // the ViewModel can show next to the note box.
        assertTrue("the failure must be a value, not an exception", result.isFailure)
    }
}
