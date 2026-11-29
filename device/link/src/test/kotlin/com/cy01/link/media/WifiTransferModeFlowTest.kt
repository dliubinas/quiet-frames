package com.cy01.link.media

import com.cy01.link.DisconnectCause
import com.cy01.link.TransferSession
import com.cy01.link.transfer.TransferModeEntry
import com.cy01.link.transfer.TransferModeHeartbeat
import com.cy01.link.SendResult
import com.cy01.protocol.Cy01CommandFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.flow.emptyFlow
import com.cy01.link.transfer.OnePhotoImport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Synthetic frames and fake framework callbacks exercise transfer ordering, teardown and refusal.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WifiTransferModeFlowTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val glasses = P2pPeer("DIRECT-xy-CY01DE5BF729AA01", "de:5b:f7:29:aa:01")
    private val mac = "DE:5B:F7:29:AA:01"

    private val accepted = "02 01 04 01 03 00 02 00 41 42 43 58 59"

    /** The address report, `0x73` subtype `08`, IPv4 in payload[1..4]. */
    private val addressReport = "08 C0 A8 31 01"

    @Test fun `cancel during entry keeps P2P alive until caller exit reply settle and reset`() = runTest(StandardTestDispatcher()) {
        val timeline = mutableListOf<String>()
        val ops = FakeP2pJoinOps(timeline = timeline)
        val session = FakeFlowSession()
        val capability = session.openTransfer("guarded import")!!
        val join = P2pClientJoin(ops)
        val transfer = WifiTransferModeFlow(
            session, backgroundScope, { GlassesIdentity(mac) }, join,
            TransferModeHeartbeat(session, capability), TransferModeEntry(session, capability),
            TransferTeardown(join), { Result.success(TransferSession(it)) }, { null },
            deferTeardown = true,
        )
        session.onSend = { command ->
            timeline += "send:${command.name()}"
            if (command == Cy01CommandFactory.transferModeExitCommand()) {
                timeline += "exit-reply"
                session.emitRaw(0x41, FakeFlowSession.payload("02 01 09 FF 04"))
            }
        }
        val importer = OnePhotoImport(session, capability, transfer::enterTransferMode,
            { emptyFlow() }, { _, _ -> error("never fetch") }, {}, transfer::finish, { true },
            preflight = { Result.success(Unit) })
        val job = launch { importer.run() }
        runCurrent()
        assertEquals(listOf(Cy01CommandFactory.transferModeEnterCommand()), session.sent)
        job.cancel()
        runCurrent()
        assertTrue("phone teardown must wait for reply/settle/reset: $timeline", ops.calls.none { it == "cancelConnect" || it == "closeChannel" })
        assertTrue(job.isActive.not() && job.isCompleted.not())
        advanceTimeBy(3_001)
        runCurrent()
        job.join()
        assertEquals(listOf(Cy01CommandFactory.transferModeEnterCommand(), Cy01CommandFactory.transferModeExitCommand(), Cy01CommandFactory.transferP2pResetCommand()), session.sent)
        assertEquals(listOf("BC 41 04 00 93 5C 02 01 04 01", "BC 41 03 00 11 96 02 01 09", "BC 41 03 00 91 94 02 01 0F"),
            session.sent.map { command -> command.frame().joinToString(" ") { "%02X".format(it.toInt() and 255) } })
        assertTrue(timeline.indexOf("p2p:cancelConnect") > timeline.indexOf("send:${Cy01CommandFactory.transferP2pResetCommand().name()}"))
        assertEquals(1, ops.calls.count { it == "cancelConnect" })
        val calls = ops.calls.size
        transfer.finish()
        assertEquals(calls, ops.calls.size)
        assertEquals(0, session.subscribers)
    }

    @Test
    fun `the happy path acquires a binding at the agreed address`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = {
            session.emitRaw(0x41, FakeFlowSession.payload(accepted))
            session.emitRaw(0x73, FakeFlowSession.payload(addressReport))
        }
        var acquiredFor: String? = null

        val result = flow(ops, session) { address ->
            acquiredFor = address
            Result.success(TransferSession(address, 80, "token"))
        }.enterTransferMode()

        assertTrue("expected success, got $result", result.isSuccess)
        assertEquals("192.168.49.1", acquiredFor)
        assertEquals(
            listOf(Cy01CommandFactory.transferModeEnterCommand(), Cy01CommandFactory.transferHeartbeatCommand()),
            session.sent,
        )
    }

    /** Each confirmed action can run its transfer once. A second attempt is refused before any work. */
    @Test
    fun `a flow runs once and refuses a second run`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = {
            session.emitRaw(0x41, FakeFlowSession.payload(accepted))
            session.emitRaw(0x73, FakeFlowSession.payload(addressReport))
        }
        val flow = flow(ops, session) { address -> Result.success(TransferSession(address, 80, "token")) }

        assertTrue(flow.enterTransferMode().isSuccess)
        val callsAfterFirst = ops.calls.size
        val second = flow.enterTransferMode()

        assertTrue(second.isFailure)
        assertTrue(second.exceptionOrNull()!!.message!!.contains("already run"))
        val sentAfterFirst = 2 // entry and its one heartbeat
        assertEquals("the second run must send nothing", sentAfterFirst, session.sent.size)
        assertEquals("the second run must touch no P2P state", callsAfterFirst, ops.calls.size)
    }

    /**
     * Use a shared timeline to check that P2P discovery starts before BLE entry.
     * The order between those operations is visible only when recorded together.
     */
    @Test
    fun `peer discovery starts before the BLE command`() = runTest(dispatcher) {
        val timeline = mutableListOf<String>()
        val ops = FakeP2pJoinOps(timeline = timeline).apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = { command ->
            timeline += "send:${command.name()}"
            if (command == Cy01CommandFactory.transferModeEnterCommand()) {
                session.emitRaw(0x41, FakeFlowSession.payload(accepted))
                session.emitRaw(0x73, FakeFlowSession.payload(addressReport))
            }
        }

        flow(ops, session).enterTransferMode()

        val discovery = timeline.indexOf("p2p:startPeerDiscovery")
        val entry = timeline.indexOf("send:${Cy01CommandFactory.transferModeEnterCommand().name()}")
        assertTrue("discovery must be recorded: $timeline", discovery >= 0)
        assertTrue("entry must be recorded: $timeline", entry >= 0)
        assertTrue("discovery must precede the BLE command: $timeline", discovery < entry)
    }

    @Test
    fun `unconfirmed replies stop before any heartbeat or P2P connect`() = runTest(dispatcher) {
        val unsupportedMarker = FakeFlowSession.payload(accepted).apply { this[3] = 2 }
        val truncated = FakeFlowSession.payload(accepted).dropLast(1).toByteArray()
        for (reply in listOf(unsupportedMarker, truncated)) {
            val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
            val session = FakeFlowSession()
            session.onSend = { session.emitRaw(0x41, reply) }

            val flow = flow(ops, session) { error("must not try to bind") }
            val result = flow.enterTransferMode()

            assertTrue(result.isFailure)
            assertEquals(listOf(Cy01CommandFactory.transferModeEnterCommand()), session.sent)
            assertTrue(ops.connectedTo.isEmpty())
            assertTrue(flow.trail.any { it.contains("did not confirm") })
            assertTrue(flow.trail.any { it.contains("teardown sent no BLE command") })
        }
    }

    /** Live HeyCyan traffic showed one heartbeat immediately after the glasses accepted entry. */
    @Test
    fun `one heartbeat is sent right after entry is accepted`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = { command ->
            if (command == Cy01CommandFactory.transferModeEnterCommand()) {
                session.emitRaw(0x41, FakeFlowSession.payload(accepted))
                session.emitRaw(0x73, FakeFlowSession.payload(addressReport))
            }
        }

        val flow = flow(ops, session)
        flow.enterTransferMode()

        assertEquals(1, session.sent.count { it == Cy01CommandFactory.transferHeartbeatCommand() })
        assertEquals(Cy01CommandFactory.transferModeEnterCommand(), session.sent.first())
        assertTrue(flow.trail.any { it.contains("heartbeat 45 04 01: Sent") })
    }

    @Test
    fun `an unrecognized notify cannot satisfy rendezvous or generate a write`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = { command ->
            if (command == Cy01CommandFactory.transferModeEnterCommand()) {
                session.emitRaw(0x41, FakeFlowSession.payload(accepted))
                session.emitRaw(0x73, FakeFlowSession.payload("7F C0 A8 31 01"))
            }
        }

        val transfer = flow(ops, session) { error("must not try to bind") }
        val result = transfer.enterTransferMode()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("BLE_ADDRESS_REPORT") == true)
        assertEquals(
            listOf(Cy01CommandFactory.transferModeEnterCommand(), Cy01CommandFactory.transferHeartbeatCommand()),
            session.sent,
        )
    }

    /** Both halves are required: an association with no address report times out visibly. */
    @Test
    fun `an address report that never arrives is a visible timeout`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = { session.emitRaw(0x41, FakeFlowSession.payload(accepted)) }

        val flow = flow(ops, session)
        val result = flow.enterTransferMode()

        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull()?.message?.contains("BLE_ADDRESS_REPORT") == true,
        )
    }

    /** Two sources that disagree are refused rather than ranked, at flow level too. */
    @Test
    fun `disagreeing addresses refuse the transfer`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = {
            session.emitRaw(0x41, FakeFlowSession.payload(accepted))
            // 192.168.49.8, against the group owner's 192.168.49.1.
            session.emitRaw(0x73, FakeFlowSession.payload("08 C0 A8 31 08"))
        }

        val result = flow(ops, session).enterTransferMode()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("refusing to guess") == true)
    }

    /** A missing runtime permission stops before a single framework call is made. */
    @Test
    fun `a missing permission makes no P2P call and no BLE write`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps()
        val session = FakeFlowSession()

        val result = flow(ops, session, permission = "NEARBY_WIFI_DEVICES is not granted")
            .enterTransferMode()

        assertTrue(result.isFailure)
        assertTrue(ops.calls.isEmpty())
        assertTrue(session.sent.isEmpty())
    }

    /** A binding the adapter refuses brings the group down rather than leaving it up. */
    @Test
    fun `a refused binding tears the transfer down`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = {
            session.emitRaw(0x41, FakeFlowSession.payload(accepted))
            session.emitRaw(0x73, FakeFlowSession.payload(addressReport))
        }

        val flow = flow(ops, session) { Result.failure(IllegalStateException("interface gone")) }
        val result = flow.enterTransferMode()

        assertTrue(result.isFailure)
        assertTrue(ops.calls.contains("cancelConnect"))
        assertTrue(flow.trail.any { it.contains("interface binding refused") })
    }

    /** Models the observed phone-owner topology using synthetic addresses. */
    @Test
    fun `with the phone as group owner the BLE-reported address is used`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply {
            visiblePeers = listOf(glasses)
            formGroupOnConnect = P2pConnectionSnapshot(
                groupFormed = true,
                groupOwnerAddress = "192.168.49.1",
                isGroupOwner = true,
            )
        }
        val session = FakeFlowSession()
        session.onSend = { command ->
            if (command == Cy01CommandFactory.transferModeEnterCommand()) {
                session.emitRaw(0x41, FakeFlowSession.payload(accepted))
                session.emitRaw(0x73, FakeFlowSession.payload("08 C0 A8 31 2A"))
            }
        }
        var acquiredFor: String? = null

        val flow = flow(ops, session) { address ->
            acquiredFor = address
            Result.success(TransferSession(address, 80, "token"))
        }
        val result = flow.enterTransferMode()

        assertTrue("expected success, got $result ${flow.trail}", result.isSuccess)
        assertEquals("192.168.49.42", acquiredFor)
        assertTrue(flow.trail.any { it.contains("as group owner") })
    }

    /**
     * A queued dispatcher can delay the notification subscription even after the collector
     * is launched. This test emits the address with the entry reply to verify the rendezvous
     * receives it. The event flow does not replay early reports.
     */
    @Test
    fun `the notify listener is subscribed before the entry command is sent`() = runTest(dispatcher) {
        // The caller runs eagerly (Unconfined) while the flow's own scope is queued: the
        // arrangement in which a launched-but-unawaited collector subscribes too late.
        val queued = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        var subscribersAtEntry = -1
        session.onSend = { command ->
            if (command == Cy01CommandFactory.transferModeEnterCommand()) {
                subscribersAtEntry = session.subscribers
                session.emitRaw(0x41, FakeFlowSession.payload(accepted))
                session.emitRaw(0x73, FakeFlowSession.payload(addressReport))
            }
        }

        val flow = build(
            queued, ops, session, permission = null,
            acquire = { address -> Result.success(TransferSession(address, 80, "token")) },
            // Production waits with delay(); virtual time lets the queued listener run.
            pause = { delay(it) },
        )
        val result = flow.enterTransferMode()
        queued.cancel()

        // Two listeners: the entry's own reply collector and the flow's 0x73 collector.
        assertEquals("both listeners must be attached before the command", 2, subscribersAtEntry)
        assertTrue("the report must not be lost: ${flow.trail}", result.isSuccess)
    }

    /**
     * On a queued dispatcher, the flow awaits the heartbeat before any P2P join.
     * The shared timeline checks the order of the BLE send and the join.
     */
    @Test
    fun `the heartbeat is sent before the P2P join on a queued dispatcher`() = runTest(dispatcher) {
        val queued = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val timeline = mutableListOf<String>()
        val ops = FakeP2pJoinOps(timeline = timeline).apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = { command ->
            timeline += "send:${command.name()}"
            if (command == Cy01CommandFactory.transferModeEnterCommand()) {
                session.emitRaw(0x41, FakeFlowSession.payload(accepted))
                session.emitRaw(0x73, FakeFlowSession.payload(addressReport))
            }
        }
        val flow = build(
            queued, ops, session, permission = null,
            acquire = { address -> Result.success(TransferSession(address, 80, "token")) },
            pause = { delay(it) },
        )

        flow.enterTransferMode()
        queued.cancel()

        val beat = timeline.indexOf("send:${Cy01CommandFactory.transferHeartbeatCommand().name()}")
        val connect = timeline.indexOf("p2p:connect")
        assertTrue("heartbeat must be sent: $timeline", beat >= 0)
        assertTrue("heartbeat must precede the P2P connect: $timeline", connect < 0 || beat < connect)
    }

    /** A heartbeat send failure ends the transfer before any P2P join. */
    @Test
    fun `a failed heartbeat stops the transfer and records why`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.capabilityResult = { command ->
            if (command == Cy01CommandFactory.transferHeartbeatCommand()) SendResult.Failed(DisconnectCause.Timeout)
            else SendResult.Sent
        }
        session.onSend = { command ->
            if (command == Cy01CommandFactory.transferModeEnterCommand()) {
                session.emitRaw(0x41, FakeFlowSession.payload(accepted))
            }
        }

        val flow = flow(ops, session)
        val result = flow.enterTransferMode()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("heartbeat was not sent"))
        assertTrue("no P2P connect after a failed heartbeat", ops.connectedTo.isEmpty())
        assertTrue(flow.trail.any { it.contains("P2P connection and discovery cancelled") })
    }

    /** Record a durable intent before each entry and heartbeat, then record its send result. */
    @Test
    fun `entry and heartbeat are each recorded around their writes`() = runTest(dispatcher) {
        val timeline = mutableListOf<String>()
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = { command ->
            timeline += "send:${command.name()}"
            if (command == Cy01CommandFactory.transferModeEnterCommand()) {
                session.emitRaw(0x41, FakeFlowSession.payload(accepted))
                session.emitRaw(0x73, FakeFlowSession.payload(addressReport))
            }
        }
        val flow = build(
            backgroundScope, ops, session, permission = null,
            acquire = { address -> Result.success(TransferSession(address, 80, "token")) },
            record = { line -> timeline += "note:$line"; true },
        )

        flow.enterTransferMode()

        val entrySend = timeline.indexOf("send:${Cy01CommandFactory.transferModeEnterCommand().name()}")
        val beatSend = timeline.indexOf("send:${Cy01CommandFactory.transferHeartbeatCommand().name()}")
        assertEquals("note:intent: send transfer entry 02 01 04 01", timeline[entrySend - 1])
        assertTrue(timeline.subList(entrySend, beatSend).any { it.startsWith("note:entry result:") })
        assertEquals("note:intent: send heartbeat 45 04 01", timeline[beatSend - 1])
        assertTrue(timeline.drop(beatSend).any { it.startsWith("note:heartbeat result:") })
    }

    /** The entry requires a saved intent before sending. */
    @Test
    fun `a failed entry intent sends nothing`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        val flow = build(
            backgroundScope, ops, session, permission = null,
            acquire = { address -> Result.success(TransferSession(address, 80, "token")) },
            record = { line -> !line.contains("intent: send transfer entry") },
        )

        val result = flow.enterTransferMode()

        assertTrue(result.isFailure)
        assertTrue("no entry may be sent", session.sent.isEmpty())
    }

    /** If the heartbeat intent cannot be saved, the flow goes directly to teardown. */
    @Test
    fun `a failed heartbeat intent sends no heartbeat and tears down`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        session.onSend = { command ->
            if (command == Cy01CommandFactory.transferModeEnterCommand()) {
                session.emitRaw(0x41, FakeFlowSession.payload(accepted))
            }
        }
        val flow = build(
            backgroundScope, ops, session, permission = null,
            acquire = { address -> Result.success(TransferSession(address, 80, "token")) },
            record = { line -> !line.contains("intent: send heartbeat") },
        )

        val result = flow.enterTransferMode()

        assertTrue(result.isFailure)
        assertEquals(listOf(Cy01CommandFactory.transferModeEnterCommand()), session.sent)
        assertTrue(flow.trail.any { it.contains("P2P connection and discovery cancelled") })
    }

    /** Nothing in this flow may ever remove a Wi-Fi Direct group. */
    @Test
    fun `no path removes a group`() = runTest(dispatcher) {
        val ops = FakeP2pJoinOps().apply { visiblePeers = listOf(glasses) }
        val session = FakeFlowSession()
        val truncated = FakeFlowSession.payload(accepted).copyOf(7)
        session.onSend = { session.emitRaw(0x41, truncated) }

        flow(ops, session).enterTransferMode()

        assertTrue(ops.calls.none { it.contains("removeGroup") })
    }

    private fun TestScope.flow(
        ops: FakeP2pJoinOps,
        session: FakeFlowSession,
        permission: String? = null,
        acquire: suspend (String) -> Result<TransferSession> = { address ->
            Result.success(TransferSession(address, 80, "token"))
        },
    ): WifiTransferModeFlow = build(backgroundScope, ops, session, permission, acquire)

    private fun build(
        scope: CoroutineScope,
        ops: FakeP2pJoinOps,
        session: FakeFlowSession,
        permission: String?,
        acquire: suspend (String) -> Result<TransferSession>,
        pause: suspend (Long) -> Unit = { yield() },
        record: suspend (String) -> Boolean = { true },
    ): WifiTransferModeFlow {
        val capability = session.openTransfer("flow test")!!
        val join = P2pClientJoin(ops)
        return WifiTransferModeFlow(
            session = session,
            scope = scope,
            identity = { GlassesIdentity(bleMacAddress = mac) },
            join = join,
            heartbeat = TransferModeHeartbeat(session, capability),
            entry = TransferModeEntry(session, capability),
            teardown = TransferTeardown(join),
            acquireBinding = acquire,
            permissionCheck = { permission },
            pause = pause,
            record = record,
        )
    }
}
