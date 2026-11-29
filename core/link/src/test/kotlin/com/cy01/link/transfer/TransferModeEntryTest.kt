package com.cy01.link.transfer

import com.cy01.link.Cy01DomainEvent
import com.cy01.link.SendResult
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01FrameCodec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests transfer entry against a synthetic session and generated replies. */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferModeEntryTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val acceptedReply = payload("02 01 04 01 03 00 02 00 41 42 43 58 59")

    @Test
    fun `a complete reply with the observed marker enters transfer mode`() = runTest(dispatcher) {
        val session = FakeTransferSession()
        session.onSend = { session.emitRaw(0x41, acceptedReply) }

        val outcome = TransferModeEntry(session, session.openTransfer("entry test")!!).enter()

        assertTrue(outcome.entered)
        assertTrue(outcome is TransferModeEntryOutcome.Entered)
    }

    @Test
    fun `an unexpected marker leaves transfer entry unconfirmed`() = runTest(dispatcher) {
        val session = FakeTransferSession()
        val unknownReply = acceptedReply.copyOf().apply { this[3] = 2 }
        session.onSend = { session.emitRaw(0x41, unknownReply) }

        val outcome = TransferModeEntry(session, session.openTransfer("entry test")!!).enter()

        assertFalse(outcome.entered)
        assertTrue(outcome is TransferModeEntryOutcome.Unconfirmed)
        assertTrue(outcome.summary.contains("did not confirm"))
        assertEquals(1, session.sent.size)
    }

    /**
     * The command is a transfer frame, so a session that does not honour a transfer
     * capability must refuse it — and the flow must report that rather than waiting
     * out its whole budget for a reply that can never come.
     */
    @Test
    fun `entry reports a local refusal when the session does not honour the capability`() =
        runTest(dispatcher) {
            val session = FakeTransferSession(capabilityAware = false)

            val outcome = TransferModeEntry(session, session.openTransfer("entry test")!!).enter()

            assertFalse(outcome.entered)
            val notSent = outcome as TransferModeEntryOutcome.NotSent
            assertTrue(notSent.result is SendResult.Rejected)
            assertTrue(outcome.summary.contains("refused locally"))
            assertTrue("nothing may reach the wire", session.sent.isEmpty())
        }

    /**
     * The entry frame may reach the glasses even when they never reply. A
     * silent attempt spends the one allowed entry write.
     */
    @Test
    fun `silence is reported once and never re-sent`() = runTest(dispatcher) {
        val session = FakeTransferSession()

        val outcome = TransferModeEntry(session, session.openTransfer("entry test")!!).enter()

        assertFalse(outcome.entered)
        assertTrue(outcome is TransferModeEntryOutcome.NoReply)
        assertEquals("exactly one write, ever", 1, session.sent.size)
        assertTrue(outcome.summary.contains("may still have entered"))
    }

    /** Allows only the four-byte entry frame observed live with HeyCyan. */
    @Test
    fun `the one command sent is the pinned transfer-entry literal`() = runTest(dispatcher) {
        val session = FakeTransferSession()
        session.onSend = { session.emitRaw(0x41, acceptedReply) }

        TransferModeEntry(session, session.openTransfer("entry test")!!).enter()

        val command = session.sent.single()
        assertEquals(Cy01CommandFactory.transferModeEnterCommand(), command)
        assertEquals(
            listOf<Byte>(0x02, 0x01, 0x04, 0x01),
            Cy01FrameCodec.decode(command.frame()).payload().toList(),
        )
    }

    /** One attempt spends the entry step, so nothing can repeat it. */
    @Test
    fun `the entry step is spent by the one attempt`() = runTest(dispatcher) {
        val session = FakeTransferSession()
        val grant = session.openTransfer("entry test")!!
        session.onSend = { session.emitRaw(0x41, acceptedReply) }

        val entry = TransferModeEntry(session, grant)
        entry.enter()

        assertFalse(grant.permits(Cy01CommandFactory.transferModeEnterCommand()))
        // The capability spends its entry step on the first attempt.
        val again = entry.enter()
        assertFalse(again.entered)
        assertTrue(again is TransferModeEntryOutcome.NotSent)
        assertEquals(1, session.sent.size)
    }

    /**
     * Opcode `0x41` is shared. A media-count response arriving mid-wait must not
     * end it, and — more importantly — must not be mistaken for an outcome.
     */
    @Test
    fun `an unrelated frame on the same opcode does not end the wait`() = runTest(dispatcher) {
        val session = FakeTransferSession()
        session.onSend = {
            // Synthetic counts on the observed media-count response shape.
            session.emitRaw(0x41, payload("02 04 08 00 04 07 00 02 00 04 00"))
            session.emit(Cy01DomainEvent.BatteryReport(percent = 100, charging = false))
            session.emitRaw(0x41, acceptedReply)
        }

        val outcome = TransferModeEntry(session, session.openTransfer("entry test")!!).enter()

        assertTrue(outcome.entered)
    }

    /** A reply that is the right frame but too short to read must not be an acceptance. */
    @Test
    fun `a truncated reply is not an acceptance`() = runTest(dispatcher) {
        val session = FakeTransferSession()
        session.onSend = { session.emitRaw(0x41, acceptedReply.copyOf(acceptedReply.size - 1)) }

        val outcome = TransferModeEntry(session, session.openTransfer("entry test")!!).enter()

        assertFalse(outcome.entered)
        assertTrue(outcome is TransferModeEntryOutcome.Unconfirmed)
    }

    private fun payload(hex: String): ByteArray {
        val compact = hex.replace(" ", "")
        return ByteArray(compact.length / 2) {
            compact.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
    }
}
