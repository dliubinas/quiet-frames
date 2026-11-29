package com.cy01.link.transport

import com.cy01.link.*
import com.cy01.link.media.*
import com.cy01.link.session.Cy01SessionImpl
import com.cy01.link.transfer.*
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01FrameCodec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

/** Real session, upstream transfer, import and write queue; only the stack/P2P are fake. */
@OptIn(ExperimentalCoroutinesApi::class)
class ImportGattCancellationTest {
    @Test fun `cancel while entry is accepted drains its callback before exit`() = runTest { cancelAt(ENTRY) }
    @Test fun `cancel while listing prerequisite heartbeat is accepted drains before exit`() = runTest { cancelAt(HEARTBEAT) }
    @Test fun `cancel while exit is accepted drains before reply settle and reset`() = runTest { cancelAt(EXIT) }
    @Test fun `cancel while reset is accepted drains before finish and disconnect`() = runTest { cancelAt(RESET) }

    @Test fun `cancel during HTTP listing drains an outstanding count write before cleanup exit`() = runTest {
        val rig = Rig(this, holdListing = true)
        runCurrent()
        val import = launch { rig.importer.run() }
        runCurrent()
        rig.link.acknowledge() // Entry.
        runCurrent()
        rig.link.acknowledge() // The listing prerequisite heartbeat.
        runCurrent()
        assertEquals(null, rig.link.pendingFrame) // HTTP listing is held; no new GATT command.
        val count = launch { rig.session.send(Cy01CommandFactory.mediaCountsQueryCommand()) }
        runCurrent()
        assertEquals(COUNT, rig.link.pendingFrame)
        import.cancel()
        count.cancel()
        runCurrent()
        assertEquals(listOf(ENTRY, HEARTBEAT, COUNT), rig.link.writes)
        assertFalse(import.isCompleted)
        assertFalse(rig.ops.calls.contains("closeChannel"))
        rig.link.acknowledge() // The late count callback must only drain count.
        runCurrent()
        assertEquals(EXIT, rig.link.pendingFrame)
        assertFalse(import.isCompleted)
        rig.link.acknowledge()
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(RESET, rig.link.pendingFrame)
        rig.link.acknowledge()
        import.join()
        count.join()
        assertEquals(listOf(ENTRY, HEARTBEAT, COUNT, EXIT, RESET), rig.link.writes)
        assertEquals(1, rig.link.maxInFlight)
        assertEquals(0, rig.fetches)
        assertEquals(1, rig.ops.calls.count { it == "closeChannel" })
        rig.session.stopAndJoin()
    }

    @Test fun `cancel while count query is accepted cannot overlap or acknowledge the next write`() = runTest {
        val rig = Rig(this)
        runCurrent()
        val count = launch { rig.session.freshMediaCounts() }
        runCurrent()
        assertEquals(listOf(COUNT), rig.link.writes)
        count.cancel()
        val next = async { rig.session.send(Cy01CommandFactory.batteryQueryCommand()) }
        runCurrent()
        assertFalse(count.isCompleted)
        assertEquals(listOf(COUNT), rig.link.writes)
        rig.link.acknowledge()
        runCurrent()
        count.join()
        assertFalse("count callback must not complete the subsequent write", next.isCompleted)
        assertEquals(listOf(COUNT, BATTERY), rig.link.writes)
        rig.link.acknowledge()
        assertEquals(SendResult.Sent, next.await())
        assertEquals(1, rig.link.maxInFlight)
        rig.session.stopAndJoin()
    }

    @Test fun `entry callback timeout permanently bars cleanup and a late callback`() = runTest { timeoutAt(ENTRY) }
    @Test fun `heartbeat callback timeout permanently bars cleanup and a late callback`() = runTest { timeoutAt(HEARTBEAT) }
    @Test fun `exit callback timeout permanently bars reset and a late callback`() = runTest { timeoutAt(EXIT) }
    @Test fun `reset callback timeout permanently bars every subsequent write`() = runTest { timeoutAt(RESET) }

    @Test fun `count callback timeout bars writes without entering transfer and a fresh queue works`() = runTest {
        val rig = Rig(this)
        runCurrent()
        val result = async { rig.session.freshMediaCounts() }
        runCurrent()
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals("Fresh album query was not sent: Failed(cause=Timeout)", result.await().exceptionOrNull()?.message)
        assertEquals(listOf(GattWriteQueue.TIMEOUT_TRACE), rig.link.trace)
        assertTrue(rig.session.writeCallbackTimedOut)
        assertPoisoned(rig.link, listOf(COUNT))
        assertFreshQueue()
        rig.session.stopAndJoin()
    }

