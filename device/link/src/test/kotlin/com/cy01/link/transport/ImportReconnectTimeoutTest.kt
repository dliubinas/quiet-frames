package com.cy01.link.transport

import com.cy01.link.*
import com.cy01.link.session.*
import com.cy01.link.transfer.*
import com.cy01.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

@OptIn(ExperimentalCoroutinesApi::class)
class ImportReconnectTimeoutTest {
    @Test fun `entry timeout remains barred after replacement during evidence`() = runTest { reconnectAt(ENTRY) }
    @Test fun `heartbeat timeout remains barred after replacement during evidence`() = runTest { reconnectAt(HEARTBEAT) }
    @Test fun `count timeout remains barred after replacement during verification`() = runTest { reconnectAt(COUNT) }
    @Test fun `exit timeout remains barred after replacement during cleanup`() = runTest { reconnectAt(EXIT) }
    @Test fun `reset timeout remains barred after replacement during cleanup`() = runTest { reconnectAt(RESET) }
    @Test fun `cancelled accepted entry timeout survives replacement during recovery evidence`() = runTest { reconnectAt(ENTRY, cancelled = true) }

    private suspend fun TestScope.reconnectAt(target: String, cancelled: Boolean = false) {
        val old = QueueLink(true, target)
        val fresh = QueueLink(true)
        var connections = 0
        val session = Cy01SessionImpl(backgroundScope,
            connect = { Result.success(if (connections++ == 0) old else fresh) },
            policy = ReconnectPolicy(baseDelayMs = 10, maxDelayMs = 10))
        session.start()
        runCurrent()
        val capability = session.openTransfer("offline import reconnect timeout test")!!
        val gate = CompletableDeferred<Unit>()
        var blocked = false
        var verified = false
        val notes = mutableListOf<String>()
        val importer = OnePhotoImport(session, capability,
            enterTransfer = {
                for (command in listOf(Cy01CommandFactory.transferModeEnterCommand(), Cy01CommandFactory.transferHeartbeatCommand())) {
                    val sent = session.send(command, capability)
                    check(sent == SendResult.Sent) { "Entry flow was not sent: $sent" }
                }
                Result.success(TransferSession("192.168.49.221"))
            },
            listRemote = { flowOf(RemoteMediaItem("only.jpg", 3)) },
            fetch = { _, _ -> Result.success(URI("file:///verified.jpg")) },
            inspectSaved = {
                verified = true
                if (target == COUNT) {
                    assertEquals(SendResult.Failed(DisconnectCause.Timeout), session.send(Cy01CommandFactory.mediaCountsQueryCommand()))
                    blocked = true
                    gate.await() // A verified local save is independent of transport recovery.
                }
                true
            },
            release = {}, finishTransfer = { emptyList() },
            record = { line ->
                notes += line
                if (target != COUNT && old.writeCallbackTimedOut && !blocked &&
                    (line.startsWith("recovery intent:") || line.startsWith("02 01 09 (exit):") || line.startsWith("02 01 0F (P2P reset):"))) {
                    blocked = true
                    gate.await() // NonCancellable evidence for entry/heartbeat/exit/reset.
                }
                true
            }, preflight = { Result.success(Unit) })
        var result: Result<ImportedPhoto>? = null
        val job = launch { result = importer.run() }
        runCurrent()
        if (target == RESET) { advanceTimeBy(3_000); runCurrent() }
        assertEquals(target, old.writes.last())
        if (cancelled) { job.cancel(); runCurrent(); assertFalse(job.isCompleted) }
        advanceTimeBy(101)
        runCurrent()
        assertTrue(blocked)
        assertTrue(session.transferWriteCallbackTimedOut(capability))
        old.replies.close() // External loss; no early disconnect in the import.
        runCurrent()
        advanceTimeBy(11)
        runCurrent()
        assertEquals(2, connections)
        assertTrue(session.state.value is Cy01ConnectionState.Ready)
        assertFalse(session.writeCallbackTimedOut)
        assertTrue(session.transferWriteCallbackTimedOut(capability))
        assertNull("reconnect never reissues a capability", session.openTransfer("another request"))
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(3_001)
        runCurrent()
        job.join()
        assertTrue(importer.writeCallbackTimedOut)
        assertEquals(TERMINAL_TRACE, notes.last())
        assertTrue(checkNotNull(importer.cleanupWarning).contains("power-cycle required"))
        assertEquals(emptyList<String>(), fresh.writes)
        val expected = when (target) {
            ENTRY -> listOf(ENTRY)
            HEARTBEAT -> listOf(ENTRY, HEARTBEAT)
            COUNT -> listOf(ENTRY, HEARTBEAT, COUNT)
            EXIT -> listOf(ENTRY, HEARTBEAT, EXIT)
            else -> listOf(ENTRY, HEARTBEAT, EXIT, RESET)
        }
        assertEquals(expected, old.writes)
        assertEquals(1, old.maxInFlight)
        if (cancelled) assertTrue(job.isCancelled) else assertNotNull(result)
        assertEquals(target in listOf(COUNT, EXIT, RESET), verified)
        old.queue.onWriteComplete(0) // Late old callback cannot complete any replacement write.
        assertEquals(SendResult.Sent, session.send(Cy01CommandFactory.batteryQueryCommand()))
        assertEquals(listOf(hex(Cy01CommandFactory.batteryQueryCommand().frame())), fresh.writes)
        assertEquals(1, fresh.maxInFlight)
        session.stopAndJoin()
    }

