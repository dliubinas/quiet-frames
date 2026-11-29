package com.cy01.fixtures

import com.cy01.link.GattLink
import com.cy01.link.WriteResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onEach
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.Writer

/**
 * A [GattLink] decorator that mirrors everything passing through it onto an
 * append-only NDJSON [sink], in exactly the [RecordedSession] format
 * [RecordedSessionLoader] parses and [FixtureGattLink] replays.
 *
 * This is the capture half of the fixture story: Wave 2 built the format and
 * the replay side ([FixtureGattLink]); this decorator is what turns an actual
 * device session into one of those files with no discipline required from the
 * operator. Wrap the real [GattLink] once, at the point it is constructed, and
 * everything downstream keeps working exactly as before — the decorator is
 * transparent except for the side effect of writing to [sink].
 *
 * Deliberately lives in `:core:fixtures`, not `:device:link`: it needs nothing
 * but `java.io` and the [GattLink] interface, so it can be exercised on a
 * plain JVM with a [java.io.StringWriter] standing in for a file, with no
 * Android and no device attached. See [RecordingGattLinkTest] for exactly
 * that.
 *
 * What gets recorded, and why it is enough to make a session reproducible:
 *  - every [notifications] payload and every [write] payload, **before any
 *    decoding** — this decorator sits directly on the raw-byte transport, so
 *    a malformed or unrecognised packet is captured exactly as intact as a
 *    well-formed one. Those are precisely the packets worth having: the
 *    `0B 22`-`0B 27` status codes are still unidentified and will eventually
 *    be pinned down from recorded history, which only works if history was
 *    never silently dropped for looking wrong;
 *  - the `meta` header, including the negotiated MTU (see [ensureMetaWritten]
 *    for why that read is deferred rather than taken at construction time);
 *  - raw GATT-level events via [recordGattEvent], for whichever concrete
 *    [GattLink] implementation owns the real `BluetoothGattCallback` to call
 *    as those callbacks fire — plus a few connection-state signals this
 *    decorator can already see for itself purely through the [GattLink]
 *    surface, without any extra wiring: a non-successful [WriteResult] from
 *    [write], and its own [close].
 *  - operator [note]s, which is what makes a trace legible weeks after
 *    capture, when the raw hex has stopped meaning anything to whoever
 *    recorded it.
 *
 * Not thread-safe in the sense [FixtureGattLink] is not: it expects a single
 * collector of [notifications] (each collection would otherwise re-record
 * every notification once per collector) alongside a single writer calling
 * [write]. Concurrent access to the [sink] itself from those two roles *is*
 * guarded, since on real hardware they naturally run on different
 * dispatchers.
 *
 * A recording failure — a full disk, a revoked storage permission, a sink
 * that was already closed — is always swallowed and reported through
 * [onRecordingFailure], never thrown back through [write] or the
 * [notifications] flow. Diagnostics must not be able to take the real
 * connection down with it; a degraded recording is a wildly better outcome
 * than a dropped connection over something this scarce to reproduce.
 */