    @Test fun `cancel plus missing callback remains bounded and never issues cleanup over entry`() = runTest {
        val rig = Rig(this)
        runCurrent()
        val job = launch { rig.importer.run() }
        runCurrent()
        job.cancel()
        runCurrent()
        assertFalse(job.isCompleted)
        assertEquals(listOf(ENTRY), rig.link.writes)
        advanceTimeBy(1_001)
        runCurrent()
        job.join()
        assertTrue(rig.importer.writeCallbackTimedOut)
        assertTrue(rig.ops.calls.contains("closeChannel"))
        assertPoisoned(rig.link, listOf(ENTRY))
        assertTimeoutNotes(rig, ENTRY)
        rig.session.stopAndJoin()
    }

    private suspend fun TestScope.cancelAt(target: String) {
        val rig = Rig(this)
        runCurrent()
        val job = launch { rig.importer.run() }
        reach(rig.link, target)
        val before = rig.link.writes.toList()
        job.cancel()
        var disconnected = false
        val stop = launch { job.join(); rig.session.stopAndJoin(); disconnected = true }
        runCurrent()
        assertEquals("no cleanup may overlap the outstanding $target", before, rig.link.writes)
        assertFalse(job.isCompleted)
        assertFalse(disconnected)
        assertFalse(rig.ops.calls.contains("closeChannel"))
        rig.link.acknowledge() // Callback delivered after owner cancellation.
        runCurrent()
        if (target == ENTRY || target == HEARTBEAT) {
            assertEquals(EXIT, rig.link.pendingFrame)
            assertFalse("the canceled write's callback cannot complete exit", job.isCompleted)
        }
        if (target != RESET) {
            if (target != EXIT) { rig.link.acknowledge(); runCurrent() }
            assertFalse("reset must wait the full 3000 ms after exit reply", rig.link.writes.contains(RESET))
            advanceTimeBy(2_999)
            runCurrent()
            assertFalse(rig.link.writes.contains(RESET))
            advanceTimeBy(1)
            runCurrent()
            assertEquals(RESET, rig.link.pendingFrame)
            assertFalse(disconnected)
            assertFalse(rig.ops.calls.contains("closeChannel"))
            rig.link.acknowledge()
        }
        runCurrent()
        stop.join()
        val expected = if (target == ENTRY) listOf(ENTRY, EXIT, RESET) else listOf(ENTRY, HEARTBEAT, EXIT, RESET)
        assertEquals(expected, rig.link.writes)
        assertEquals(1, rig.link.maxInFlight)
        assertEquals(0, rig.link.inFlight)
        assertEquals(1, rig.ops.calls.count { it == "closeChannel" })
        assertFalse(rig.importer.writeCallbackTimedOut)
        assertTrue(disconnected)
    }

    private suspend fun TestScope.timeoutAt(target: String) {
        val rig = Rig(this)
        runCurrent()
        val result = async { rig.importer.run() }
        reach(rig.link, target)
        val expected = listOf(ENTRY, HEARTBEAT, EXIT, RESET).takeWhile { it != target } + target
        advanceTimeBy(1_001)
        runCurrent()
        assertTrue(result.await().isFailure)
        assertTrue(rig.importer.writeCallbackTimedOut)
        assertTrue(rig.ops.calls.contains("closeChannel"))
        assertEquals(listOf(GattWriteQueue.TIMEOUT_TRACE), rig.link.trace)
        assertTimeoutNotes(rig, target)
        assertPoisoned(rig.link, expected)
        assertFreshQueue()
        rig.session.stopAndJoin()
    }

    private fun assertTimeoutNotes(rig: Rig, target: String) {
        assertEquals("GATT callback timeout: connection writes barred; cleanup incomplete; power-cycle required", rig.notes.last())
        val exit = if (target == ENTRY || target == HEARTBEAT) "Failed(cause=LinkLoss)" else if (target == EXIT) "Failed(cause=Timeout)" else "Sent"
        assertTrue(rig.notes.contains("02 01 09 (exit): $exit"))
        if (target == RESET) assertTrue(rig.notes.contains("02 01 0F (P2P reset): Failed(cause=Timeout)"))
        else assertTrue(rig.notes.contains("reset withheld: Exit was not sent: $exit"))
        assertEquals("GATT callback timeout: glasses may still be in transfer mode; power-cycle required", rig.importer.cleanupWarning)
    }