    @Test fun `capability cannot migrate even when its original connection did not time out`() = runTest {
        val old = QueueLink(true)
        val fresh = QueueLink(true)
        var connections = 0
        val session = Cy01SessionImpl(backgroundScope,
            connect = { Result.success(if (connections++ == 0) old else fresh) },
            policy = ReconnectPolicy(baseDelayMs = 10, maxDelayMs = 10))
        session.start(); runCurrent()
        val capability = session.openTransfer("original connection only")!!
        assertEquals(SendResult.Sent, session.send(Cy01CommandFactory.transferModeEnterCommand(), capability))
        old.replies.close(); runCurrent(); advanceTimeBy(11); runCurrent()
        assertEquals(SendResult.Failed(DisconnectCause.LinkLoss), session.send(Cy01CommandFactory.transferModeExitCommand(), capability))
        assertEquals(emptyList<String>(), fresh.writes)
        assertFalse(session.transferWriteCallbackTimedOut(capability))
        assertEquals(SendResult.Sent, session.send(Cy01CommandFactory.batteryQueryCommand()))
        assertNull(session.openTransfer("no reissue"))
        session.stopAndJoin()
    }

    @Test fun `capability issued before connection retains a count timeout before entry`() = runTest {
        val old = QueueLink(true, COUNT)
        val fresh = QueueLink(true)
        var connections = 0
        val session = Cy01SessionImpl(backgroundScope,
            connect = { Result.success(if (connections++ == 0) old else fresh) },
            policy = ReconnectPolicy(baseDelayMs = 10, maxDelayMs = 10))
        val capability = session.openTransfer("issued before connection")!!
        session.start(); runCurrent()
        val count = async { session.send(Cy01CommandFactory.mediaCountsQueryCommand()) }
        runCurrent(); advanceTimeBy(101); runCurrent()
        assertEquals(SendResult.Failed(DisconnectCause.Timeout), count.await())
        old.replies.close(); runCurrent(); advanceTimeBy(11); runCurrent()
        assertTrue(session.transferWriteCallbackTimedOut(capability))
        assertEquals(SendResult.Failed(DisconnectCause.LinkLoss), session.send(Cy01CommandFactory.transferModeEnterCommand(), capability))
        assertEquals(listOf(COUNT), old.writes)
        assertEquals(emptyList<String>(), fresh.writes)
        assertEquals(SendResult.Sent, session.send(Cy01CommandFactory.batteryQueryCommand()))
        session.stopAndJoin()
    }

