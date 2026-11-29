package com.cy01.companion.media

import com.cy01.companion.R
import com.cy01.link.*
import com.cy01.link.transfer.*
import com.cy01.protocol.Cy01Command
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01Frame
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.URI

@OptIn(ExperimentalCoroutinesApi::class)
class OnePhotoImportControllerTest {
    @Test fun `entry timeout UI survives replacement during recovery evidence`() = runTest { timeoutUi(Cy01CommandFactory.transferModeEnterCommand()) }
    @Test fun `heartbeat timeout UI survives replacement during recovery evidence`() = runTest { timeoutUi(Cy01CommandFactory.transferHeartbeatCommand()) }
    @Test fun `count timeout UI preserves verified save after replacement during verification`() = runTest { timeoutUi(null) }
    @Test fun `exit timeout UI preserves verified save after replacement during cleanup`() = runTest { timeoutUi(Cy01CommandFactory.transferModeExitCommand()) }
    @Test fun `reset timeout UI preserves verified save after replacement during cleanup`() = runTest { timeoutUi(Cy01CommandFactory.transferP2pResetCommand()) }
    @Test fun `cancelled timeout UI survives replacement during recovery evidence`() = runTest { timeoutUi(Cy01CommandFactory.transferModeEnterCommand(), cancelled = true) }

    private suspend fun TestScope.timeoutUi(target: Cy01Command?, cancelled: Boolean = false) {
        val rig = Rig(this)
        rig.session.timeoutCommand = target
        if (target == null) {
            rig.pauseAt = ImportStage.SavingAndVerifying
            rig.saveBeforeVerificationHold = true
        } else rig.holdTimeoutEvidence = true
        rig.prepare()
        rig.controller.run(true)
        runCurrent()
        if (target == Cy01CommandFactory.transferP2pResetCommand()) { advanceTimeBy(3_000); runCurrent() }
        if (target == null) rig.session.writeCallbackTimedOut = true // Concurrent accepted count timed out during verification.
        else assertTrue(rig.timeoutEvidenceHeld)
        val writesAtTimeout = rig.session.writes.toList()
        val stopping = if (cancelled) launch { rig.controller.cancelAndJoin() } else null
        runCurrent()
        // A fresh queue's current-link flag clears; the issued transfer retains its bar.
        rig.session.writeCallbackTimedOut = false
        rig.key.value = "replacement:2"
        runCurrent()
        rig.gate.complete(Unit)
        advanceTimeBy(3_001)
        runCurrent()
        stopping?.join()
        assertEquals("replacement gets zero transfer writes", writesAtTimeout, rig.session.writes)
        val expected = when (target) {
            Cy01CommandFactory.transferModeEnterCommand() -> expectedFrames.take(1)
            Cy01CommandFactory.transferHeartbeatCommand() -> expectedFrames.take(2)
            Cy01CommandFactory.transferModeExitCommand() -> expectedFrames.take(3)
            Cy01CommandFactory.transferP2pResetCommand() -> expectedFrames
            else -> expectedFrames.take(2)
        }
        assertEquals(expected, rig.session.writes.map { hex(it.frame()) })
        assertEquals(TERMINAL_TRACE, rig.notes.last())
        val terminal = rig.controller.state.value as OnePhotoImportState.TransportUnresponsive
        val saved = target == null || target == Cy01CommandFactory.transferModeExitCommand() || target == Cy01CommandFactory.transferP2pResetCommand()
        assertEquals(saved, terminal.photo != null)
        assertTrue(rig.store.used)
        assertEquals(1, rig.session.grants)
    }
    @Test fun `timeout recovery survives replacement during cleanup`() = runTest {
        val rig = Rig(this)
        rig.pauseAt = ImportStage.Cleanup
        rig.prepare()
        rig.controller.run(true)
        runCurrent()
        assertNotNull(rig.controller.savedPhoto)
        // Model a concurrent write's timeout while evidence flushing holds cleanup.
        // The device-layer regression independently proves that real session reconnect
        // clears this getter when replacing the poisoned activeLink with a fresh link.
        rig.session.writeCallbackTimedOut = true
        rig.session.writeCallbackTimedOut = false
        rig.key.value = "replacement:2"
        runCurrent()
        rig.gate.complete(Unit)
        advanceTimeBy(3001)
        runCurrent()
        val terminal = rig.controller.state.value as OnePhotoImportState.TransportUnresponsive
        assertNotNull(terminal.photo)
        assertEquals(expectedFrames.take(2), rig.session.writes.map { hex(it.frame()) })
        assertEquals(TERMINAL_TRACE, rig.notes.last())
    }