    private suspend fun assertPoisoned(link: QueueLink, expected: List<String>) {
        assertEquals(WriteResult.NotConnected, link.write(bytes(BATTERY)))
        link.acknowledge() // Missing callback arrives after the timeout: ignored forever.
        assertEquals("Ignored late GATT write callback: status=0; connection writes barred", link.trace.last())
        assertEquals(WriteResult.NotConnected, link.write(bytes(BATTERY)))
        assertEquals(expected, link.writes)
        assertEquals(1, link.maxInFlight)
    }

    private suspend fun TestScope.assertFreshQueue() {
        val fresh = QueueLink()
        val write = async { fresh.write(bytes(COUNT)) }
        runCurrent()
        fresh.acknowledge()
        assertEquals(WriteResult.Success, write.await())
        assertEquals(listOf(COUNT), fresh.writes)
        assertFalse(fresh.writeCallbackTimedOut)
        fresh.close()
    }

    private suspend fun TestScope.reach(link: QueueLink, target: String) {
        runCurrent()
        while (link.pendingFrame != target) {
            if (link.pendingFrame != null) link.acknowledge()
            else advanceTimeBy(3_000) // Exit's mandatory settle, before reset.
            runCurrent()
        }
    }

    private class Rig(scope: TestScope, holdListing: Boolean = false) {
        val link = QueueLink()
        val notes = mutableListOf<String>()
        val session = Cy01SessionImpl(scope.backgroundScope, connect = { Result.success(link) })
        val ops = FakeP2pJoinOps().apply {
            visiblePeers = listOf(P2pPeer("DIRECT-xy-CY01DE5BF729AA01", "de:5b:f7:29:aa:01"))
        }
        val capability = session.openTransfer("offline guarded import")!!
        var fetches = 0
        private val join = P2pClientJoin(ops)
        private val flow = WifiTransferModeFlow(session, scope.backgroundScope,
            { GlassesIdentity("DE:5B:F7:29:AA:01") }, join,
            TransferModeHeartbeat(session, capability), TransferModeEntry(session, capability),
            TransferTeardown(join), { Result.success(TransferSession(it)) }, { null }, deferTeardown = true)
        val importer = OnePhotoImport(session, capability, flow::enterTransferMode,
            { kotlinx.coroutines.flow.flow {
                if (holdListing) awaitCancellation()
                emit(RemoteMediaItem("only.jpg", 3))
            } }, { _, _ -> fetches++; Result.success(URI("file:///verified.jpg")) },
            {}, flow::finish, { notes += it; true }, preflight = { Result.success(Unit) })
        init { session.start() }
    }

    private class QueueLink : GattLink {
        val trace = mutableListOf<String>()
        private val queue = GattWriteQueue(timeoutMs = 1_000, observe = { trace += it })
        private val replies = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
        override val notifications = replies
        override val mtu = MutableStateFlow(517)
        override val writeCallbackTimedOut get() = queue.callbackTimedOut
        val writes = mutableListOf<String>()
        var pendingFrame: String? = null
        var inFlight = 0
        var maxInFlight = 0
        override suspend fun write(bytes: ByteArray) = queue.write {
            check(inFlight == 0) { "Two GATT writes overlapped" }
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            pendingFrame = encode(bytes)
            writes += pendingFrame!!
            true
        }
        suspend fun acknowledge() {
            val frame = checkNotNull(pendingFrame)
            pendingFrame = null
            inFlight--
            queue.onWriteComplete(0)
            when (frame) {
                ENTRY -> {
                    replies.emit(Cy01FrameCodec.encode(0x41, bytes("02 01 04 01 03 00 02 00 41 42 43 58 59")))
                    replies.emit(Cy01FrameCodec.encode(0x73, bytes("08 C0 A8 31 01")))
                }
                EXIT -> replies.emit(Cy01FrameCodec.encode(0x41, bytes("02 01 09 FF 04")))
            }
        }
        override fun close() { queue.cancelAll() }
    }

    companion object {
        private const val ENTRY = "BC 41 04 00 93 5C 02 01 04 01"
        private const val HEARTBEAT = "BC 45 02 00 C2 B0 04 01"
        private const val EXIT = "BC 41 03 00 11 96 02 01 09"
        private const val RESET = "BC 41 03 00 91 94 02 01 0F"
        private const val COUNT = "BC 41 02 00 01 13 02 04"
        private val BATTERY = encode(Cy01CommandFactory.batteryQueryCommand().frame())
        private fun bytes(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
        private fun encode(bytes: ByteArray) = bytes.joinToString(" ") { "%02X".format(it.toInt() and 255) }
    }
}