    @Test fun `timeout bar and power cycle requirement must survive reconnect during cleanup`() = runTest {
        val old = QueueLink(false)
        val fresh = QueueLink(true)
        var connections = 0
        val session = Cy01SessionImpl(backgroundScope,
            connect = { Result.success(if (connections++ == 0) old else fresh) },
            policy = ReconnectPolicy(baseDelayMs = 10, maxDelayMs = 10))
        session.start()
        runCurrent()
        val capability = session.openTransfer("offline timeout regression")!!
        val gate = CompletableDeferred<Unit>()
        val notes = mutableListOf<String>()
        var blocked = false
        val importer = OnePhotoImport(session, capability,
            enterTransfer = {
                val sent = session.send(Cy01CommandFactory.transferModeEnterCommand(), capability)
                check(sent == SendResult.Sent) { "Entry was not sent: $sent" }
                Result.success(TransferSession("192.168.49.221"))
            },
            listRemote = { error("must not list") }, fetch = { _, _ -> error("must not fetch") },
            release = {}, finishTransfer = { emptyList() },
            record = { line -> notes += line; if (line.startsWith("recovery intent:")) { blocked = true; gate.await() }; true },
            preflight = { Result.success(Unit) })
        val run = async { importer.run() }
        runCurrent()
        advanceTimeBy(101)
        runCurrent()
        assertTrue(old.writeCallbackTimedOut)
        assertTrue(session.writeCallbackTimedOut)
        assertTrue(blocked)
        old.replies.close() // External link loss while NonCancellable cleanup awaits evidence.
        runCurrent()
        advanceTimeBy(11)
        runCurrent()
        assertTrue(session.state.value is Cy01ConnectionState.Ready)
        assertEquals(2, connections)
        assertFalse(session.writeCallbackTimedOut)
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(3001)
        runCurrent()
        assertTrue(run.await().isFailure)
        session.stopAndJoin()
        assertTrue("a timed-out import must not resume cleanup writes on a replacement connection", fresh.writes.isEmpty())
        assertTrue("the power-cycle state must survive loss of the old activeLink", importer.writeCallbackTimedOut)
        assertEquals(listOf(ENTRY), old.writes)
        assertEquals(TERMINAL_TRACE, notes.last())
    }
    private class QueueLink(val acknowledge: Boolean, val timeoutFrame: String? = null) : GattLink {
        val queue = GattWriteQueue(100)
        val replies = Channel<ByteArray>(Channel.UNLIMITED)
        override val notifications = replies.receiveAsFlow()
        override val mtu = MutableStateFlow(517)
        override val writeCallbackTimedOut get() = queue.callbackTimedOut
        val writes = mutableListOf<String>()
        private var inFlight = 0
        var maxInFlight = 0
        override suspend fun write(bytes: ByteArray) = queue.write {
            check(inFlight == 0) { "Two GATT writes overlapped" }
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            writes += hex(bytes)
            if (acknowledge && hex(bytes) != timeoutFrame) {
                inFlight--
                queue.onWriteComplete(0)
                if (bytes.contentEquals(Cy01CommandFactory.transferModeExitCommand().frame()))
                    replies.trySend(Cy01FrameCodec.encode(0x41, byteArrayOf(2,1,9,-1,4)))
            }
            true
        }
        override fun close() { queue.cancelAll() }
    }
    companion object {
        private val ENTRY = hex(Cy01CommandFactory.transferModeEnterCommand().frame())
        private val HEARTBEAT = hex(Cy01CommandFactory.transferHeartbeatCommand().frame())
        private val COUNT = hex(Cy01CommandFactory.mediaCountsQueryCommand().frame())
        private val EXIT = hex(Cy01CommandFactory.transferModeExitCommand().frame())
        private val RESET = hex(Cy01CommandFactory.transferP2pResetCommand().frame())
        private const val TERMINAL_TRACE = "GATT callback timeout: connection writes barred; cleanup incomplete; power-cycle required"
        private fun hex(bytes: ByteArray) = bytes.joinToString(" ") { "%02X".format(it.toInt() and 255) }
    }
}