    @Test fun `count callback timeout has a recovery terminal without spending the permit`() = runTest {
        val rig = Rig(this)
        rig.session.beforeCounts = {
            rig.session.writeCallbackTimedOut = true
            rig.session.answer = Result.failure(IllegalStateException("Fresh album query was not sent: Failed(cause=Timeout)"))
        }
        rig.controller.checkAlbum()
        runCurrent()
        assertEquals(OnePhotoImportState.TransportUnresponsive(), rig.controller.state.value)
        assertFalse(rig.controller.decision.value.canImport)
        assertFalse(rig.store.used)
        assertTrue(rig.session.writes.isEmpty())
    }

    @Test fun `callback timeout preserves a verified save but never claims cleanup completed`() = runTest {
        val rig = Rig(this)
        rig.pauseAt = ImportStage.SavingAndVerifying
        rig.prepare()
        rig.controller.run(true)
        runCurrent()
        rig.session.writeCallbackTimedOut = true
        rig.gate.complete(Unit)
        runCurrent()
        val state = rig.controller.state.value as OnePhotoImportState.TransportUnresponsive
        assertNotNull(state.photo)
        assertTrue(rig.store.used)
        assertEquals(1, rig.fetches)
    }
    @Test fun `album zero report during the one fetch resets acknowledgement but preserves the local save`() = runTest {
        val rig = Rig(this)
        rig.pauseAt = ImportStage.Receiving
        rig.prepare()
        rig.controller.run(true)
        runCurrent()
        rig.session.emit(Cy01DomainEvent.MediaCounts(0, 0, 0, 1))
        runCurrent()
        assertFalse(rig.controller.decision.value.acknowledged)
        assertTrue(rig.controller.busy.value)
        rig.gate.complete(Unit)
        advanceTimeBy(3_001)
        runCurrent()
        assertTrue(rig.controller.state.value is OnePhotoImportState.Finished)
        assertEquals(1, rig.fetches)
        assertTrue(rig.store.used)
        assertEquals(expectedFrames, rig.session.writes.map { hex(it.frame()) })
    }
    @Test fun `navigation clears acknowledgement while the already confirmed run continues`() = runTest {
        val rig = Rig(this)
        rig.pauseAt = ImportStage.Listing
        rig.prepare()
        rig.controller.run(true)
        runCurrent()
        rig.controller.dismiss()
        assertFalse(rig.controller.decision.value.acknowledged)
        assertTrue(rig.controller.busy.value)
        rig.gate.complete(Unit)
        advanceTimeBy(3_001)
        runCurrent()
        assertTrue(rig.controller.state.value is OnePhotoImportState.Finished)
        assertEquals(1, rig.fetches)
        assertEquals(expectedFrames, rig.session.writes.map { hex(it.frame()) })
    }
    @Test fun `global Stop cancels pending permission and bars its late callback without spending permit`() = runTest {
        val rig = Rig(this)
        val operations = com.cy01.companion.shell.AppOperationCoordinator(backgroundScope,
            listOf(com.cy01.companion.shell.StopOperation(rig.controller.operationBusy, rig.controller::cancelAndJoin)))
        rig.controller.startsAllowed = { operations.startsAllowed }
        rig.prepare()
        val revision = rig.controller.decision.value.revision
        assertTrue(rig.controller.permissionRequested(revision))
        runCurrent()
        assertTrue(operations.busy.value)
        operations.stop()
        runCurrent()
        assertFalse(operations.busy.value)
        assertFalse(rig.controller.permissionFinished(revision))
        rig.controller.run(true, revision)
        assertTrue(rig.session.writes.isEmpty())
        assertFalse(rig.store.used)
    }

