package com.cy01.companion.connection

import com.cy01.fixtures.FixtureGattLink
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.GattLink
import com.cy01.link.SendResult
import com.cy01.protocol.Cy01CommandFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GlassesConnectionControllerTest {
    @Test fun `selection disconnect and same-address re-association advance the audio epoch synchronously`() = runTest {
        val controller = GlassesConnectionController(backgroundScope,
            connect = { _, _ -> error("No transport is started") }, startService = {}, stopService = {})
        controller.connectTo("A")
        val firstA = controller.deviceContext.value
        controller.disconnect()
        assertTrue(controller.deviceContext.value.epoch > firstA.epoch)
        runCurrent()
        controller.serviceStopped(null)
        controller.connectTo("A")
        assertEquals("A", controller.deviceContext.value.selectedAddress)
        assertTrue(controller.deviceContext.value.epoch > firstA.epoch)
        controller.disconnect()
        runCurrent()
        controller.serviceStopped(null)
        controller.connectTo("B")
        val selectedB = controller.deviceContext.value
        controller.disconnect()
        runCurrent()
        controller.serviceStopped(null)
        controller.connectTo("A")
        assertTrue(controller.deviceContext.value.epoch > selectedB.epoch)
    }

    @Test fun `transport readiness loss and recovery advance the epoch without another selection`() = runTest {
        val loss = CompletableDeferred<Unit>()
        var attempts = 0
        val controller = GlassesConnectionController(backgroundScope,
            connect = { _, _ ->
                val attempt = ++attempts
                val fixture = FixtureGattLink.fromResource("fixtures/safe-query-responses.ndjson")
                Result.success(object : GattLink by fixture {
                    override val notifications = flow {
                        if (attempt == 1) { emitAll(fixture.notifications); loss.await() }
                        else awaitCancellation()
                    }
                })
            }, startService = {}, stopService = {})
        controller.connectTo("A")
        controller.serviceReady()
        runCurrent()
        assertTrue(controller.session.state.value is Cy01ConnectionState.Ready)
        val beforeLoss = controller.deviceContext.value
        loss.complete(Unit)
        runCurrent()
        val afterLoss = controller.deviceContext.value
        assertTrue(afterLoss.epoch > beforeLoss.epoch)
        testScheduler.advanceTimeBy(10_000)
        runCurrent()
        assertTrue(controller.session.state.value is Cy01ConnectionState.Ready)
        assertTrue(controller.deviceContext.value.epoch > afterLoss.epoch)
        assertEquals("A", controller.deviceContext.value.selectedAddress)
        controller.disconnect()
        runCurrent()
    }

    @Test
    fun `service stop during voice cleanup waits before trace link close`() = runTest {
        val order = mutableListOf<String>()
        val releaseVoice = CompletableDeferred<Unit>()
        val fixture = FixtureGattLink.fromResource("fixtures/safe-query-responses.ndjson")
        val controller = GlassesConnectionController(backgroundScope,
            connect = { _, _ -> Result.success(object : GattLink by fixture {
                override val notifications = flow { emitAll(fixture.notifications); awaitCancellation() }
                override fun close() { order += "link close"; fixture.close() }
            }) },
            startService = {}, stopService = {},
            beforeDisconnect = { order += "voice cleanup started"; releaseVoice.await(); order += "voice cleanup done" })
        controller.connectTo("selected")
        controller.serviceReady()
        runCurrent()
        controller.disconnect()
        runCurrent()
        controller.serviceStopped(null)
        runCurrent()
        assertEquals(listOf("voice cleanup started"), order)
        releaseVoice.complete(Unit)
        runCurrent()
        assertEquals(listOf("voice cleanup started", "voice cleanup done", "link close"), order)
        assertFalse(controller.controls.value.stopping)
    }
    @Test
    fun `disconnect notifies the assistant before transport shutdown`() = runTest {
        var notified = false
        val controller = GlassesConnectionController(backgroundScope,
            connect = { _, _ -> Result.failure(IllegalStateException("unused")) },
            startService = {}, stopService = {}, onDisconnect = { notified = true })
        controller.connectTo("selected")
        controller.disconnect()
        assertTrue("Disconnect must cancel assistant work synchronously", notified)
    }
    @Test
    fun `disconnect completes voice stop before closing the trace link`() = runTest {
        val order = mutableListOf<String>()
        val fixture = FixtureGattLink.fromResource("fixtures/safe-query-responses.ndjson")
        val controller = GlassesConnectionController(backgroundScope,
            connect = { _, _ -> Result.success(object : GattLink by fixture {
                override val notifications = flow { emitAll(fixture.notifications); awaitCancellation() }
                override fun close() { order += "link close"; fixture.close() }
            }) },
            startService = {}, stopService = {}, onDisconnect = { order += "assistant cancel" },
            beforeDisconnect = { order += "voice stop" })
        controller.connectTo("selected")
        controller.serviceReady()
        runCurrent()
        controller.disconnect()
        runCurrent()
        assertEquals(listOf("assistant cancel", "voice stop", "link close"), order)
    }
    @Test
    fun `selected device waits for foreground acknowledgement and feeds real session`() = runTest {
        val fixture = FixtureGattLink.fromResource("fixtures/safe-query-responses.ndjson")
        var attempts = 0
        var closes = 0
        val controller = GlassesConnectionController(backgroundScope, connect = { address, _ ->
            assertEquals("selected", address)
            attempts++
            Result.success(object : GattLink by fixture {
                override val notifications = flow { emitAll(fixture.notifications); awaitCancellation() }
                override fun close() { closes++; fixture.close() }
            })
        }, startService = {}, stopService = {})
        try {
            runCurrent()
            controller.connectTo("selected")
            runCurrent()
            assertEquals(0, attempts)
            controller.serviceReady()
            runCurrent()
            assertTrue(controller.session.state.value is Cy01ConnectionState.Ready)
            assertEquals(100, controller.session.telemetry.value.batteryPercent)
            assertEquals(SendResult.Sent, controller.session.send(Cy01CommandFactory.batteryQueryCommand()))
            controller.serviceReady()
            runCurrent()
            assertEquals(1, attempts)
            controller.disconnect()
            runCurrent()
            assertEquals(1, closes)
            assertTrue(controller.controls.value.stopping)
            controller.connectTo("another")
            controller.serviceReady()
            runCurrent()
            assertEquals(1, attempts)
            controller.serviceStopped(null)
            runCurrent()
            assertFalse(controller.controls.value.stopping)
        } finally { controller.session.stopAndJoin() }
    }

    @Test
    fun `service launch failure is visible and cannot open transport`() = runTest {
        var attempts = 0
        val controller = GlassesConnectionController(backgroundScope,
            connect = { _, _ -> attempts++; error("must not connect") },
            startService = { throw SecurityException("permission denied") }, stopService = {})
        controller.connectTo("selected")
        runCurrent()
        controller.serviceReady()
        runCurrent()
        assertEquals(0, attempts)
        assertFalse(controller.controls.value.requested)
        assertFalse(controller.controls.value.stopping)
        assertEquals("permission denied", controller.controls.value.message)
    }

    @Test
    fun `disconnect cancels pending connection and late acknowledgement cannot restart it`() = runTest {
        var cancelled = false
        val controller = GlassesConnectionController(backgroundScope,
            connect = { _, _ -> try { awaitCancellation() } finally { cancelled = true } },
            startService = {}, stopService = {})
        controller.connectTo("selected")
        controller.serviceReady()
        runCurrent()
        controller.disconnect()
        runCurrent()
        assertTrue(cancelled)
        controller.serviceReady()
        runCurrent()
        assertFalse(controller.controls.value.requested)
        controller.serviceStopped(null)
        runCurrent()
        assertFalse(controller.controls.value.stopping)
    }
}
