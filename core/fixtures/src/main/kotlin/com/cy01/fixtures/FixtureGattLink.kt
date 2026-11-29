package com.cy01.fixtures

import com.cy01.link.GattLink
import com.cy01.link.WriteResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow

/** How [FixtureGattLink] paces the recorded `notify` entries onto [FixtureGattLink.notifications]. */
enum class ReplayTiming {
    /** Emit every notification back to back, with no delay. Fast, deterministic unit tests. */
    INSTANT,

    /** Reproduce the recorded gaps between notifications using the [RecordedEntry.t] timestamps. */
    REAL_TIME,
}

/**
 * Thrown when the code under test writes something other than what the
 * recorded session captured at this point in the sequence.
 *
 * This is what turns a fixture into a regression test rather than a demo:
 * without it, [FixtureGattLink] would only prove that the code under test
 * reacts correctly to canned notifications, not that it still sends what it
 * used to send.
 */
class UnexpectedWriteException(message: String) : AssertionError(message)

/**
 * A [GattLink] backed by a [RecordedSession] instead of a real Bluetooth
 * connection.
 *
 * Two independent things happen here:
 *  - the recorded `notify` entries are replayed on [notifications], either
 *    back to back ([ReplayTiming.INSTANT]) or paced to their original gaps
 *    ([ReplayTiming.REAL_TIME]); timing matters because the Opus frame
 *    cadence and the button-press-to-stream-start delay are themselves part
 *    of what a replay needs to reproduce;
 *  - every [write] the code under test performs is checked, in order,
 *    against the recorded `write` entries, and a mismatch fails loudly via
 *    [UnexpectedWriteException] rather than being silently accepted.
 *
 * Not thread-safe: like the real [GattLink] it stands in for, it expects a
 * single writer and a single collector of [notifications].
 */
class FixtureGattLink(
    private val session: RecordedSession,
    private val timing: ReplayTiming = ReplayTiming.INSTANT,
) : GattLink {

    private val expectedWrites = session.writes.iterator()

    private val _mtu = MutableStateFlow(session.meta.mtu)
    override val mtu: StateFlow<Int> = _mtu

    @Volatile
    private var closed = false

    override val notifications: Flow<ByteArray> = flow {
        var previousT = 0L
        for (entry in session.notifies) {
            if (timing == ReplayTiming.REAL_TIME) {
                val gap = entry.t - previousT
                if (gap > 0) {
                    delay(gap)
                }
            }
            previousT = entry.t
            emit(entry.bytes())
        }
    }

    override suspend fun write(bytes: ByteArray): WriteResult {
        if (closed) {
            return WriteResult.NotConnected
        }
        if (!expectedWrites.hasNext()) {
            throw UnexpectedWriteException(
                "Unexpected write: the recorded session \"${session.meta.sessionId}\" has no more " +
                    "writes, but the code under test wrote ${Hex.encode(bytes)}"
            )
        }
        val expected = expectedWrites.next()
        val expectedBytes = expected.bytes()
        if (!expectedBytes.contentEquals(bytes)) {
            throw UnexpectedWriteException(
                "Write mismatch at t=${expected.t}ms" +
                    (expected.name?.let { " (\"$it\")" } ?: "") +
                    ": expected ${expected.hex}, but the code under test wrote ${Hex.encode(bytes)}"
            )
        }
        return WriteResult.Success
    }

    /**
     * True once every recorded write has been matched by a real write.
     *
     * A test that never calls this can still pass despite the code under test
     * having sent fewer writes than the recording captured — call it at the
     * end of a replay to catch that case too.
     */
    fun allRecordedWritesConsumed(): Boolean = !expectedWrites.hasNext()

    override fun close() {
        closed = true
    }

    companion object {
        /** Loads a fixture from a classpath resource and wraps it as a [FixtureGattLink]. */
        fun fromResource(path: String, timing: ReplayTiming = ReplayTiming.INSTANT): FixtureGattLink =
            FixtureGattLink(RecordedSession.loadResource(path), timing)
    }
}
