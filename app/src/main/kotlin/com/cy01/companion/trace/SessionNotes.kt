package com.cy01.companion.trace

import com.cy01.fixtures.RecordedSessionEncoder
import com.cy01.fixtures.SessionMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Records operator notes into the session trace — the same NDJSON format the
 * probe and the committed fixtures use, so a trace written here loads through
 * `RecordedSession.parse` like any other capture.
 *
 * Notes are the diagnostics-screen counterpart of the probe's
 * `NOTE <text>` log lines annotate live captures, and the
 * `note` entry kind already exists in the shared schema for exactly this
 * purpose.
 */
interface SessionNotes {
    /** Appends one timestamped note. Fails without throwing on I/O errors. */
    suspend fun addNote(text: String): Result<Unit>
}

/**
 * [SessionNotes] backed by one append-only NDJSON file under [directory].
 *
 * The file opens with its `meta` line immediately — a trace with no notes yet
 * is still a well-formed session — and every line is flushed as it is written,
 * so a crash keeps every complete line (the format's own crash-safety
 * contract; see `RecordedSession`'s KDoc).
 *
 * Pure `java.io`, no Android imports: a plain JVM test can write to a temp
 * directory and read the file back through the loader. Phone identity is a
 * constructor parameter rather than a `Build` read for exactly that reason.
 */
class NdjsonSessionNotes(
    directory: File,
    private val meta: SessionMeta,
    private val clock: () -> Long = System::currentTimeMillis,
) : SessionNotes {

    private val file = File(directory, "trace-${meta.sessionId}.ndjson")

    init {
        directory.mkdirs()
        // The meta line must open the file (see RecordedSession); write it
        // eagerly so the trace is well-formed from the moment it exists. If
        // even this cannot be written — no storage, say — the app keeps
        // working and every note reports its own failure instead.
        runCatching {
            file.appendText(RecordedSessionEncoder.metaLine(meta) + "\n")
        }
    }

    override suspend fun addNote(text: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            file.appendText(RecordedSessionEncoder.noteLine(clock(), text) + "\n")
        }
    }

    /** The trace file this writer owns. Tests use it to read back what was written. */
    val target: File get() = file
}
