package com.cy01.companion.media

import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01Telemetry
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.OpusFrame
import com.cy01.link.RemoteMediaItem
import com.cy01.link.SendResult
import com.cy01.link.TransferSession
import com.cy01.link.transfer.DeletionTriggerProbe
import com.cy01.link.transfer.DeletionTriggerResult
import com.cy01.link.transfer.OnePhotoImport
import com.cy01.protocol.Cy01Command
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01Frame
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.URI

/**
 * A relaunch creates a fresh store instance, session and controller over the same persistent
 * preferences. The album safety test attempt and the use of its import permit survive it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SessionPermitRelaunchTest {
    private val context = RuntimeEnvironment.getApplication()
    private val address = "AA:BB:CC:DD:EE:FF"
    private fun persistentStore() = PreferencesDeletionResultStore(context) { address }

    private val transferWrites = listOf(
        Cy01CommandFactory.transferModeEnterCommand(),
        Cy01CommandFactory.transferHeartbeatCommand(),
        Cy01CommandFactory.transferModeExitCommand(),
        Cy01CommandFactory.transferP2pResetCommand(),
    )

    @Test fun `the safety test after any attempt refuses a relaunch with zero grants and zero writes`() =
        runTest(StandardTestDispatcher()) {
            val first = LaunchSession()
            var claimableAtGrant: Boolean? = null
            val tester = probeController(this, first, persistentStore()) {
                // A process killed at the moment of the grant must already have spent the safety test attempt.
                claimableAtGrant = persistentStore().claimProbeRun()
            }
            tester.run(true)
            advanceUntilIdle()
            assertEquals(false, claimableAtGrant)
            assertEquals(1, first.grants)
            assertEquals(transferWrites, first.writes)
            assertEquals(DeletionTriggerResult.SurvivesBoth, persistentStore().read())

            val relaunched = LaunchSession()
            var probesBuilt = 0
            val again = probeController(this, relaunched, persistentStore()) { probesBuilt++ }
            again.run(true)
            advanceUntilIdle()
            assertTrue("${again.state.value}", again.state.value is DeletionTestState.Refused)
            assertEquals(0, relaunched.grants)
            assertEquals(emptyList<Cy01Command>(), relaunched.writes)
            assertEquals(0, probesBuilt)
            assertEquals("a refused relaunch must keep the recorded safety test result",
                DeletionTriggerResult.SurvivesBoth, persistentStore().read())
        }

    @Test fun `a safety test that failed before any write is still spent across a relaunch`() =
        runTest(StandardTestDispatcher()) {
            val first = LaunchSession(answersCounts = false)
            val tester = probeController(this, first, persistentStore())
            tester.run(true)
            advanceUntilIdle()
            assertTrue((tester.state.value as DeletionTestState.Finished).result is DeletionTriggerResult.NotRun)
            assertEquals(1, first.grants)

            val relaunched = LaunchSession()
            val again = probeController(this, relaunched, persistentStore())
            again.run(true)
            advanceUntilIdle()
            assertTrue(again.state.value is DeletionTestState.Refused)
            assertEquals(0, relaunched.grants)
            assertEquals(emptyList<Cy01Command>(), relaunched.writes)
        }

    @Test fun `after a completed import relaunch grants no capability and sends no writes`() =
        runTest(StandardTestDispatcher()) {
            assertTrue(persistentStore().save(DeletionTriggerResult.ExitClearsAlbum))
            val first = LaunchSession()
            var permitAtBuild: DeletionTriggerResult? = DeletionTriggerResult.NotRun("unset")
            val importer = importController(this, first, persistentStore(), fetchSucceeds = true) {
                // The permit must already be committed before the importer can issue any write.
                permitAtBuild = persistentStore().consumeImportPermit()
            }
            runCurrent()
            importer.checkAlbum()
            runCurrent()
            importer.acknowledge(true)
            importer.run(true)
            advanceUntilIdle()
            assertNull(permitAtBuild)
            assertEquals(1, first.grants)
            assertEquals(transferWrites, first.writes)

            assertSessionBRefusedAfterRelaunch()
        }

    @Test fun `after a failed import relaunch grants no capability and sends no writes`() =
        runTest(StandardTestDispatcher()) {
            assertTrue(persistentStore().save(DeletionTriggerResult.SurvivesBoth))
            val first = LaunchSession()
            val importer = importController(this, first, persistentStore(), fetchSucceeds = false)
            runCurrent()
            importer.checkAlbum()
            runCurrent()
            importer.acknowledge(true)
            importer.run(true)
            advanceUntilIdle()
            assertTrue(importer.state.value is OnePhotoImportState.Failed)
            assertEquals(1, first.grants)
            assertEquals("the failed attempt still reached the glasses", transferWrites, first.writes)

            assertSessionBRefusedAfterRelaunch()
        }

    @Test fun `same-process import after the album safety test keeps the permit usable after restart`() =
        runTest(StandardTestDispatcher()) {
            val first = LaunchSession()
            probeController(this, first, persistentStore()).run(true)
            advanceUntilIdle()
            assertEquals(DeletionTriggerResult.SurvivesBoth, persistentStore().read())
            assertEquals(transferWrites, first.writes)

            val importer = importController(this, first, persistentStore(), fetchSucceeds = true) {
                error("a refused grant must never build an importer")
            }
            runCurrent()
            importer.checkAlbum()
            runCurrent()
            importer.acknowledge(true)
            importer.run(true)
            advanceUntilIdle()
            val failure = importer.state.value as OnePhotoImportState.Failed
            assertEquals(ImportMessage.Resource(com.cy01.companion.R.string.original_import_restart_required), failure.reason)
            assertEquals(2, first.grants)
            assertEquals(transferWrites, first.writes)
            assertEquals(ImportPermitStatus.Available, persistentStore().importPermitStatus())

            val relaunched = LaunchSession()
            val again = importController(this, relaunched, persistentStore(), fetchSucceeds = true)
            runCurrent()
            again.checkAlbum()
            runCurrent()
            again.acknowledge(true)
            again.run(true)
            advanceUntilIdle()
            assertEquals(transferWrites, relaunched.writes)
            assertEquals(ImportPermitStatus.Spent, persistentStore().importPermitStatus())
        }

    @Test fun `only a new safety test result issues a new import permit`() {
        val store = persistentStore()
        assertTrue(store.save(DeletionTriggerResult.ExitClearsAlbum))
        assertEquals(DeletionTriggerResult.ExitClearsAlbum, store.consumeImportPermit())
        assertNull(persistentStore().consumeImportPermit())
        assertEquals("the answer itself is kept", DeletionTriggerResult.ExitClearsAlbum, persistentStore().read())
        assertTrue(store.save(DeletionTriggerResult.SurvivesBoth))
        assertEquals(DeletionTriggerResult.SurvivesBoth, persistentStore().consumeImportPermit())
        assertNull(persistentStore().consumeImportPermit())
    }

    @Test fun `nothing the app does unlocks a second safety test`() {
        assertTrue(persistentStore().claimProbeRun())
        assertTrue(persistentStore().save(null))
        assertTrue(persistentStore().save(DeletionTriggerResult.SurvivesBoth))
        assertEquals(DeletionTriggerResult.SurvivesBoth, persistentStore().consumeImportPermit())
        assertEquals(false, persistentStore().claimProbeRun())
    }

    private fun TestScope.assertSessionBRefusedAfterRelaunch() {
        val relaunched = LaunchSession()
        var importersBuilt = 0
        val again = OnePhotoImportController(CoroutineScope(coroutineContext + SupervisorJob()), relaunched::openTransfer, persistentStore(), relaunched, MutableStateFlow(address)) {
            importersBuilt++
            error("a relaunch must not build an importer")
        }
        again.run(true)
        advanceUntilIdle()
        assertTrue("${again.state.value}", again.state.value is OnePhotoImportState.Failed)
        assertEquals(0, relaunched.grants)
        assertEquals(emptyList<Cy01Command>(), relaunched.writes)
        assertEquals(0, importersBuilt)
    }

    private fun probeController(
        scope: CoroutineScope,
        session: LaunchSession,
        store: DeletionResultStore,
        onBuild: () -> Unit = {},
    ) = DeletionTestController(scope, session::openTransfer, store) { capability ->
        onBuild()
        DeletionTriggerProbe(
            session = session, capability = capability,
            enterTransfer = {
                session.send(Cy01CommandFactory.transferModeEnterCommand(), capability)
                session.send(Cy01CommandFactory.transferHeartbeatCommand(), capability)
                Result.success(TransferSession("192.168.49.221"))
            },
            listRemote = { listOf(RemoteMediaItem("20260925_120000.jpg", null)).asFlow() },
            release = {}, finishTransfer = { emptyList() },
            countTimeoutMs = 10, pause = {},
        )
    }

    private fun importController(
        scope: CoroutineScope,
        session: LaunchSession,
        store: DeletionResultStore,
        fetchSucceeds: Boolean,
        onBuild: () -> Unit = {},
    ) = OnePhotoImportController(CoroutineScope(scope.coroutineContext + SupervisorJob()), session::openTransfer, store, session, MutableStateFlow(address)) { capability ->
        onBuild()
        OnePhotoImport(session, capability,
            enterTransfer = {
                session.send(Cy01CommandFactory.transferModeEnterCommand(), capability)
                session.send(Cy01CommandFactory.transferHeartbeatCommand(), capability)
                Result.success(TransferSession("192.168.49.221"))
            },
            listRemote = { listOf(RemoteMediaItem("20260925_120000.jpg", null)).asFlow() },
            fetch = { _, item ->
                if (fetchSucceeds) Result.success(URI("file:/private/${item.filename}"))
                else Result.failure(IllegalStateException("offline fetch failure"))
            },
            release = {}, finishTransfer = { emptyList() }, record = { true },
            preflight = { Result.success(Unit) },
        )
    }
}

/**
 * One process's session: issues one capability, as `Cy01SessionImpl` does, and records every
 * transfer write it accepts. The glasses it stands for hold one photo that nothing deletes, and
 * answer the exit with `0x41 02 01 09 FF 04`, as observed live on one unit. The simulated reply
 * lets `OnePhotoImport` proceed with its conditional reset.
 */
