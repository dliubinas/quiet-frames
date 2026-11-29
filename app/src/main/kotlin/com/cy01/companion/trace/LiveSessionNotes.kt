package com.cy01.companion.trace

import com.cy01.fixtures.RecordingGattLink
import com.cy01.fixtures.RecordedEntry
import com.cy01.link.GattLink
import java.io.File

/** Notes and raw notification boundaries share the current hardware trace and its time origin. */
class LiveSessionNotes : SessionNotes {
    private var active: RecordingGattLink? = null
    @Volatile private var recordingFailure: Exception? = null

    fun record(link: GattLink, file: File, info: RecordingGattLink.Info): GattLink {
        val recording = try {
            check(active == null) { "Close the previous hardware trace before replacing it." }
            recordingFailure = null
            RecordingGattLink.toFile(link, file, info, onRecordingFailure = { recordingFailure = it })
        } catch (failure: Exception) {
            link.close()
            throw failure
        }
        active = recording
        return object : GattLink by recording {
            override fun close() {
                if (active === recording) active = null
                recording.close()
            }
        }
    }

    override suspend fun addNote(text: String): Result<Unit> {
        val recording = active ?: return Result.failure(IllegalStateException("Connect glasses before adding a session note."))
        recording.note(text)
        return recordingFailure?.let { Result.failure(it) } ?: Result.success(Unit)
    }

    fun recordCapture(entry: RecordedEntry.Capture) {
        val recording = active ?: throw IllegalStateException("No active hardware trace for capture ${entry.event}")
        recording.recordCapture(entry)
        recordingFailure?.let { throw it }
    }
}