    @Test fun `failed fetch is never repeated and the permit remains spent`() = runTest {
        val rig = Rig(this)
        rig.fetchFails = true
        rig.prepare()
        rig.controller.run(true)
        advanceTimeBy(3_001)
        runCurrent()
        assertTrue(rig.controller.state.value is OnePhotoImportState.Failed)
        rig.controller.run(true)
        assertEquals(1, rig.fetches)
        assertTrue(rig.store.used)
        assertEquals(expectedFrames, rig.session.writes.map { hex(it.frame()) })
    }
    @Test fun `every pre-entry refusal makes zero transfer writes and keeps the permit`() = runTest {
        val cases = listOf(
            "disconnected" to null,
            "empty" to Cy01DomainEvent.MediaCounts(0, 0, 0, 1),
            "multiple photos" to Cy01DomainEvent.MediaCounts(2, 0, 0, 1),
            "video" to Cy01DomainEvent.MediaCounts(1, 1, 0, 1),
            "audio" to Cy01DomainEvent.MediaCounts(1, 0, 1, 1),
            "unknown" to null,
            "uncorrelated" to null,
            "spent" to Cy01DomainEvent.MediaCounts(1, 0, 0, 1),
        )
        for ((name, count) in cases) {
            val rig = Rig(this)
            rig.session.answer = count?.let { Result.success(it) } ?: Result.failure(IllegalStateException("No fresh correlated response"))
            if (name == "disconnected") rig.session.state.value = Cy01ConnectionState.Idle
            if (name == "spent") rig.store.used = true
            rig.controller.checkAlbum()
            runCurrent()
            rig.controller.acknowledge(true)
            rig.controller.run(true)
            runCurrent()
            assertFalse(name, rig.controller.decision.value.canImport)
            assertNotNull(name, rig.controller.decision.value.reason)
            assertEquals(name, 0, rig.session.grants)
            assertEquals(name, emptyList<Cy01Command>(), rig.session.writes)
            assertEquals(name, name == "spent", rig.store.used)
        }
    }

    @Test fun `failure to commit import permit after opening transfer makes zero transfer writes`() = runTest {
        val rig = Rig(this).apply { store.commitAllowed = false }
        rig.prepare()
        rig.controller.run(true)
        runCurrent()

        val failure = rig.controller.state.value as OnePhotoImportState.Failed
        assertEquals(ImportMessage.Resource(R.string.original_import_permit_save_failed), failure.reason)
        assertEquals(1, rig.session.grants)
        assertTrue(rig.session.writes.isEmpty())
        assertEquals(0, rig.fetches)
        assertFalse(rig.store.used)
    }

    @Test fun `stale permission completion and device change before collectors run cannot start`() = runTest {
        for (change in listOf("time", "device", "counts", "dismiss", "stop")) {
            val rig = Rig(this)
            rig.prepare()
            val revision = rig.controller.decision.value.revision
            when (change) {
                "time" -> rig.now = OnePhotoImportController.FRESH_MS + 1
                "device" -> rig.key.value = "other:2"
                "counts" -> rig.session.telemetry.value = Cy01Telemetry(photos = 2, videos = 0, recordings = 0)
                "dismiss" -> rig.controller.dismiss()
                "stop" -> rig.controller.startsAllowed = { false }
            }
            // Intentionally don't dispatch the invalidation collectors before the callback.
            rig.controller.run(true, revision)
            runCurrent()
            assertEquals(change, 0, rig.session.grants)
            assertTrue(change, rig.session.writes.isEmpty())
            assertFalse(change, rig.store.used)
        }
    }

    @Test fun `counts changing and dismissing clear acknowledgement and restart never restores it`() = runTest {
        val rig = Rig(this)
        rig.prepare()
        rig.session.emit(Cy01DomainEvent.MediaCounts(2, 0, 0, 1))
        runCurrent()
        assertFalse(rig.controller.decision.value.acknowledged)
        rig.prepare()
        rig.controller.dismiss()
        assertFalse(rig.controller.decision.value.acknowledged)
        val restarted = Rig(this, store = rig.store)
        assertFalse(restarted.controller.decision.value.acknowledged)
    }

    @Test fun `a pending album check from another device is discarded`() = runTest {
        val rig = Rig(this)
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeCounts = { answer.await() }
        rig.controller.checkAlbum()
        runCurrent()
        rig.key.value = "other:2"
        runCurrent()
        answer.complete(Unit)
        runCurrent()
        assertFalse(rig.controller.decision.value.canImport)
        assertNull(rig.controller.decision.value.counts)
        assertEquals(0, rig.session.grants)
    }

