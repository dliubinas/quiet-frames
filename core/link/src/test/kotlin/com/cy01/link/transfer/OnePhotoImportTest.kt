package com.cy01.link.transfer

import com.cy01.link.Cy01DomainEvent
import com.cy01.link.DisconnectCause
import com.cy01.link.RemoteMediaItem
import com.cy01.link.SendResult
import com.cy01.link.TransferSession
import com.cy01.protocol.Cy01CommandFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class OnePhotoImportTest {
    private val exit = Cy01CommandFactory.transferModeExitCommand()
    private val reset = Cy01CommandFactory.transferP2pResetCommand()

    @Test fun `executor without a fresh single photo guard makes zero transfer writes`() = runTest {
        val session = FakeTransferSession(readOnlyAllowed = true)
        val capability = session.openTransfer("owner confirmed import")!!
        val importer = OnePhotoImport(session, capability,
            enterTransfer = { error("must not enter") }, listRemote = { error("must not list") },
            fetch = { _, _ -> error("must not fetch") }, release = {},
            finishTransfer = { error("must not clean an unstarted transfer") }, record = { true })
        assertTrue(importer.run().isFailure)
        assertTrue(session.attempted.isEmpty())
    }

    @Test fun `failed evidence followed by successful notes uses recovery exit and fails import`() = runTest {
        val session = FakeTransferSession(readOnlyAllowed = true)
        val capability = session.openTransfer("owner confirmed import")!!
        val timeline = mutableListOf<String>()
        session.onSend = { timeline += "send:${it.name()}"; replyToExit(session, it) }
        val importer = OnePhotoImport(session, capability,
            enterTransfer = {
                session.send(Cy01CommandFactory.transferModeEnterCommand(), capability)
                session.send(Cy01CommandFactory.transferHeartbeatCommand(), capability)
                Result.success(TransferSession("192.168.49.221"))
            },
            listRemote = { listOf(RemoteMediaItem("20260925.jpg", null)).asFlow() },
            fetch = { _, _ -> Result.success(URI("file:/private/20260925.jpg")) },
            release = {}, finishTransfer = { emptyList() },
            preflight = { Result.success(Unit) },
            record = { line -> timeline += "note:$line"; !line.startsWith("media.config listed:") },
        )
        assertTrue(importer.run().isFailure)
        assertFalse(timeline.any { it.contains("note:pre-exit evidence flushed") })
        val recovery = timeline.indexOfFirst { it.contains("note:recovery intent: send 02 01 09") }
        val exitWrite = timeline.indexOfFirst { it == "send:${exit.name()}" }
        assertTrue("$timeline", recovery >= 0 && recovery < exitWrite)
    }

    @Test fun `an unsaved cleanup intent never reaches the glasses`() = runTest {
        for ((blocked, forbidden) in listOf(
            "intent: send 02 01 09" to exit,
            "intent: send 02 01 0F" to reset,
        )) {
            val session = FakeTransferSession(readOnlyAllowed = true)
            val capability = session.openTransfer("owner confirmed import")!!
            // The exit is answered, so only the unsaved intent can hold the reset back.
            session.onSend = { replyToExit(session, it) }
            val importer = OnePhotoImport(session, capability,
                enterTransfer = {
                    session.send(Cy01CommandFactory.transferModeEnterCommand(), capability)
                    session.send(Cy01CommandFactory.transferHeartbeatCommand(), capability)
                    Result.success(TransferSession("192.168.49.221"))
                },
                listRemote = { listOf(RemoteMediaItem("20260925.jpg", null)).asFlow() },
                fetch = { _, _ -> Result.success(URI("file:/private/20260925.jpg")) },
                release = {}, finishTransfer = { emptyList() },
                preflight = { Result.success(Unit) },
            record = { !it.startsWith(blocked) },
            )
            assertTrue(importer.run().isFailure)
            assertFalse("$blocked must gate its write", session.attempted.contains(forbidden))
        }
    }

    @Test fun `fetches exactly the sole jpg then exits and resets after evidence flush`() = runTest {
        val session = FakeTransferSession(readOnlyAllowed = true)
        val capability = session.openTransfer("owner confirmed import")!!
        val timeline = mutableListOf<String>()
        val fetched = mutableListOf<String>()
        session.onSend = { timeline += "send:${it.name()}"; replyToExit(session, it) }
        val importer = OnePhotoImport(
            session, capability,
            enterTransfer = {
                session.send(Cy01CommandFactory.transferModeEnterCommand(), capability)
                session.send(Cy01CommandFactory.transferHeartbeatCommand(), capability)
                Result.success(TransferSession("192.168.49.221"))
            },
            listRemote = { listOf("20260925.jpg").map { RemoteMediaItem(it, null) }.asFlow() },
            fetch = { _, item -> fetched += item.filename; Result.success(URI("file:/private/${item.filename}")) },
            release = {}, finishTransfer = { emptyList() },
            preflight = { Result.success(Unit) },
            record = { timeline += "note:$it"; true },
        )
        val result = importer.run().getOrThrow()
        assertEquals("20260925.jpg", result.filename)
        assertEquals(listOf("20260925.jpg"), fetched)
        val flush = timeline.indexOfFirst { it.contains("note:pre-exit evidence flushed") }
        val exitWrite = timeline.indexOfFirst { it == "send:${exit.name()}" }
        assertTrue("$timeline", flush >= 0 && flush < exitWrite)
        assertEquals(listOf(
            Cy01CommandFactory.transferModeEnterCommand(), Cy01CommandFactory.transferHeartbeatCommand(),
            exit, reset,
        ), session.sent)
        assertEquals(listOf("BC 41 04 00 93 5C 02 01 04 01", "BC 45 02 00 C2 B0 04 01",
            "BC 41 03 00 11 96 02 01 09", "BC 41 03 00 91 94 02 01 0F"),
            session.sent.map { hex(it.frame()) })
        assertTrue(importer.run().isFailure)
        assertEquals(1, fetched.size)
    }

    /**
     * In a live import on one unit, a reset sent 1 ms after exit and before its reply got
     * `FF 04`; earlier live traffic showed `FF FF` after a larger gap. This offline test
     * verifies that the reset waits for the exit's `0x41` reply and the settle time.
     */
    @Test fun `the reset is sent only after the exit reply and the settle pause`() = runTest {
        val replyAfterMs = 1_200L
        val session = FakeTransferSession(readOnlyAllowed = true)
        val capability = session.openTransfer("owner confirmed import")!!
        val timeline = mutableListOf<String>()
        var replyAt: Long? = null
        var resetAt: Long? = null
        session.onSend = { command ->
            timeline += "send:${command.name()}"
            if (command == reset) resetAt = testScheduler.currentTime
            if (command == exit) backgroundScope.launch {
                delay(replyAfterMs)
                replyAt = testScheduler.currentTime
                timeline += "reply"
                session.emitRaw(0x41, payload("02 01 09 FF 04"))
            }
        }

        val result = importer(session, capability, timeline).run()

        assertTrue("$timeline", result.isSuccess)
        val replyTime = checkNotNull(replyAt) { "the fake never sent the exit reply: $timeline" }
        val resetTime = checkNotNull(resetAt) { "the reset was never sent: $timeline" }
        assertTrue("reset sent before the exit reply: $timeline", timeline.indexOf("reply") < timeline.indexOf("send:${reset.name()}"))
        assertTrue(
            "reset at $resetTime ms, before reply ($replyTime ms) + settle (${OnePhotoImport.SETTLE_MS} ms)",
            resetTime >= replyTime + OnePhotoImport.SETTLE_MS,
        )
        assertTrue("$timeline", timeline.contains("note:02 01 09 reply: 02 01 09 FF 04"))
        assertTrue("$timeline", timeline.contains("note:settled ${OnePhotoImport.SETTLE_MS} ms"))
        assertEquals(1, session.attempted.count { it == reset })
    }

    @Test fun `without an exit reply the reset is withheld and the import fails`() = runTest {
        val session = FakeTransferSession(readOnlyAllowed = true)
        val capability = session.openTransfer("owner confirmed import")!!
        val timeline = mutableListOf<String>()
        session.onSend = { timeline += "send:${it.name()}" }

        val result = importer(session, capability, timeline).run()

        assertTrue("$timeline", result.isFailure)
        assertTrue("the exit must still be sent: $timeline", session.sent.contains(exit))
        assertFalse("the reset must not be written without an exit reply", session.attempted.contains(reset))
        assertTrue("$timeline", timeline.contains("note:02 01 09 reply: none within ${OnePhotoImport.EXIT_REPLY_TIMEOUT_MS} ms"))
        assertTrue("$timeline", timeline.any { it.startsWith("note:reset withheld:") })
        assertEquals("the wait is bounded by the timeout", OnePhotoImport.EXIT_REPLY_TIMEOUT_MS, testScheduler.currentTime)
        assertTrue("$timeline", timeline.last().startsWith("note:P2P join ended"))
    }

    /** Only a `0x41` echoing `02 01 09` counts; the status bytes are not matched. */
    @Test fun `other frames are not taken for the exit reply`() = runTest {
        val session = FakeTransferSession(readOnlyAllowed = true)
        val capability = session.openTransfer("owner confirmed import")!!
        val timeline = mutableListOf<String>()
        session.onSend = { command ->
            if (command == exit) {
                session.emitRaw(0x41, payload("02 01 0F FF 04"))
                session.emitRaw(0x73, payload("02 01 09 FF 04"))
                session.emitRaw(0x41, payload("02 01"))
                session.emit(Cy01DomainEvent.MediaCounts(1, 0, 0, 0))
            }
        }

        assertTrue(importer(session, capability, timeline).run().isFailure)
        assertFalse(session.attempted.contains(reset))

        val other = FakeTransferSession(readOnlyAllowed = true)
        val otherCapability = other.openTransfer("owner confirmed import")!!
        other.onSend = { if (it == exit) other.emitRaw(0x41, payload("02 01 09 FF FF")) }
        assertTrue(importer(other, otherCapability, mutableListOf()).run().isSuccess)
        assertTrue(other.sent.contains(reset))
    }

    @Test fun `when the exit is not sent the reset is never written`() = runTest {
        for (exitResult in listOf(SendResult.Rejected("refused"), SendResult.Failed(DisconnectCause.RemoteDisconnect))) {
            val session = FakeTransferSession(readOnlyAllowed = true)
            val capability = session.openTransfer("owner confirmed import")!!
            session.capabilityResult = { if (it == exit) exitResult else SendResult.Sent }
            val timeline = mutableListOf<String>()

            assertTrue(importer(session, capability, timeline).run().isFailure)
            assertTrue(session.attempted.contains(exit))
            assertFalse("$exitResult: $timeline", session.attempted.contains(reset))
            assertTrue("$timeline", timeline.any { it.startsWith("note:reset withheld: Exit was not sent") })
        }
        // An exit held back by its unsaved intent withholds the reset too.
        val session = FakeTransferSession(readOnlyAllowed = true)
        val capability = session.openTransfer("owner confirmed import")!!
        val timeline = mutableListOf<String>()
        assertTrue(importer(session, capability, timeline) { !it.startsWith("intent: send 02 01 09") }.run().isFailure)
        assertFalse(session.attempted.contains(exit))
        assertFalse(session.attempted.contains(reset))
        assertTrue("$timeline", timeline.contains("note:reset withheld: the exit was not sent"))
    }

    /** The event flow has no replay: a reply emitted inside `send` is lost unless listened for first. */
    @Test fun `a reply emitted during the exit write is still observed`() = runTest {
        val session = FakeTransferSession(readOnlyAllowed = true)
        val capability = session.openTransfer("owner confirmed import")!!
        val timeline = mutableListOf<String>()
        session.onSend = { if (it == exit) session.emitRaw(0x41, payload("02 01 09 FF 04")) }

        assertTrue("$timeline", importer(session, capability, timeline).run().isSuccess)
        assertTrue("$timeline", timeline.contains("note:02 01 09 reply: 02 01 09 FF 04"))
        assertEquals(listOf(exit, reset), session.sent.filter { it == exit || it == reset })
    }

    private fun importer(
        session: FakeTransferSession,
        capability: com.cy01.link.Cy01TransferCapability,
        timeline: MutableList<String>,
        saved: (String) -> Boolean = { true },
    ) = OnePhotoImport(
        session, capability,
        enterTransfer = {
            session.send(Cy01CommandFactory.transferModeEnterCommand(), capability)
            session.send(Cy01CommandFactory.transferHeartbeatCommand(), capability)
            Result.success(TransferSession("192.168.49.221"))
        },
        listRemote = { listOf(RemoteMediaItem("20260925.jpg", null)).asFlow() },
        fetch = { _, item -> Result.success(URI("file:/private/${item.filename}")) },
        release = {}, finishTransfer = { emptyList() },
        preflight = { Result.success(Unit) },
            record = { timeline += "note:$it"; saved(it) },
    )

    /** Answers the exit at once, the way this unit has (`02 01 09 FF 04`). */
    private suspend fun replyToExit(session: FakeTransferSession, command: com.cy01.protocol.Cy01Command) {
        if (command == exit) session.emitRaw(0x41, payload("02 01 09 FF 04"))
    }

    private fun payload(hex: String): ByteArray =
        hex.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    private fun hex(bytes: ByteArray) = bytes.joinToString(" ") { "%02X".format(it.toInt() and 255) }
}