private class LaunchSession(private val answersCounts: Boolean = true) : Cy01Session {
    var grants = 0
    val writes = mutableListOf<Cy01Command>()
    private var issued: Cy01TransferCapability? = null

    override fun openTransfer(ownerAction: String): Cy01TransferCapability? {
        grants++
        if (issued != null) return null
        return Cy01TransferCapability(ownerAction).also { issued = it }
    }

    override suspend fun send(command: Cy01Command, capability: Cy01TransferCapability): SendResult {
        if (capability !== issued || !capability.claim(command)) return SendResult.Rejected("not this session's step")
        writes += command
        if (command == Cy01CommandFactory.transferModeExitCommand()) {
            _events.tryEmit(Cy01DomainEvent.Unknown(0x41, byteArrayOf(0x02, 0x01, 0x09, 0xFF.toByte(), 0x04)))
        }
        return SendResult.Sent
    }

    override suspend fun freshMediaCounts(timeoutMs: Long) = if (answersCounts) Result.success(Cy01DomainEvent.MediaCounts(1, 0, 0, 1)) else Result.failure(IllegalStateException("No fresh response"))

    override suspend fun send(command: Cy01Command): SendResult {
        if (command != Cy01CommandFactory.mediaCountsQueryCommand()) return SendResult.Rejected("not scripted")
        if (answersCounts) _events.tryEmit(Cy01DomainEvent.MediaCounts(1, 0, 0, reportType = 1))
        return SendResult.Sent
    }

    private val _events = MutableSharedFlow<Cy01DomainEvent>(extraBufferCapacity = 16)
    override val events: SharedFlow<Cy01DomainEvent> = _events
    override val state: StateFlow<Cy01ConnectionState> =
        MutableStateFlow(Cy01ConnectionState.Ready(mtu = 517, sinceEpochMs = 0))
    override val telemetry: StateFlow<Cy01Telemetry> = MutableStateFlow(Cy01Telemetry(photos = 1, videos = 0, recordings = 0))
    override val opus: Flow<OpusFrame> = emptyFlow()
    override val thumbnailFrames: Flow<Cy01Frame> = emptyFlow()
}