    @Test fun `missing listing inconclusive and unknown permits are refused without consuming`() = runTest {
        for (result in listOf<DeletionTriggerResult?>(null, DeletionTriggerResult.ListingClearsAlbum, DeletionTriggerResult.Inconclusive("unknown"))) {
            val rig = Rig(this, store = MemoryDeletionResultStore(result))
            rig.prepare()
            rig.controller.run(true)
            assertEquals(0, rig.session.grants)
            assertFalse(rig.store.used)
        }
    }

    @Test fun `sole listed filename is disclosed and fetched once and verified before saved`() = runTest {
        val rig = Rig(this)
        rig.prepare()
        rig.controller.run(false)
        assertEquals(0, rig.session.grants)
        rig.controller.run(true)
        advanceTimeBy(3_001)
        runCurrent()
        val state = rig.controller.state.value as OnePhotoImportState.Finished
        assertEquals("actual-original.jpg", rig.controller.filename.value)
        assertEquals("actual-original.jpg", state.photo.file.name)
        assertNull(state.cleanupWarning)
        assertEquals(1, rig.fetches)
        assertTrue(rig.store.used)
        assertEquals(expectedFrames, rig.session.writes.map { hex(it.frame()) })
        rig.controller.run(true)
        rig.controller.checkAlbum()
        runCurrent()
        assertEquals(1, rig.fetches)
    }

    @Test fun `listing mismatch fetches nothing completes cleanup and spends permit`() = runTest {
        for (listing in listOf(emptyList(), listOf("one.jpg", "two.jpg"), listOf("one.jpg", "video.mp4"), listOf("one.jpeg"), listOf("../one.jpg"))) {
            val rig = Rig(this)
            rig.listing = listing
            rig.prepare()
            rig.controller.run(true)
            advanceTimeBy(3_001)
            runCurrent()
            assertEquals(0, rig.fetches)
            assertTrue(rig.store.used)
            val terminal = rig.controller.state.value as OnePhotoImportState.ListingMismatch
            assertNull(terminal.cleanupWarning)
            assertEquals(expectedFrames, rig.session.writes.map { hex(it.frame()) })
        }
    }

    @Test fun `cancel every stage joins ordered cleanup and never retries`() = runTest {
        for (stage in ImportStage.entries) {
            val rig = Rig(this)
            rig.pauseAt = stage
            rig.prepare()
            rig.controller.run(true)
            runCurrent()
            assertEquals(stage, rig.controller.progress.value)
            val stopping = launch { rig.controller.cancelAndJoin() }
            runCurrent()
            assertTrue(rig.controller.busy.value)
            assertFalse(stopping.isCompleted)
            if (stage == ImportStage.Cleanup) rig.gate.complete(Unit)
            advanceTimeBy(3_001)
            runCurrent()
            stopping.join()
            assertFalse(rig.controller.busy.value)
            assertFalse(rig.controller.cancelling.value)
            assertTrue(rig.store.used)
            assertEquals(stage.name, expectedFrames, rig.session.writes.map { hex(it.frame()) })
            if (stage == ImportStage.Cleanup) assertTrue(rig.controller.state.value is OnePhotoImportState.Finished)
            else assertTrue("$stage ${rig.controller.state.value}", rig.controller.state.value is OnePhotoImportState.Canceled)
            assertTrue(rig.session.resetAt!! >= rig.session.exitReplyAt!! + 3_000)
            val fetches = rig.fetches
            rig.controller.run(true)
            runCurrent()
            assertEquals(fetches, rig.fetches)
        }
    }

    @Test fun `device change mid transfer cancels joins and keeps permit spent`() = runTest {
        val rig = Rig(this)
        rig.pauseAt = ImportStage.Listing
        rig.prepare()
        rig.controller.run(true)
        runCurrent()
        rig.key.value = "other:2"
        runCurrent()
        advanceTimeBy(3_001)
        runCurrent()
        assertTrue(rig.controller.state.value is OnePhotoImportState.Canceled)
        assertEquals(0, rig.fetches)
        assertTrue(rig.store.used)
        assertEquals(expectedFrames, rig.session.writes.map { hex(it.frame()) })
    }

