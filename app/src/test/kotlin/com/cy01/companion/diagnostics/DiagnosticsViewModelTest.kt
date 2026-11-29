package com.cy01.companion.diagnostics

import com.cy01.companion.fake.FakeCy01Session
import com.cy01.companion.trace.SessionNotes
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.media.P2pDiagnosticOutcome
import com.cy01.link.media.P2pDiagnosticPhase
import com.cy01.link.media.P2pDiagnosticProgress
import com.cy01.link.media.P2pDiagnosticReport
import com.cy01.link.media.P2pNetworkCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Asserts on the ViewModel's mapping and orchestration only: rendering is the
 * screen's business, and it is covered by previews.
 *
 * The event flow has `replay = 0` by design, so — exactly as in the hub's
 * ViewModel tests — the collector must be running before anything is emitted,
 * or the emission is silently dropped. `StandardTestDispatcher` does not
 * start the ViewModel's `init` collector until the scheduler runs, hence the
 * `advanceUntilIdle` before the first emit in every test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `session events join the trace newest first`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val notes = FakeSessionNotes()
        val viewModel = DiagnosticsViewModel(
            session = session,
            notes = notes,
            p2pCheck = FakeP2pCheck(),
            clock = { testScheduler.currentTime },
        )
        dispatcher.scheduler.advanceUntilIdle()

        session.emitEvent(Cy01DomainEvent.MicrophoneStarted)
        dispatcher.scheduler.advanceUntilIdle()
        session.emitEvent(Cy01DomainEvent.MicrophoneStopped)
        dispatcher.scheduler.advanceUntilIdle()

        val trace = viewModel.uiState.value.trace
        assertEquals(2, trace.size)
        val stoppedFirst = trace[0] as TraceEntry.Event
        val startedSecond = trace[1] as TraceEntry.Event
        assertEquals(Cy01DomainEvent.MicrophoneStopped, stoppedFirst.event)
        assertEquals(Cy01DomainEvent.MicrophoneStarted, startedSecond.event)
        assertTrue(
            "timestamps are what make a trace a trace",
            stoppedFirst.atEpochMs >= startedSecond.atEpochMs,
        )
    }

    @Test
    fun `addNote records through SessionNotes and joins the trace`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val notes = FakeSessionNotes()
        val viewModel = DiagnosticsViewModel(
            session = session,
            notes = notes,
            p2pCheck = FakeP2pCheck(),
            clock = { testScheduler.currentTime },
        )
        dispatcher.scheduler.advanceUntilIdle()

        viewModel.updateNoteDraft("wearing the glasses now")
        dispatcher.scheduler.advanceUntilIdle()
        viewModel.addNote()
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("wearing the glasses now"), notes.recorded)
        val state = viewModel.uiState.value
        assertEquals("", state.noteDraft)
        assertNull(state.noteFailure)
        val noteEntry = state.trace.single() as TraceEntry.Note
        assertEquals("wearing the glasses now", noteEntry.text)
    }

    @Test
    fun `a failed note keeps the draft and surfaces the reason`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val notes = FakeSessionNotes(failure = java.io.IOException("disk full"))
        val viewModel = DiagnosticsViewModel(
            session = session,
            notes = notes,
            p2pCheck = FakeP2pCheck(),
            clock = { testScheduler.currentTime },
        )
        dispatcher.scheduler.advanceUntilIdle()

        viewModel.updateNoteDraft("this note will not land")
        viewModel.addNote()
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(
            "the draft survives a failed save so the operator can retry",
            "this note will not land",
            state.noteDraft,
        )
        assertEquals("disk full", state.noteFailure)
        assertTrue("nothing joined the trace", state.trace.isEmpty())
    }

    @Test
    fun `a blank note is never recorded`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val notes = FakeSessionNotes()
        val viewModel = DiagnosticsViewModel(
            session = session,
            notes = notes,
            p2pCheck = FakeP2pCheck(),
            clock = { testScheduler.currentTime },
        )
        dispatcher.scheduler.advanceUntilIdle()

        viewModel.updateNoteDraft("   ")
        viewModel.addNote()
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(notes.recorded.isEmpty())
        assertTrue(viewModel.uiState.value.trace.isEmpty())
    }

    @Test
    fun `the trace is capped keeping the newest entries`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val notes = FakeSessionNotes()
        val viewModel = DiagnosticsViewModel(
            session = session,
            notes = notes,
            p2pCheck = FakeP2pCheck(),
            clock = { testScheduler.currentTime },
            maxTraceLines = 2,
        )
        dispatcher.scheduler.advanceUntilIdle()

        repeat(3) { index ->
            session.emitEvent(Cy01DomainEvent.BatteryReport(percent = index, charging = false))
            dispatcher.scheduler.advanceUntilIdle()
        }

        val trace = viewModel.uiState.value.trace
        assertEquals(2, trace.size)
        val newest = trace[0] as TraceEntry.Event
        assertEquals(2, (newest.event as Cy01DomainEvent.BatteryReport).percent)
    }

    @Test
    fun `notes interleave with events in the trace`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val notes = FakeSessionNotes()
        val viewModel = DiagnosticsViewModel(
            session = session,
            notes = notes,
            p2pCheck = FakeP2pCheck(),
            clock = { testScheduler.currentTime },
        )
        dispatcher.scheduler.advanceUntilIdle()

        session.emitEvent(Cy01DomainEvent.MicrophoneStarted)
        dispatcher.scheduler.advanceUntilIdle()
        viewModel.updateNoteDraft("wearing the glasses now")
        viewModel.addNote()
        dispatcher.scheduler.advanceUntilIdle()
        session.emitEvent(Cy01DomainEvent.MicrophoneStopped)
        dispatcher.scheduler.advanceUntilIdle()

        // Newest first: the stop event, then the note taken between the two
        // events, then the start event. The whole point of notes is their
        // position in the timeline around them.
        val trace = viewModel.uiState.value.trace
        assertEquals(3, trace.size)
        val stopped = trace[0] as TraceEntry.Event
        val note = trace[1] as TraceEntry.Note
        val started = trace[2] as TraceEntry.Event
        assertEquals(Cy01DomainEvent.MicrophoneStopped, stopped.event)
        assertEquals("wearing the glasses now", note.text)
        assertEquals(Cy01DomainEvent.MicrophoneStarted, started.event)
    }

    @Test
    fun `the p2p check progresses to a report and joins the trace`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val notes = FakeSessionNotes()
        val p2pCheck = FakeP2pCheck()
        val viewModel = DiagnosticsViewModel(
            session = session,
            notes = notes,
            p2pCheck = p2pCheck,
            clock = { testScheduler.currentTime },
        )
        dispatcher.scheduler.advanceUntilIdle()

        viewModel.startP2pCheck()
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value.p2pCheck
        assertFalse(state.running)
        assertEquals(P2pDiagnosticOutcome.NETWORK_AVAILABLE, state.report?.outcome)
        assertNull(state.failure)
        assertEquals(1, p2pCheck.runCount)
        val note = viewModel.uiState.value.trace.single() as TraceEntry.Note
        assertTrue(note.text.startsWith("P2P check: NETWORK_AVAILABLE"))
    }

    @Test
    fun `a second start while the check is running is ignored`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val notes = FakeSessionNotes()
        val p2pCheck = FakeP2pCheck(suspendUntilReleased = true)
        val viewModel = DiagnosticsViewModel(
            session = session,
            notes = notes,
            p2pCheck = p2pCheck,
            clock = { testScheduler.currentTime },
        )
        dispatcher.scheduler.advanceUntilIdle()

        viewModel.startP2pCheck()
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue("the run must be visible while it holds the group",
            viewModel.uiState.value.p2pCheck.running)

        viewModel.startP2pCheck()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("one group at a time", 1, p2pCheck.runCount)

        viewModel.releaseP2pDwell()
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(p2pCheck.releaseDwellCalled)
        assertFalse(viewModel.uiState.value.p2pCheck.running)
        assertEquals(1, p2pCheck.runCount)
    }

    @Test
    fun `a trace note failure leaves the p2p report intact`() = runTest(dispatcher) {
        val session = FakeCy01Session()
        val notes = FakeSessionNotes(failure = java.io.IOException("no BLE connection"))
        val p2pCheck = FakeP2pCheck()
        val viewModel = DiagnosticsViewModel(
            session = session,
            notes = notes,
            p2pCheck = p2pCheck,
            clock = { testScheduler.currentTime },
        )
        dispatcher.scheduler.advanceUntilIdle()

        viewModel.startP2pCheck()
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value.p2pCheck
        assertEquals(P2pDiagnosticOutcome.NETWORK_AVAILABLE, state.report?.outcome)
        assertEquals("no BLE connection", state.traceNoteFailure)
        assertTrue("the failed note must not join the trace", viewModel.uiState.value.trace.isEmpty())
    }

    /** Scripted [P2pNetworkCheck] so the ViewModel tests touch no P2P framework. */
    private class FakeP2pCheck(
        private val report: P2pDiagnosticReport = P2pDiagnosticReport(
            outcome = P2pDiagnosticOutcome.NETWORK_AVAILABLE,
            interfaceName = "p2p-wlan0-0",
            groupRemoved = true,
        ),
        private val suspendUntilReleased: Boolean = false,
    ) : P2pNetworkCheck {
        var runCount = 0
        var releaseDwellCalled = false
        private val gate = CompletableDeferred<Unit>()

        override suspend fun run(
            onProgress: (P2pDiagnosticProgress) -> Unit,
        ): P2pDiagnosticReport {
            runCount++
            onProgress(P2pDiagnosticProgress(
                phase = P2pDiagnosticPhase.HOLDING_FOR_ADB,
                remainingMs = 30_000,
            ))
            if (suspendUntilReleased) gate.await()
            return report
        }

        override fun releaseDwell() {
            releaseDwellCalled = true
            gate.complete(Unit)
        }
    }

    /** In-memory [SessionNotes] so the ViewModel tests need no filesystem. */
    private class FakeSessionNotes(val failure: Throwable? = null) : SessionNotes {
        val recorded = mutableListOf<String>()

        override suspend fun addNote(text: String): Result<Unit> {
            failure?.let { return Result.failure(it) }
            recorded.add(text)
            return Result.success(Unit)
        }
    }
}
