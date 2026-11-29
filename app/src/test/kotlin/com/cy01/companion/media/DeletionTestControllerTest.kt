package com.cy01.companion.media

import com.cy01.companion.R
import com.cy01.companion.fake.FakeCy01Session
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.TransferSession
import com.cy01.link.transfer.DeletionTriggerProbe
import com.cy01.link.transfer.DeletionTriggerResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Covers confirmed test starts, result persistence and one capability per BLE session. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletionTestControllerTest {

    @Test
    fun `a new safety test clears an older permit and persists its result before display`() = runTest(StandardTestDispatcher()) {
        val saved = mutableListOf<DeletionTriggerResult?>()
        val store = object : DeletionResultStore {
            override fun read(): DeletionTriggerResult? = saved.lastOrNull()
            override fun save(result: DeletionTriggerResult?): Boolean { saved += result; return true }
            override fun claimProbeRun() = true
            override fun consumeImportPermit() = error("the probe never consumes the import permit")
        }
        val tester = DeletionTestController(this, ::openTransfer, store) { capability ->
            DeletionTriggerProbe(
                session = FakeCy01Session(), capability = capability,
                enterTransfer = { error("must stop before transfer") },
                listRemote = { emptyFlow() }, release = {}, finishTransfer = { emptyList() },
                countTimeoutMs = 10, pause = {},
            )
        }
        tester.run(true)
        advanceUntilIdle()
        assertEquals(null, saved.first())
        assertTrue(saved.last() is DeletionTriggerResult.NotRun)
        assertEquals(saved.last(), (tester.state.value as DeletionTestState.Finished).result)
    }

    private var requests = 0
    private var probesBuilt = 0
    private var issued = false

    /** Stands in for `session.openTransfer`: one capability, then null. */
    private fun openTransfer(ownerAction: String): Cy01TransferCapability? {
        requests++
        if (issued) return null
        issued = true
        return Cy01TransferCapability(ownerAction)
    }

    private fun controller(scope: CoroutineScope) =
        DeletionTestController(scope, ::openTransfer, object : DeletionResultStore {
            override fun read(): DeletionTriggerResult? = null
            override fun save(result: DeletionTriggerResult?) = true
            override fun claimProbeRun() = true
            override fun consumeImportPermit() = error("the probe never consumes the import permit")
        }) { capability ->
            probesBuilt++
            // A session that never answers the count query, so the probe stops before
            // anything mode-changing: the controller's rules are what is under test here.
            DeletionTriggerProbe(
                session = FakeCy01Session(),
                capability = capability,
                enterTransfer = { Result.success(TransferSession("192.168.49.221")) },
                listRemote = { emptyFlow() },
                release = {},
                finishTransfer = { emptyList() },
                countTimeoutMs = 10,
                pause = {},
            )
        }

    @Test
    fun `nothing happens until the owner confirms`() = runTest(StandardTestDispatcher()) {
        val tester = controller(this)

        tester.run(ownerConfirmedOneExpendablePhoto = false)
        advanceUntilIdle()

        assertEquals(DeletionTestState.Ready, tester.state.value)
        assertEquals("no capability may be requested without confirmation", 0, requests)
        assertEquals(0, probesBuilt)
    }

    @Test
    fun `a confirmed run requests the session's capability once`() = runTest(StandardTestDispatcher()) {
        val tester = controller(this)

        tester.run(ownerConfirmedOneExpendablePhoto = true)
        tester.run(ownerConfirmedOneExpendablePhoto = true)
        advanceUntilIdle()

        assertEquals(1, requests)
        assertEquals(1, probesBuilt)
        val finished = tester.state.value as DeletionTestState.Finished
        assertTrue(finished.result is DeletionTriggerResult.NotRun)
    }

    @Test
    fun `a capability already used in this process is reported, not retried`() = runTest(StandardTestDispatcher()) {
        issued = true
        val tester = controller(this)

        tester.run(ownerConfirmedOneExpendablePhoto = true)
        advanceUntilIdle()

        assertEquals(DeletionTestState.Refused(R.string.album_safety_test_transfer_unavailable), tester.state.value)
        assertEquals(0, probesBuilt)
    }
}
