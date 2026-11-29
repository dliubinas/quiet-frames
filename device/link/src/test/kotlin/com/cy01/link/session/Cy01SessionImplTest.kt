package com.cy01.link.session

import com.cy01.fixtures.FixtureGattLink
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.DisconnectCause
import com.cy01.link.GattLink
import com.cy01.link.SendResult
import com.cy01.link.WriteResult
import com.cy01.protocol.Cy01Command
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01CommandRisk
import com.cy01.protocol.Cy01Frame
import com.cy01.protocol.Cy01FrameCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives the session end to end from recorded traces, with no Android and no
 * hardware. This is the payoff of keeping `GattLink` in a pure module: the
 * reconnection story, otherwise only reachable by unplugging real glasses,
 * becomes an ordinary unit test.
 *
 * Two things about the harness are load-bearing.
 *
 * The dispatcher is unconfined because the session launches its connect loop
 * into the scope it is handed, and these tests assert on what that loop
 * produced. Under a standard dispatcher the launch merely queues.
 *
 * And every `connect` here eventually returns an unretryable cause. The
 * production loop retries indefinitely by design — glasses go out of range as a
 * matter of course, and giving up would mean the app quietly stopping after a
 * walk to the kitchen — so a test that never supplies a terminal cause spins
 * forever rather than failing.
 */
