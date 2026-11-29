package com.cy01.fixtures

import com.cy01.protocol.Cy01CommandRisk
import java.io.FileNotFoundException

/** Static identity of the glasses a session was captured from. */
data class DeviceInfo(val name: String, val fw: String)

/** Static identity of the phone a session was captured on. */
data class PhoneInfo(val model: String, val sdk: Int)

/**
 * Where a recorded session's bytes and, above all, its timings came from.
 *
 * Provenance distinguishes authored timelines from measurements. A live
 * Opus burst on one unit averaged 19.95 ms per frame with gaps of 2–59 ms.
 * An example with authored 40 ms gaps illustrates replay timing.
 *
 * This belongs on the meta line rather than in a [RecordedEntry.Note] because
 * a note is operator commentary: it may be absent, repeated, or about
 * anything. Every session has exactly one origin, and a reader needs it
 * before trusting a single timestamp in the file.
 */
enum class Provenance {
    /**
     * Captured from the physical CY01 over a live BLE link. The timestamps are
     * measurements, so a cadence read off one is evidence.
     */
    HARDWARE,

    /**
     * Not from the physical unit: hand-authored, converted from other logs, or
     * produced by a fake transport. The bytes may well be real, copied out of
     * a capture; the *timings* are illustrative spacing and must never be
     * cited as a measurement.
     */
    SYNTHETIC,

    /**
     * Not stated. Written only by [RecordedSessionLoader], for meta lines that
     * predate this field — an honest "unknown" rather than a guess in either
     * direction.
     */
    UNSPECIFIED,
}

/**
 * The `"kind":"meta"` line that must open every recorded session.
 *
 * [mtu] is not optional: frame-splitting behaviour is MTU-dependent, so a
 * fixture that does not record the negotiated MTU cannot be trusted to
 * reproduce real framing.
 *
 * [provenance] has no default for the same reason. A caller that has not
 * thought about where its bytes came from should not be able to write a file
 * that quietly reads as a measurement; the one place
 * [Provenance.UNSPECIFIED] is supplied is [RecordedSessionLoader], for files
 * written before the field existed.
 */
data class SessionMeta(
    val v: Int,
    val sessionId: String,
    val startedAt: String,
    val device: DeviceInfo,
    val phone: PhoneInfo,
    val app: String,
    val mtu: Int,
    val provenance: Provenance,
)

/** One event line following the meta line, ordered by [t] — milliseconds from a monotonic clock. */
sealed interface RecordedEntry {
    val t: Long

    /** A GATT-layer lifecycle event, e.g. a connection-state transition. */
    data class GattEvent(
        override val t: Long,
        val event: String,
        val status: Int?,
        val state: Int?,
    ) : RecordedEntry

    /** A notification received from the glasses on [char], before any decoding. */
    data class Notify(
        override val t: Long,
        val char: String,
        val hex: String,
    ) : RecordedEntry {
        fun bytes(): ByteArray = Hex.decode(hex)
    }

    /**
     * A write the app sent to the glasses on [char].
     *
     * Recording writes, not just notifications, is what lets a replay assert
     * "the code under test still sends what was sent last time" instead of
     * only "the code under test still reacts correctly to canned input".
     */
    data class Write(
        override val t: Long,
        val char: String,
        val hex: String,
        val name: String?,
        val risk: Cy01CommandRisk?,
    ) : RecordedEntry {
        fun bytes(): ByteArray = Hex.decode(hex)
    }

    /** A free-text annotation an operator added during capture, e.g. "pressed top button once". */
    data class Note(
        override val t: Long,
        val text: String,
    ) : RecordedEntry

    /** Phone-side voice capture lifecycle; [captureId] joins start, route change and stop. */
    data class Capture(
        override val t: Long,
        val event: String,
        val captureId: String,
        val cause: String? = null,
        val route: String? = null,
    ) : RecordedEntry
}

/**
 * One fully parsed device session: the [meta] line plus every entry that
 * followed it, in recorded order.
 *
 * The session is deliberately append-only NDJSON on disk (one JSON object per
 * line) rather than one JSON array or a binary format: a session that dies
 * mid-capture keeps every complete line written before the crash, and a human
 * can hand-edit a single line to manufacture an edge case that was never seen
 * on hardware.
 */
data class RecordedSession(
    val meta: SessionMeta,
    val entries: List<RecordedEntry>,
) {
    val notifies: List<RecordedEntry.Notify> get() = entries.filterIsInstance<RecordedEntry.Notify>()
    val writes: List<RecordedEntry.Write> get() = entries.filterIsInstance<RecordedEntry.Write>()

    companion object {
        /** Parses a complete NDJSON document: one meta line followed by zero or more event lines. */
        fun parse(ndjson: String): RecordedSession = RecordedSessionLoader.parse(ndjson)

        /**
         * Loads a fixture bundled as a classpath resource, e.g.
         * `"fixtures/probe-offline-replay-demo.ndjson"`.
         */
        fun loadResource(
            path: String,
            classLoader: ClassLoader = RecordedSession::class.java.classLoader,
        ): RecordedSession {
            val stream = classLoader.getResourceAsStream(path)
                ?: throw FileNotFoundException("Fixture resource not found on classpath: $path")
            return stream.bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }
        }
    }
}