    @Test fun `unverified file never reports saved while verified file survives cleanup failure`() = runTest {
        val unverified = Rig(this)
        unverified.verify = false
        unverified.prepare()
        unverified.controller.run(true)
        advanceTimeBy(3_001)
        runCurrent()
        assertTrue(unverified.controller.state.value is OnePhotoImportState.Failed)

        val saved = Rig(this)
        saved.session.answerExit = false
        saved.prepare()
        saved.controller.run(true)
        advanceTimeBy(5_001)
        runCurrent()
        val terminal = saved.controller.state.value as OnePhotoImportState.Finished
        assertNotNull(terminal.cleanupWarning)
        assertEquals(expectedFrames.take(3), saved.session.writes.map { hex(it.frame()) })
    }

    @Test fun `canceled run retains a cleanup warning when exit has no reply`() = runTest {
        val rig = Rig(this)
        rig.pauseAt = ImportStage.Receiving
        rig.session.answerExit = false
        rig.prepare()
        rig.controller.run(true)
        runCurrent()
        val cancel = launch { rig.controller.cancelAndJoin() }
        advanceTimeBy(5_001)
        runCurrent()
        cancel.join()
        assertNotNull((rig.controller.state.value as OnePhotoImportState.Canceled).cleanupWarning)
        assertEquals(expectedFrames.take(3), rig.session.writes.map { hex(it.frame()) })
    }

    private inner class Rig(val scope: TestScope, val store: MemoryDeletionResultStore = MemoryDeletionResultStore()) {
        val key = MutableStateFlow<String?>("glasses:1")
        val session = ImportSession { scope.testScheduler.currentTime }
        var now = 0L
        var pauseAt: ImportStage? = null
        var verify = true
        var saveBeforeVerificationHold = false
        var listing = listOf("actual-original.jpg")
        var fetches = 0
        var fetchFails = false
        var holdTimeoutEvidence = false
        var timeoutEvidenceHeld = false
        val notes = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        lateinit var controller: OnePhotoImportController
        init {
            controller = OnePhotoImportController(scope.backgroundScope, session::openTransfer, store, session, key, clock = { now }) { capability ->
                val revision = controller.decision.value.revision
                OnePhotoImport(session, capability,
                    enterTransfer = {
                        check(session.send(Cy01CommandFactory.transferModeEnterCommand(), capability) == SendResult.Sent)
                        check(session.send(Cy01CommandFactory.transferHeartbeatCommand(), capability) == SendResult.Sent)
                        if (pauseAt == ImportStage.Entering) gate.await()
                        Result.success(TransferSession("192.168.49.221"))
                    },
                    listRemote = { flow {
                        if (pauseAt == ImportStage.Listing) gate.await()
                        listing.forEach { emit(RemoteMediaItem(it, null)) }
                    } },
                    fetch = { _, item ->
                        fetches++
                        if (pauseAt == ImportStage.Receiving) gate.await()
                        if (fetchFails) Result.failure(IllegalStateException("Fetch failed")) else Result.success(URI("file:/private/${item.filename}"))
                    },
                    inspectSaved = { photo ->
                        if (verify && saveBeforeVerificationHold) controller.savedPhoto = PhotoDetails(File(photo.uri), 1920, 1080, 123, "verified-sha")
                        if (pauseAt == ImportStage.SavingAndVerifying) gate.await()
                        if (verify) controller.savedPhoto = PhotoDetails(File(photo.uri), 1920, 1080, 123, "verified-sha")
                        verify
                    },
                    release = {}, finishTransfer = { emptyList() },
                    record = { line ->
                        notes += line
                        if (pauseAt == ImportStage.Cleanup && line.startsWith("pre-exit evidence")) gate.await()
                        if (holdTimeoutEvidence && session.writeCallbackTimedOut && !timeoutEvidenceHeld &&
                            (line.startsWith("recovery intent:") || line.startsWith("02 01 09 (exit):") || line.startsWith("02 01 0F (P2P reset):"))) {
                            timeoutEvidenceHeld = true
                            gate.await()
                        }
                        true
                    },
                    preflight = { controller.validateDecision(revision) }, observe = controller::observe,
                )
            }
        }
        fun prepare() {
            controller.checkAlbum()
            scope.runCurrent()
            controller.acknowledge(true)
        }
    }

