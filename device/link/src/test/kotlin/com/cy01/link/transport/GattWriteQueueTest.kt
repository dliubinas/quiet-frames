package com.cy01.link.transport

import com.cy01.link.WriteResult
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GattWriteQueueTest {

    @Test
    fun `canceled queued caller never issues a write after the previous callback`() = runTest {
        val queue = GattWriteQueue()
        var issued = 0
        val first = async { queue.write { issued++; true } }
        runCurrent()
        val queued = async { queue.write { issued++; true } }
        runCurrent()
        queued.cancel()
        queue.onWriteComplete(0)
        runCurrent()
        assertEquals(WriteResult.Success, first.await())
        assertEquals(1, issued)
    }

    @Test
    fun `caller cancellation holds an accepted write until its own callback before cleanup`() = runTest {
        val queue = GattWriteQueue()
        val issued = mutableListOf<String>()
        var cleanup: WriteResult? = null
        val caller = launch {
            try { queue.write { issued += "entry"; true } }
            finally { withContext(NonCancellable) {
                cleanup = queue.write { issued += "exit"; true }
            } }
        }
        runCurrent()
        caller.cancel()
        runCurrent()
        assertEquals("cleanup must not overlap the accepted entry", listOf("entry"), issued)
        assertTrue("cancel-and-join must still be waiting", !caller.isCompleted)
        queue.onWriteComplete(0) // Late entry callback owns entry, not exit.
        runCurrent()
        assertEquals(listOf("entry", "exit"), issued)
        assertEquals("the entry callback must not complete exit", null, cleanup)
        queue.onWriteComplete(0)
        caller.join()
        assertEquals(WriteResult.Success, cleanup)
    }

    @Test
    fun `a write completes when the stack acknowledges it`() = runTest {
        val queue = GattWriteQueue()

        val write = async { queue.write { true } }
        // runCurrent, not advanceUntilIdle: the latter would push virtual time past
        // the write timeout and the acknowledgement would arrive too late.
        runCurrent()
        queue.onWriteComplete(GattWriteQueue.STATUS_SUCCESS)

        assertEquals(WriteResult.Success, write.await())
    }

    @Test
    fun `a non-success status is surfaced rather than swallowed`() = runTest {
        val queue = GattWriteQueue()

        val write = async { queue.write { true } }
        runCurrent()
        queue.onWriteComplete(133)

        assertEquals(WriteResult.Failed(133), write.await())
    }

    @Test
    fun `a write the stack refuses to accept fails immediately`() = runTest {
        val queue = GattWriteQueue()

        val result = queue.write { false }

        assertTrue(result is WriteResult.Failed)
    }

    /** Only one characteristic write may be outstanding on a GATT connection. */
    @Test
    fun `writes are serialised, not issued concurrently`() = runTest {
        val queue = GattWriteQueue()
        var inFlight = 0
        var maxInFlight = 0

        val first = async { queue.write { inFlight++; maxInFlight = maxOf(maxInFlight, inFlight); true } }
        val second = async { queue.write { inFlight++; maxInFlight = maxOf(maxInFlight, inFlight); true } }
        runCurrent()

        queue.onWriteComplete(GattWriteQueue.STATUS_SUCCESS)
        inFlight--
        runCurrent()
        queue.onWriteComplete(GattWriteQueue.STATUS_SUCCESS)
        inFlight--

        first.await()
        second.await()
        assertEquals("a second write must not start before the first completes", 1, maxInFlight)
    }

    @Test
    fun `a write times out rather than hanging forever`() = runTest {
        val queue = GattWriteQueue(timeoutMs = 1_000L)

        val write = async { queue.write { true } }
        advanceTimeBy(1_500L)
        advanceUntilIdle()

        assertEquals(WriteResult.TimedOut, write.await())
    }

    /**
     * The non-obvious property, and the one a naive coroutine port loses: after a
     * timeout the device state is unknown, so anything already queued behind the
     * timed-out write must be abandoned rather than delivered on top of an
     * unacknowledged command.
     */
    @Test
    fun `a timeout abandons writes already queued behind it`() = runTest {
        val queue = GattWriteQueue(timeoutMs = 1_000L)
        var secondIssued = false

        val first = async { queue.write { true } }
        val second = async { queue.write { secondIssued = true; true } }
        advanceTimeBy(1_500L)
        advanceUntilIdle()

        assertEquals(WriteResult.TimedOut, first.await())
        assertEquals(WriteResult.NotConnected, second.await())
        assertTrue("the queued write must never reach the stack", !secondIssued)
    }

    @Test
    fun `cancelAll abandons anything outstanding`() = runTest {
        val queue = GattWriteQueue()
        var secondIssued = false

        val first = async { queue.write { true } }
        runCurrent()
        val second = async { queue.write { secondIssued = true; true } }
        // Let the second write actually reach the queue and start waiting on the
        // mutex before cancelling. Cancelling first would only mean it enqueued
        // afterwards, which is a new write rather than an abandoned one.
        runCurrent()
        queue.cancelAll()
        runCurrent()

        first.await()
        assertEquals(WriteResult.NotConnected, second.await())
        assertTrue("the abandoned write must never reach the stack", !secondIssued)
    }
}
