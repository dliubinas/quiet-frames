package com.cy01.link.transfer

import com.cy01.link.Cy01DomainEvent
import com.cy01.link.DisconnectCause
import com.cy01.link.RemoteMediaItem
import com.cy01.link.SendResult
import com.cy01.link.TransferSession
import com.cy01.protocol.Cy01CommandFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the album safety test and its cleanup rules offline. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletionTriggerProbeTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val query = Cy01CommandFactory.mediaCountsQueryCommand()
    private val enter = Cy01CommandFactory.transferModeEnterCommand()
    private val exit = Cy01CommandFactory.transferModeExitCommand()
    private val reset = Cy01CommandFactory.transferP2pResetCommand()

    /**
     * A scripted glasses: the counts it reports depend on which of exit and reset have gone
     * out. [timeline] interleaves the probe's records with the writes it makes.
     */
    private class Harness(
        val before: Triple<Int, Int, Int> = Triple(1, 0, 0),
        val afterList: Triple<Int, Int, Int> = Triple(1, 0, 0),
        val afterExit: Triple<Int, Int, Int> = Triple(1, 0, 0),
        val afterReset: Triple<Int, Int, Int> = Triple(1, 0, 0),
        val listing: List<String> = listOf("20260923_120000.jpg"),
    ) {
        val session = FakeTransferSession(readOnlyAllowed = true)
        val capability = session.openTransfer("deletion test")!!
        val timeline = mutableListOf<String>()
        var exitSent = false
        var resetSent = false
        var released = false
        var listed = false
        var respondAfterList = true
        var exitReply: suspend FakeTransferSession.() -> Unit = {
            emitRaw(0x41, byteArrayOf(0x02, 0x01, 0x09, -1, 0x04))
        }
        var finished = false
        var listingFailure: Exception? = null
        var enterSuspends = false

        /** Decides whether a note is saved; a test may fail or throw on a given line. */
        var saveNote: (String) -> Boolean = { true }

        init {
            session.onSend = { command ->
                timeline += "send:${command.name()}"
                when (command) {
                    Cy01CommandFactory.mediaCountsQueryCommand() -> {
                        if (!listed || exitSent || respondAfterList) {
                            val (p, v, r) = when {
                                resetSent -> afterReset
                                exitSent -> afterExit
                                listed -> afterList
                                else -> before
                            }
                            session.emit(Cy01DomainEvent.MediaCounts(p, v, r, reportType = 1))
                        }
                    }
                    Cy01CommandFactory.transferModeExitCommand() -> {
                        exitSent = true
                        session.exitReply()
                    }
                    Cy01CommandFactory.transferP2pResetCommand() -> resetSent = true
                    else -> Unit
                }
            }
        }

        fun probe(pause: suspend (Long) -> Unit = {}) = DeletionTriggerProbe(
            session = session,
            capability = capability,
            enterTransfer = {
                session.send(Cy01CommandFactory.transferModeEnterCommand(), capability)
                if (enterSuspends) awaitCancellation()
                Result.success(TransferSession("192.168.49.221", 80, "token"))
            },
            listRemote = {
                flow {
                    listingFailure?.let { throw it }
                    listing.forEach { emit(RemoteMediaItem(it, null)) }
                    listed = true
                }
            },
            release = { released = true },
            finishTransfer = {
                finished = true
                listOf("P2P connection and discovery cancelled")
            },
            record = { line ->
                timeline += "note:$line"
                saveNote(line)
            },
            countTimeoutMs = 50,
            pause = pause,
        )
    }

    @Test
    fun `a zero count first reported after exit is classified at the exit stage`() = runTest(dispatcher) {
        val harness = Harness(afterExit = Triple(0, 0, 0), afterReset = Triple(0, 0, 0))

        assertEquals(DeletionTriggerResult.ExitClearsAlbum, harness.probe().run())
        assertEquals(listOf(query, enter, query, exit, query, reset, query), harness.session.sent)
    }

    @Test
    fun `a photo gone immediately after listing is attributed to listing`() = runTest(dispatcher) {
        val harness = Harness(afterList = Triple(0, 0, 0), afterExit = Triple(0, 0, 0), afterReset = Triple(0, 0, 0))
        assertEquals(DeletionTriggerResult.ListingClearsAlbum, harness.probe().run())
        assertEquals(listOf(query, enter, query, exit, query, reset, query), harness.session.sent)
    }

    @Test
    fun `unreadable transfer mode count is explicit and cannot blame exit`() = runTest(dispatcher) {
        val harness = Harness(afterExit = Triple(0, 0, 0), afterReset = Triple(0, 0, 0)).apply {
            respondAfterList = false
        }
        val result = harness.probe().run()
        assertTrue(result is DeletionTriggerResult.Inconclusive)
        assertTrue(result.summary.contains("listing", ignoreCase = true))
    }

    @Test
    fun `listing evidence is saved before the exit is written`() = runTest(dispatcher) {
        val harness = Harness()
        harness.probe().run()
        val gate = harness.timeline.indexOfFirst { it.contains("note:pre-exit evidence flushed") }
        val exitWrite = harness.timeline.indexOfFirst { it == "send:${exit.name()}" }
        assertTrue("${harness.timeline}", gate >= 0 && gate < exitWrite)
    }

    @Test
    fun `an unflushed pre-exit record prevents the exit write`() = runTest(dispatcher) {
        val harness = Harness().apply { saveNote = { it != "pre-exit evidence flushed: listing and transfer-mode recount recorded" } }
        assertResetWithheld(harness, harness.probe().run())
        assertFalse(harness.session.attempted.contains(exit))
    }

    @Test
    fun `exit sent without a reply withholds reset at the bounded timeout`() = runTest(dispatcher) {
        val harness = Harness().apply { exitReply = {} }

        assertResetWithheld(harness, harness.probe().run())

        assertEquals(5_000L, testScheduler.currentTime)
        assertEquals(listOf(query, enter, query, exit), harness.session.sent)
        assertTrue(harness.timeline.contains("note:02 01 09 reply: none within 5000 ms"))
    }

    @Test
    fun `truncated wrong-command or wrong-echo replies withhold reset`() = runTest(dispatcher) {
        val harness = Harness().apply {
            exitReply = {
                emitRaw(0x41, byteArrayOf(0x02, 0x01))
                emitRaw(0x45, byteArrayOf(0x02, 0x01, 0x09))
                emitRaw(0x41, byteArrayOf(0x02, 0x01, 0x04))
            }
        }

        assertResetWithheld(harness, harness.probe().run())
        assertEquals(listOf(query, enter, query, exit), harness.session.sent)
    }

    @Test
    fun `an immediate reply is recorded then the probe settles and records the recount before reset`() = runTest(dispatcher) {
        val harness = Harness()
        val probe = harness.probe { interval ->
            harness.timeline += "settling at ${testScheduler.currentTime}"
            delay(interval)
            harness.timeline += "settled at ${testScheduler.currentTime}"
        }

        assertEquals(DeletionTriggerResult.SurvivesBoth, probe.run())
        val ordered = listOf(
            "send:${exit.name()}",
            "note:02 01 09 reply: 02 01 09 FF 04",
            "settled at 3000",
            "note:counts after exit: 1 photo(s), 0 video(s), 0 recording(s)",
            "send:${reset.name()}",
        )
        val positions = ordered.map(harness.timeline::indexOf)
        assertTrue(harness.timeline.toString(), positions.all { it >= 0 } && positions.zipWithNext().all { (a, b) -> a < b })
        assertEquals(listOf(query, enter, query, exit, query, reset, query), harness.session.sent)
        assertFalse(harness.capability.permits(exit))
        assertFalse(harness.capability.permits(reset))
        assertTrue(harness.capability.finished)
    }

    @Test
    fun `an unrecorded reply settle or post-exit count withholds reset`() = runTest(dispatcher) {
        for (prefix in listOf("02 01 09 reply:", "settled ", "counts after exit:", "intent: send media-count query (after exit)")) {
            val harness = Harness().apply { saveNote = { !it.startsWith(prefix) } }

            assertResetWithheld(harness, harness.probe().run())
        }
    }

    private fun assertResetWithheld(harness: Harness, result: DeletionTriggerResult) {
        assertTrue(result is DeletionTriggerResult.Inconclusive)
        assertTrue(result.summary, result.summary.contains("Wi-Fi Direct reset was withheld"))
        assertTrue(harness.timeline.toString(), harness.timeline.any { it.startsWith("note:reset withheld:") })
        assertFalse(harness.session.attempted.contains(reset))
        assertTrue(harness.finished)
    }

    @Test
    fun `earlier failed evidence makes later exit a recorded recovery and result inconclusive`() = runTest(dispatcher) {
        val harness = Harness().apply { saveNote = { it != "media.config listed 1 file(s): 20260923_120000.jpg" } }
        val result = harness.probe().run()
        assertTrue(result is DeletionTriggerResult.Inconclusive)
        assertFalse(harness.timeline.any { it.contains("note:pre-exit evidence flushed") })
        val recovery = harness.timeline.indexOfFirst { it.contains("note:recovery intent: send 02 01 09") }
        val exitWrite = harness.timeline.indexOfFirst { it == "send:${exit.name()}" }
        assertTrue("${harness.timeline}", recovery >= 0 && recovery < exitWrite)
    }

    @Test
    fun `a failed final decision note cannot return a conclusive probe result`() = runTest(dispatcher) {
        val harness = Harness().apply { saveNote = { it != DeletionTriggerResult.SurvivesBoth.summary } }
        assertTrue(harness.probe().run() is DeletionTriggerResult.Inconclusive)
    }

    @Test
    fun `a zero count first reported after the Wi-Fi Direct reset is classified at that stage`() = runTest(dispatcher) {
        val harness = Harness(afterExit = Triple(1, 0, 0), afterReset = Triple(0, 0, 0))

        assertEquals(DeletionTriggerResult.ResetClearsAlbum, harness.probe().run())
    }

    @Test
    fun `one photo reported at every stage passes the list-only probe`() = runTest(dispatcher) {
        val harness = Harness(afterExit = Triple(1, 0, 0), afterReset = Triple(1, 0, 0))

        assertEquals(DeletionTriggerResult.SurvivesBoth, harness.probe().run())
        assertTrue(harness.released)
        assertTrue(harness.finished)
    }

    @Test
    fun `an album that is not exactly one photo is not risked`() = runTest(dispatcher) {
        for (before in listOf(Triple(2, 0, 0), Triple(1, 1, 0), Triple(1, 0, 1), Triple(0, 0, 0))) {
            val harness = Harness(before = before)

            val result = harness.probe().run()

            assertTrue("$before must not run", result is DeletionTriggerResult.NotRun)
            assertEquals("only the read-only count query may be sent", listOf(query), harness.session.sent)
        }
    }

    /** Every write requires a recorded intent line, including count queries. */
    @Test
    fun `every write is preceded by an intent record`() = runTest(dispatcher) {
        val harness = Harness(afterExit = Triple(1, 0, 0), afterReset = Triple(0, 0, 0))

        harness.probe().run()

        val timeline = harness.timeline
        timeline.forEachIndexed { index, line ->
            if (line.startsWith("send:") && !line.contains("Enter Wi-Fi transfer")) {
                assertTrue("no intent before $line: $timeline", timeline[index - 1].startsWith("note:intent:"))
            }
        }
        val enterAt = timeline.indexOfFirst { it.contains("send:Enter Wi-Fi transfer") }
        assertTrue(timeline.subList(0, enterAt).any { it.startsWith("note:starting the transfer flow") })
    }

    /** A listing failure still releases the session, sends exit and reset, and ends the P2P join. */
    @Test
    fun `a listing failure still cleans up in order`() = runTest(dispatcher) {
        val harness = Harness().apply { listingFailure = IllegalStateException("HTTP 500") }

        val result = harness.probe().run()

        assertTrue(result is DeletionTriggerResult.Inconclusive)
        assertTrue(result.summary.contains("HTTP 500"))
        assertTrue(harness.released)
        assertTrue(harness.finished)
        assertEquals(listOf(query, enter, exit, query, reset, query), harness.session.sent)
    }

    @Test
    fun `a failed exit withholds reset even if the glasses reply`() = runTest(dispatcher) {
        val harness = Harness()
        harness.session.capabilityResult = { command ->
            if (command == Cy01CommandFactory.transferModeExitCommand()) SendResult.Failed(DisconnectCause.Timeout)
            else SendResult.Sent
        }

        val result = harness.probe().run()

        assertResetWithheld(harness, result)
        assertFalse(harness.session.sent.contains(exit))
    }

    /** Cancellation is rethrown after cleanup finishes. */
    @Test
    fun `cancellation cleans up and is rethrown`() = runTest(dispatcher) {
        val harness = Harness().apply { enterSuspends = true }
        var outcome: Throwable? = null

        val job = launch {
            try {
                harness.probe().run()
            } catch (cancellation: CancellationException) {
                outcome = cancellation
                throw cancellation
            }
        }
        job.cancel()
        job.join()

        assertTrue(outcome is CancellationException)
        assertTrue("the exit must still go out", harness.session.attempted.contains(exit))
        assertTrue("and the reset", harness.session.attempted.contains(reset))
        assertTrue(harness.finished)
    }

    /** Definitive results need all post-operation counts and a one-JPEG listing. */
    @Test
    fun `incomplete or inconsistent evidence is inconclusive`() = runTest(dispatcher) {
        val cases = listOf(
            Harness(afterExit = Triple(1, 1, 0)),
            Harness(afterExit = Triple(1, 0, 0), afterReset = Triple(0, 0, 1)),
            Harness(listing = listOf("a.jpg", "b.jpg")),
            Harness(listing = listOf("video.mp4")),
            Harness(listing = emptyList()),
        )
        for (harness in cases) {
            val result = harness.probe().run()
            assertTrue("expected inconclusive, got $result", result is DeletionTriggerResult.Inconclusive)
        }
    }

    /** Failure to save the opening note prevents all writes. */
    @Test
    fun `a failed opening note sends nothing`() = runTest(dispatcher) {
        // Only the opening note fails, so no later guard can mask a missing opening check.
        val harness = Harness().apply { saveNote = { line -> line != "deletion test starting" } }

        val result = harness.probe().run()

        assertTrue(result is DeletionTriggerResult.NotRun)
        assertTrue("nothing may reach the glasses", harness.session.attempted.isEmpty())
    }

    @Test
    fun `a thrown exit withholds reset and still finishes the P2P join`() = runTest(dispatcher) {
        val harness = Harness()
        harness.session.capabilityResult = { command ->
            if (command == Cy01CommandFactory.transferModeExitCommand()) throw IllegalStateException("GATT write threw")
            SendResult.Sent
        }

        val result = harness.probe().run()

        assertResetWithheld(harness, result)
        assertTrue(harness.timeline.contains("note:reset withheld: GATT write threw"))
    }

    @Test
    fun `a thrown exit intent note withholds exit and reset and still finishes cleanup`() = runTest(dispatcher) {
        val harness = Harness().apply {
            saveNote = { line -> if (line.contains("intent: send 02 01 09")) throw IllegalStateException("disk full") else true }
        }

        val result = harness.probe().run()

        assertResetWithheld(harness, result)
        assertFalse(harness.session.attempted.contains(exit))
    }

    /** A forward count query is sent only after its intent is saved. */
    @Test
    fun `a failed intent for the first count query sends nothing`() = runTest(dispatcher) {
        val harness = Harness().apply { saveNote = { line -> !line.contains("media-count query (before)") } }

        val result = harness.probe().run()

        assertTrue(result is DeletionTriggerResult.NotRun)
        assertTrue(harness.session.attempted.isEmpty())
    }

    /** An "exit clears" result requires reading zero counts after reset. */
    @Test
    fun `zero reported after exit requires a consistent recount after the Wi-Fi Direct reset`() = runTest(dispatcher) {
        val unreadable = Harness(afterExit = Triple(0, 0, 0)).apply {
            saveNote = { line -> !line.contains("media-count query (after reset)") }
        }
        assertTrue(unreadable.probe().run() is DeletionTriggerResult.Inconclusive)

        val odd = Harness(afterExit = Triple(0, 0, 0), afterReset = Triple(0, 1, 0))
        assertTrue(odd.probe().run() is DeletionTriggerResult.Inconclusive)
    }

    @Test
    fun `a transfer that does not start is inconclusive and still exits if entry went out`() = runTest(dispatcher) {
        val harness = Harness()
        val probe = DeletionTriggerProbe(
            session = harness.session,
            capability = harness.capability,
            enterTransfer = {
                harness.session.send(Cy01CommandFactory.transferModeEnterCommand(), harness.capability)
                Result.failure(IllegalStateException("rendezvous timed out"))
            },
            listRemote = { flowOf() },
            release = {},
            finishTransfer = { emptyList() },
            countTimeoutMs = 50,
            pause = {},
        )

        val result = probe.run()

        assertTrue(result is DeletionTriggerResult.Inconclusive)
        assertTrue(harness.session.attempted.contains(exit))
        assertTrue(harness.session.attempted.contains(reset))
        assertFalse("no binding was acquired, so none is released", harness.released)
    }
}