    private class ImportSession(private val now: () -> Long) : Cy01Session {
        private var transferTimedOut = false
        override var writeCallbackTimedOut = false
            set(value) {
                field = value
                if (value && grants > 0) transferTimedOut = true
            }
        override fun transferWriteCallbackTimedOut(capability: Cy01TransferCapability) = transferTimedOut
        override val state = MutableStateFlow<Cy01ConnectionState>(Cy01ConnectionState.Ready(517, 0))
        override val telemetry = MutableStateFlow(Cy01Telemetry(photos = 1, videos = 0, recordings = 0))
        override val events = MutableSharedFlow<Cy01DomainEvent>(extraBufferCapacity = 64)
        override val opus: Flow<OpusFrame> = emptyFlow()
        override val thumbnailFrames: Flow<Cy01Frame> = emptyFlow()
        var answer: Result<Cy01DomainEvent.MediaCounts> = Result.success(Cy01DomainEvent.MediaCounts(1, 0, 0, 1))
        var beforeCounts: suspend () -> Unit = {}
        var answerExit = true
        var timeoutCommand: Cy01Command? = null
        var grants = 0
        val writes = mutableListOf<Cy01Command>()
        var exitReplyAt: Long? = null
        var resetAt: Long? = null
        override suspend fun freshMediaCounts(timeoutMs: Long): Result<Cy01DomainEvent.MediaCounts> {
            beforeCounts()
            answer.getOrNull()?.let { telemetry.value = Cy01Telemetry(photos = it.photos, videos = it.videos, recordings = it.recordings) }
            return answer
        }
        override fun openTransfer(ownerAction: String): Cy01TransferCapability? {
            grants++
            return if (grants == 1) Cy01TransferCapability(ownerAction) else null
        }
        override suspend fun send(command: Cy01Command): SendResult = SendResult.Rejected("no transfer grant")
        override suspend fun send(command: Cy01Command, capability: Cy01TransferCapability): SendResult {
            check(capability.claim(command))
            if (transferTimedOut) return SendResult.Failed(DisconnectCause.LinkLoss)
            writes += command
            if (command == timeoutCommand) {
                writeCallbackTimedOut = true
                return SendResult.Failed(DisconnectCause.Timeout)
            }
            if (command == Cy01CommandFactory.transferModeExitCommand() && answerExit) {
                exitReplyAt = now()
                events.emit(Cy01DomainEvent.Unknown(0x41, byteArrayOf(2, 1, 9, -1, 4)))
            }
            if (command == Cy01CommandFactory.transferP2pResetCommand()) resetAt = now()
            return SendResult.Sent
        }
        suspend fun emit(count: Cy01DomainEvent.MediaCounts) {
            telemetry.value = Cy01Telemetry(photos = count.photos, videos = count.videos, recordings = count.recordings)
            events.emit(count)
        }
    }

    companion object {
        private const val TERMINAL_TRACE = "GATT callback timeout: connection writes barred; cleanup incomplete; power-cycle required"
        val expectedFrames = listOf("BC 41 04 00 93 5C 02 01 04 01", "BC 45 02 00 C2 B0 04 01", "BC 41 03 00 11 96 02 01 09", "BC 41 03 00 91 94 02 01 0F")
        fun hex(bytes: ByteArray) = bytes.joinToString(" ") { "%02X".format(it.toInt() and 255) }
    }
}

private class MemoryDeletionResultStore(private var result: DeletionTriggerResult? = DeletionTriggerResult.ExitClearsAlbum) : DeletionResultStore {
    var used = false
    var commitAllowed = true
    override fun read() = result
    override fun save(result: DeletionTriggerResult?): Boolean { this.result = result; used = false; return true }
    override fun claimProbeRun() = error("not an import operation")
    override fun consumeImportPermit(): DeletionTriggerResult? = if (used || !commitAllowed) null else result.also { used = true }
    override fun importPermitStatus() = if (used) ImportPermitStatus.Spent else when (result) {
        DeletionTriggerResult.ExitClearsAlbum, DeletionTriggerResult.ResetClearsAlbum, DeletionTriggerResult.SurvivesBoth -> ImportPermitStatus.Available
        else -> ImportPermitStatus.Unknown
    }
}