class RecordingGattLink(
    private val delegate: GattLink,
    private val sink: Writer,
    private val info: Info,
    private val notifyChar: String = DEFAULT_NOTIFY_CHAR,
    private val writeChar: String = DEFAULT_WRITE_CHAR,
    private val elapsedMillis: () -> Long = monotonicClockStartingNow(),
    private val onRecordingFailure: (IOException) -> Unit = {},
) : GattLink {

    /**
     * Everything about a session that [GattLink] cannot supply on its own.
     *
     * Deliberately excludes `mtu`: unlike [SessionMeta], which stores it as
     * plain data, here it is *derived*, read from [GattLink.mtu] at the
     * moment the header is actually written — see [ensureMetaWritten].
     * Giving the caller a field to fill in would just be one more way to
     * accidentally record the wrong number.
     */
    data class Info(
        val sessionId: String,
        val startedAt: String,
        val device: DeviceInfo,
        val phone: PhoneInfo,
        val app: String,
        val provenance: Provenance,
        val v: Int = 1,
    )

    @Volatile
    private var metaWritten = false

    @Volatile
    private var closed = false

    override val mtu: StateFlow<Int> get() = delegate.mtu

    override val notifications: Flow<ByteArray> = delegate.notifications.onEach { bytes ->
        recordEntry { RecordedSessionEncoder.notifyLine(elapsedMillis(), notifyChar, bytes) }
    }

    override suspend fun write(bytes: ByteArray): WriteResult {
        val result = delegate.write(bytes)
        recordEntry { RecordedSessionEncoder.writeLine(elapsedMillis(), writeChar, bytes) }
        recordWriteOutcomeIfNoteworthy(result)
        return result
    }

    /**
     * A non-[WriteResult.Success] outcome *is* connection-state information —
     * available here purely because [write] already returns it, with no need
     * for [GattLink] to grow a dedicated connection-state stream just for
     * this decorator's sake.
     */
    private fun recordWriteOutcomeIfNoteworthy(result: WriteResult) {
        when (result) {
            WriteResult.Success -> Unit
            is WriteResult.Failed -> recordGattEvent(EVENT_WRITE_FAILED, status = result.status)
            WriteResult.TimedOut -> recordGattEvent(EVENT_WRITE_TIMED_OUT)
            WriteResult.NotConnected -> recordGattEvent(EVENT_WRITE_NOT_CONNECTED)
        }
    }

    /**
     * Records an operator annotation, e.g. `"pressed top button once"`.
     *
     * Wire whatever UI affordance lets an operator narrate a live session
     * (a text field, a set of canned buttons) to call this.
     */
    fun note(text: String) {
        recordEntry { RecordedSessionEncoder.noteLine(elapsedMillis(), text) }
    }

    fun recordCapture(entry: RecordedEntry.Capture) {
        recordEntry { RecordedSessionEncoder.captureLine(entry.copy(t = elapsedMillis())) }
    }

    /**
     * Records a raw GATT-level event — typically Android's
     * `BluetoothGattCallback.onConnectionStateChange(gatt, status, newState)`
     * or `onMtuChanged`, hence the generic `status`/`state` shape rather than
     * a typed enum.
     *
     * [GattLink] itself is deliberately "the raw byte transport, below any
     * CY01 semantics" and carries no connection-lifecycle signal of its own,
     * so whichever concrete implementation owns the real
     * `BluetoothGattCallback` (in `:device:link`) is expected to hold a
     * reference to this decorator and call this directly as those callbacks
     * fire. This decorator cannot discover that information on its own.
     */
    fun recordGattEvent(event: String, status: Int? = null, state: Int? = null) {
        recordEntry { RecordedSessionEncoder.gattLine(elapsedMillis(), event, status, state) }
    }

    /**
     * Records a local-close event, then closes [sink] before delegating.
     *
     * Idempotent: a second [close] still forwards to [delegate] (the
     * underlying link's own idempotency contract applies), but only the
     * first records the event and closes the sink, so repeated calls do not
     * pollute the file with duplicate lines.
     */
    override fun close() {
        if (!closed) {
            closed = true
            recordGattEvent(EVENT_LOCAL_CLOSE)
            try {
                sink.close()
            } catch (e: IOException) {
                onRecordingFailure(e)
            }
        }
        delegate.close()
    }

    private fun recordEntry(buildLine: () -> String) {
        try {
            ensureMetaWritten()
            emit(buildLine())
        } catch (e: IOException) {
            onRecordingFailure(e)
        }
    }

    /**
     * Writes the `"kind":"meta"` header the first time anything is recorded,
     * reading [GattLink.mtu] at that moment rather than in the constructor.
     *
     * A [RecordingGattLink] is typically wrapped around a [GattLink] before
     * MTU negotiation has finished, so capturing `delegate.mtu.value` in the
     * constructor would usually record the pre-negotiation default (23)
     * rather than the value frame-splitting will actually depend on — and a
     * fixture with the wrong MTU is worse than no fixture, because it looks
     * reproducible and is not. Deferring the read to the first real event —
     * a notify, a write, a gatt callback or an operator note, none of which
     * happen before the link is actually up — makes the recorded MTU correct
     * without requiring the caller to sequence construction carefully.
     *
     * `metaWritten` is only set after a successful write, so a transient sink
     * failure right at session start does not permanently skip the header —
     * the next recorded event retries it.
     */
    private fun ensureMetaWritten() {
        if (metaWritten) return
        val meta = SessionMeta(
            v = info.v,
            sessionId = info.sessionId,
            startedAt = info.startedAt,
            device = info.device,
            phone = info.phone,
            app = info.app,
            mtu = delegate.mtu.value,
            // From [Info], not assumed: this decorator records whatever its
            // delegate produces, and the delegate is a [FixtureGattLink] as
            // often as it is a real one. Only the caller that chose the
            // transport knows whether these bytes came off the glasses.
            provenance = info.provenance,
        )
        emit(RecordedSessionEncoder.metaLine(meta))
        metaWritten = true
    }

    /**
     * Writes one complete line and flushes before returning.
     *
     * Flushing after every line, never in the middle of one, is the entire
     * crash-tolerance story: a process death can only ever land between two
     * flushes, so the file on disk is always a valid NDJSON prefix — every
     * complete line before the failure, and nothing else. [RecordedSessionLoader]
     * separately tolerates a trailing line that did not make it that far.
     */
    private fun emit(line: String) {
        synchronized(sink) {
            sink.write(line)
            sink.write("\n")
            sink.flush()
        }
    }

    companion object {
        /** Short form of the notify characteristic UUID, `DE5BF729-...`. See [GattLink.notifications]. */
        const val DEFAULT_NOTIFY_CHAR = "de5bf729"

        /** Short form of the write characteristic UUID, `DE5BF72A-...`. */
        const val DEFAULT_WRITE_CHAR = "de5bf72a"

        private const val EVENT_LOCAL_CLOSE = "localClose"
        private const val EVENT_WRITE_FAILED = "writeFailed"
        private const val EVENT_WRITE_TIMED_OUT = "writeTimedOut"
        private const val EVENT_WRITE_NOT_CONNECTED = "writeNotConnected"

        /**
         * Milliseconds elapsed since this function was called, via
         * [System.nanoTime] rather than a wall clock so a clock adjustment
         * mid-session cannot produce a negative or jumping `t`.
         */
        private fun monotonicClockStartingNow(): () -> Long {
            val start = System.nanoTime()
            return { (System.nanoTime() - start) / 1_000_000 }
        }

        /**
         * Opens [file] for appending (UTF-8) and wraps [delegate] to record
         * into it — the common case, for a caller that would otherwise just
         * do this itself.
         *
         * Appends rather than truncates: re-wrapping the same file across a
         * reconnect keeps one continuous session file instead of silently
         * discarding whatever was captured before the drop. Closing the
         * returned [RecordingGattLink] also closes the file.
         */
        fun toFile(
            delegate: GattLink,
            file: File,
            info: Info,
            notifyChar: String = DEFAULT_NOTIFY_CHAR,
            writeChar: String = DEFAULT_WRITE_CHAR,
            onRecordingFailure: (IOException) -> Unit = {},
        ): RecordingGattLink {
            file.parentFile?.mkdirs()
            val writer = OutputStreamWriter(FileOutputStream(file, /* append = */ true), Charsets.UTF_8)
            return RecordingGattLink(
                delegate = delegate,
                sink = writer,
                info = info,
                notifyChar = notifyChar,
                writeChar = writeChar,
                onRecordingFailure = onRecordingFailure,
            )
        }
    }
}