class Cy01SessionImplTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Test
    fun `decodes a recorded trace into domain events`() = runTest(dispatcher) {
        val collected = mutableListOf<Cy01DomainEvent>()
        val session = session(connectOnce { FixtureGattLink.fromResource(SAFE_QUERIES) })
        backgroundScope.collectEvents(session, collected)

        session.start()

        assertTrue(
            "expected a battery report, got $collected",
            collected.any { it is Cy01DomainEvent.BatteryReport },
        )
    }

    @Test
    fun `battery lands in telemetry`() = runTest(dispatcher) {
        val session = session(connectOnce { FixtureGattLink.fromResource(SAFE_QUERIES) })

        session.start()

        assertEquals(50, session.telemetry.value.batteryPercent)
        assertEquals(false, session.telemetry.value.charging)
    }

    /**
     * The stand-in uses the solicited response opcodes observed on 6 September.
     * Replay checks that those frames feed the same domain events and telemetry
     * as unsolicited reports.
     */
    @Test
    fun `solicited query responses land in telemetry like reports do`() = runTest(dispatcher) {
        val events = mutableListOf<Cy01DomainEvent>()
        val session = session(connectOnce { FixtureGattLink.fromResource(SAFE_QUERY_RESPONSES) })
        backgroundScope.collectEvents(session, events)

        session.start()

        assertEquals(100, session.telemetry.value.batteryPercent)
        assertEquals(false, session.telemetry.value.charging)
        assertEquals(7, session.telemetry.value.photos)
        assertEquals(2, session.telemetry.value.videos)
        assertEquals(4, session.telemetry.value.recordings)
        assertEquals(11, session.telemetry.value.musicVolume)
        assertTrue(
            "the device-info response should reach the event flow",
            events.any { it is Cy01DomainEvent.DeviceInfo },
        )
    }

    /**
     * The firmware ends a microphone burst itself, with the `73 0A 01` stop
     * report first captured on 6 September 2026. Before that capture no stop
     * report was known, so a burst's end could only be inferred from the Opus
     * frames drying up.
     */
    @Test
    fun `a microphone burst ends with a MicrophoneStopped domain event`() = runTest(dispatcher) {
        val events = mutableListOf<Cy01DomainEvent>()
        val session = session(connectOnce { FixtureGattLink.fromResource(MIC_BURST) })
        backgroundScope.collectEvents(session, events)

        session.start()

        assertTrue(
            "expected a MicrophoneStarted, got $events",
            events.any { it is Cy01DomainEvent.MicrophoneStarted },
        )
        assertTrue(
            "the firmware's stop report should end the burst on the event flow",
            events.any { it is Cy01DomainEvent.MicrophoneStopped },
        )
    }

    /**
     * Opus must not travel on the event flow. At the 50 frames a second measured
     * on hardware it would overrun the shared buffer within seconds and, under
     * DROP_OLDEST, silently drop a button press.
     */
    @Test
    fun `opus goes to its own flow while control events still reach events`() =
        runTest(dispatcher) {
            val events = mutableListOf<Cy01DomainEvent>()
            val opus = mutableListOf<Long>()
            val session = session(connectOnce { FixtureGattLink.fromResource(TOP_BUTTON) })
            backgroundScope.collectEvents(session, events)
            backgroundScope.collectOpus(session, opus)

            session.start()

            assertTrue("expected Opus frames, got none", opus.isNotEmpty())
            assertTrue(
                "MicrophoneStarted should still reach the event flow",
                events.any { it is Cy01DomainEvent.MicrophoneStarted },
            )
            assertTrue(
                "no Opus frame should appear as a domain event",
                events.none { it is Cy01DomainEvent.Unknown && it.command == 0x59 },
            )
        }

    @Test
    fun `thumbnail responses go to their own frame flow`() = runTest(dispatcher) {
        val events = mutableListOf<Cy01DomainEvent>()
        val thumbnails = mutableListOf<Cy01Frame>()
        val session = session(connectOnce { FixtureGattLink.fromResource(THUMBNAIL) })
        backgroundScope.collectEvents(session, events)
        backgroundScope.launch { session.thumbnailFrames.collect(thumbnails::add) }

        session.start()

        assertEquals(25, thumbnails.size)
        assertTrue(thumbnails.all { it.command() == 0xFD })
        assertTrue(events.none { it is Cy01DomainEvent.Unknown && it.command == 0xFD })
    }

    // --- The gate takes command risk from the frame bytes ---

    private val nonReadOnly = listOf(
        Cy01CommandFactory.transferModeEnterCommand(),
        Cy01CommandFactory.transferHeartbeatCommand(),
        Cy01CommandFactory.transferModeExitCommand(),
        Cy01CommandFactory.transferP2pResetCommand(),
    )

    @Test
    fun `a default session refuses every command that is not read-only`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link })
        session.start()

        for (command in nonReadOnly) {
            val result = session.send(command)
            assertTrue("${command.name()} must be refused, got $result", result is SendResult.Rejected)
        }
        assertEquals("no refused frame may reach the wire", 0, link.writes.size)
    }

    /** The gate rejects a transfer frame even when the caller labels it read-only. */
    @Test
    fun `a default session refuses a frame relabelled as read-only`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link })
        session.start()

        for (command in nonReadOnly) {
            val laundered = Cy01Command(command.name(), command.opcode(), command.frame(), Cy01CommandRisk.READ_ONLY)
            val result = session.send(laundered)
            assertTrue("relabelled ${command.name()} must be refused, got $result", result is SendResult.Rejected)
        }
        assertEquals(0, link.writes.size)
    }

    @Test
    fun `an uncatalogued frame is refused whatever its label`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(
            connectOnce { link },
            permittedRisks = Cy01CommandRisk.values().toSet(),
        )
        session.start()

        // Valid checksums and a shared opcode are insufficient for catalogue membership.
        for (payload in listOf(ByteArray(2), ByteArray(3), ByteArray(4))) {
            for (risk in Cy01CommandRisk.values()) {
                val stray = Cy01Command("stray", 0x41, Cy01FrameCodec.encode(0x41, payload), risk)
                val result = session.send(stray)
                assertTrue("uncatalogued frame must be refused, got $result", result is SendResult.Rejected)
            }
        }
        assertEquals(0, link.writes.size)
    }

    @Test
    fun `a default session still sends every read-only query`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link })
        session.start()

        val queries = listOf(
            Cy01CommandFactory.batteryQueryCommand(),
            Cy01CommandFactory.deviceInfoQueryCommand(),
            Cy01CommandFactory.mediaCountsQueryCommand(),
            Cy01CommandFactory.volumeQueryCommand(),
            Cy01CommandFactory.thumbnailFragmentQueryCommand(7),
        )
        for (query in queries) {
            assertEquals(query.name(), SendResult.Sent, session.send(query))
        }
        assertEquals(queries.size, link.writes.size)
    }

    /** A default session must refuse transfer entry without its transfer capability. */
    @Test
    fun `a default session still refuses transfer-mode entry`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link })
        session.start()

        val result = session.send(Cy01CommandFactory.transferModeEnterCommand())

        assertTrue("expected a rejection, got $result", result is SendResult.Rejected)
        assertEquals("a refused command must never reach the wire", 0, link.writes.size)
    }

    /** A default session must also refuse transfer exit without its transfer capability. */
    @Test
    fun `a default session still refuses the transfer-mode exit`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link })
        session.start()

        val result = session.send(Cy01CommandFactory.transferModeExitCommand())

        assertTrue("expected a rejection, got $result", result is SendResult.Rejected)
        assertEquals(0, link.writes.size)
    }

    @Test
    fun `a default session refuses every Wi-Fi transfer command`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link })
        session.start()
        for (command in listOf(
            Cy01CommandFactory.transferModeEnterCommand(),
            Cy01CommandFactory.transferHeartbeatCommand(),
            Cy01CommandFactory.transferModeExitCommand(),
            Cy01CommandFactory.transferP2pResetCommand(),
        )) {
            assertTrue("${command.name()} was not refused", session.send(command) is SendResult.Rejected)
        }
        assertEquals(0, link.writes.size)
    }

    // --- Each session issues and sequences its own transfer capability ---

    private val enter = Cy01CommandFactory.transferModeEnterCommand()
    private val heartbeat = Cy01CommandFactory.transferHeartbeatCommand()
    private val exit = Cy01CommandFactory.transferModeExitCommand()
    private val reset = Cy01CommandFactory.transferP2pResetCommand()

    @Test
    fun `a session issues its transfer capability once`() = runTest(dispatcher) {
        val session = session(connectOnce { OpenFakeLink() })

        assertNotNull(session.openTransfer("first"))
        assertNull("a second owner request must get nothing", session.openTransfer("second"))
    }

    @Test
    fun `the four steps go through once each, in order`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link })
        session.start()
        val capability = session.openTransfer("session test")!!

        for (command in listOf(enter, heartbeat, exit, reset)) {
            assertEquals(command.name(), SendResult.Sent, session.send(command, capability))
        }
        assertEquals(listOf(enter, heartbeat, exit, reset).map { it.frame().toList() }, link.writes.map { it.toList() })
        assertTrue(capability.finished)
    }

    @Test
    fun `a step may be skipped but never repeated or taken backwards`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link })
        session.start()
        val capability = session.openTransfer("session test")!!

        assertEquals(SendResult.Sent, session.send(enter, capability))
        assertEquals("skipping the heartbeat to the exit is allowed", SendResult.Sent, session.send(exit, capability))
        assertTrue("repeat", session.send(exit, capability) is SendResult.Rejected)
        assertTrue("backwards", session.send(heartbeat, capability) is SendResult.Rejected)
        assertTrue("backwards", session.send(enter, capability) is SendResult.Rejected)
        assertEquals(2, link.writes.size)
    }

    @Test
    fun `a capability from another session or built directly is refused`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link })
        session.start()
        session.openTransfer("the real one")
        val foreign = session(connectOnce { OpenFakeLink() }).openTransfer("another session")!!
        val forged = Cy01TransferCapability("built directly")

        assertTrue(session.send(enter, foreign) is SendResult.Rejected)
        assertTrue(session.send(enter, forged) is SendResult.Rejected)
        assertEquals(0, link.writes.size)
    }

    /** Broad risk permission does not bypass the capability for the four transfer frames. */
    @Test
    fun `a session permitting every risk still needs the capability for transfer frames`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link }, permittedRisks = Cy01CommandRisk.values().toSet())
        session.start()

        for (command in listOf(enter, heartbeat, exit, reset)) {
            assertTrue(command.name(), session.send(command) is SendResult.Rejected)
        }
        assertEquals(0, link.writes.size)
    }

    /** The capability carries the four transfer frames and nothing else. */
    @Test
    fun `a capability does not let an uncatalogued frame through`() = runTest(dispatcher) {
        val link = OpenFakeLink()
        val session = session(connectOnce { link })
        session.start()
        val capability = session.openTransfer("session test")!!

        val unknown = Cy01Command(
            "uncatalogued test frame",
            0x41,
            Cy01FrameCodec.encode(0x41, ByteArray(3)),
            Cy01CommandRisk.CHANGES_MODE,
        )
        assertTrue(session.send(unknown, capability) is SendResult.Rejected)
        assertTrue(capability.permits(enter))
        assertEquals(0, link.writes.size)
    }

    /**
     * A step is claimed before the write and stays claimed if the write fails: a write that
     * reports failure may still have reached the glasses.
     */
    @Test
    fun `a step is spent even when the write fails`() = runTest(dispatcher) {
        val link = OpenFakeLink(writeResult = WriteResult.TimedOut)
        val session = session(connectOnce { link })
        session.start()
        val capability = session.openTransfer("session test")!!

        assertTrue(session.send(enter, capability) is SendResult.Failed)
        assertTrue(session.send(enter, capability) is SendResult.Rejected)
        assertFalse(capability.permits(enter))
    }

    @Test
    fun `a step is not spent when the session is not connected`() = runTest(dispatcher) {
        val session = session(connectOnce { EmptyLink() })
        val capability = session.openTransfer("session test")!!

        assertTrue(session.send(enter, capability) is SendResult.Rejected)
        assertTrue("an unsent command must not spend its step", capability.permits(enter))
    }

    /** A clean teardown is not evidence of trouble and must not inflate the backoff. */
    @Test
    fun `a remote disconnect does not inflate the backoff`() = runTest(dispatcher) {
        val delays = mutableListOf<Long>()
        var attempts = 0
        val session = session(
            connect = {
                attempts++
                if (attempts <= 4) {
                    Result.success(EmptyLink())
                } else {
                    Result.failure(Cy01LinkException(DisconnectCause.LocalRequest))
                }
            },
            pause = { delays.add(it) },
        )

        session.start()

        assertEquals("expected one wait per clean disconnect", 4, delays.size)
        // The streak stays pinned at 1, so every wait uses the first-step window
        // rather than doubling.
        assertTrue("expected short waits, got $delays", delays.all { it <= 1_000L })
    }

    @Test
    fun `a link failure does inflate the backoff`() = runTest(dispatcher) {
        val delays = mutableListOf<Long>()
        var attempts = 0
        val session = session(
            connect = {
                attempts++
                if (attempts <= 4) {
                    Result.failure(Cy01LinkException(DisconnectCause.Gatt133))
                } else {
                    Result.failure(Cy01LinkException(DisconnectCause.BluetoothOff))
                }
            },
            pause = { delays.add(it) },
        )

        session.start()

        assertEquals(4, delays.size)
        assertTrue("waits should grow, got $delays", delays.last() > delays.first())
    }

    @Test
    fun `an unretryable cause stops the loop and is surfaced`() = runTest(dispatcher) {
        val session = session(
            connect = { Result.failure(Cy01LinkException(DisconnectCause.BluetoothOff)) },
        )

        session.start()

        val state = session.state.value
        assertTrue("expected Failed, got $state", state is Cy01ConnectionState.Failed)
        state as Cy01ConnectionState.Failed
        assertEquals(DisconnectCause.BluetoothOff, state.cause)
        assertEquals(false, state.retryable)
    }

    /**
     * The probe leaked its GATT client on remote disconnect, and Android has a
     * bounded per-process pool of them — which is what actually manufactures the
     * status-133 failures usually blamed on app contention.
     */
    @Test
    fun `the link is closed on every disconnect`() = runTest(dispatcher) {
        val links = mutableListOf<EmptyLink>()
        var attempts = 0
        val session = session(
            connect = {
                attempts++
                if (attempts <= 3) {
                    Result.success(EmptyLink().also(links::add))
                } else {
                    Result.failure(Cy01LinkException(DisconnectCause.LocalRequest))
                }
            },
        )

        session.start()

        assertEquals(3, links.size)
        assertTrue("every GATT client must be closed", links.all { it.closed })
    }

    // --- harness -----------------------------------------------------------

    private fun TestScope.session(
        connect: suspend (Boolean) -> Result<GattLink>,
        permittedRisks: Set<Cy01CommandRisk> = setOf(Cy01CommandRisk.READ_ONLY),
        pause: suspend (Long) -> Unit = {},
    ) = Cy01SessionImpl(
        scope = backgroundScope,
        connect = connect,
        policy = ReconnectPolicy(),
        clock = { testScheduler.currentTime },
        pause = pause,
        permittedRisks = permittedRisks,
    )

    /** Hands the link over once, then reports a clean local stop so the loop ends. */
    private fun connectOnce(link: () -> GattLink): suspend (Boolean) -> Result<GattLink> {
        var served = false
        return {
            if (served) {
                Result.failure(Cy01LinkException(DisconnectCause.LocalRequest))
            } else {
                served = true
                Result.success(link())
            }
        }
    }

    private fun CoroutineScope.collectEvents(
        session: Cy01SessionImpl,
        into: MutableList<Cy01DomainEvent>,
    ): Job = launch { session.events.collect { into.add(it) } }

    private fun CoroutineScope.collectOpus(
        session: Cy01SessionImpl,
        into: MutableList<Long>,
    ): Job = launch { session.opus.collect { into.add(it.receivedAtEpochMs) } }

    /** Connects, produces nothing, ends immediately. */
    private class EmptyLink : GattLink {
        var closed = false
            private set

        override val notifications: Flow<ByteArray> = emptyFlow()
        override val mtu: StateFlow<Int> = MutableStateFlow(517)
        override suspend fun write(bytes: ByteArray): WriteResult = WriteResult.Success
        override fun close() {
            closed = true
        }
    }

    /** Stays open so writes can be asserted against a live connection. */
    private class OpenFakeLink(
        /** Lets a test see what the session does when a permitted write still fails. */
        private val writeResult: WriteResult = WriteResult.Success,
    ) : GattLink {
        val writes = mutableListOf<ByteArray>()

        override val notifications: Flow<ByteArray> = flow { awaitCancellation() }
        override val mtu: StateFlow<Int> = MutableStateFlow(517)
        override suspend fun write(bytes: ByteArray): WriteResult {
            writes.add(bytes)
            return writeResult
        }

        override fun close() = Unit
    }

    private companion object {
        const val SAFE_QUERIES = "fixtures/safe-queries-battery-media-volume.ndjson"
        const val SAFE_QUERY_RESPONSES = "fixtures/safe-query-responses.ndjson"
        const val TOP_BUTTON = "fixtures/top-button-single-press-mic-start.ndjson"
        const val MIC_BURST = "fixtures/microphone-burst-start-to-stop.ndjson"
        const val THUMBNAIL = "fixtures/recognition-photo-thumbnail-384x288.ndjson"
    }
}
