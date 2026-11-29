package com.cy01.audio

import com.cy01.link.AudioMode
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidAudioRouteArbiterTest {

    private val device = RouteDevice(id = 7, type = RouteDeviceType.BLUETOOTH_SCO, label = "CY01 Glasses")
    private val glassesAddress = "AA:BB:CC:DD:EE:FF"

    @Test
    fun `acquires the route, exposes COMMUNICATION_SCO during the block, then restores it`() = runTest {
        val gateway = FakeSystemAudioGateway(devices = listOf(device))
        val arbiter = AndroidAudioRouteArbiter(gateway, routeSettleDelayMs = 10)

        var modeDuringBlock: AudioMode? = null
        val result = arbiter.withCommunication("test") {
            modeDuringBlock = arbiter.mode.value
            "ok"
        }

        assertEquals("ok", result)
        assertEquals(AudioMode.COMMUNICATION_SCO, modeDuringBlock)
        assertEquals(AudioMode.IDLE, arbiter.mode.value)
        assertNull("clearCommunicationDevice must run after the block", gateway.communicationDevice)
        assertEquals(SystemAudioMode.NORMAL, gateway.currentMode())
        assertEquals(
            listOf(
                "setMode(IN_COMMUNICATION)",
                "setCommunicationDevice(7)",
                "clearCommunicationDevice",
                "setMode(NORMAL)",
            ),
            gateway.calls,
        )
    }

    @Test
    fun `restores the route even when the block throws`() = runTest {
        val gateway = FakeSystemAudioGateway(devices = listOf(device))
        val arbiter = AndroidAudioRouteArbiter(gateway, routeSettleDelayMs = 0)

        val thrown = runCatching {
            arbiter.withCommunication("test") { throw IllegalStateException("boom") }
        }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        assertEquals(AudioMode.IDLE, arbiter.mode.value)
        assertTrue(gateway.calls.contains("clearCommunicationDevice"))
        assertEquals(SystemAudioMode.NORMAL, gateway.currentMode())
    }

    @Test
    fun `restores the route when the lease is cancelled mid-block`() = runTest {
        val gateway = FakeSystemAudioGateway(devices = listOf(device))
        val arbiter = AndroidAudioRouteArbiter(gateway, routeSettleDelayMs = 0)

        val job = launch {
            arbiter.withCommunication("test") {
                delay(1_000)
            }
        }
        // Let the lease actually acquire (settle delay + entry into the block)
        // before pulling it out from under itself.
        yield()
        job.cancelAndJoin()

        assertEquals(AudioMode.IDLE, arbiter.mode.value)
        assertTrue(gateway.calls.contains("clearCommunicationDevice"))
        assertEquals(SystemAudioMode.NORMAL, gateway.currentMode())
    }

    @Test
    fun `restores the route when cancelled during settling`() = runTest {
        val gateway = FakeSystemAudioGateway(devices = listOf(device))
        val arbiter = AndroidAudioRouteArbiter(gateway, routeSettleDelayMs = 1_000)
        val job = launch { arbiter.withCommunication("test") {} }
        runCurrent()
        job.cancelAndJoin()

        assertEquals(AudioMode.IDLE, arbiter.mode.value)
        assertTrue(gateway.calls.contains("clearCommunicationDevice"))
        assertEquals(SystemAudioMode.NORMAL, gateway.currentMode())
    }

    @Test
    fun `fails typed when no bluetooth communication device is available`() = runTest {
        val gateway = FakeSystemAudioGateway(devices = emptyList())
        val arbiter = AndroidAudioRouteArbiter(gateway)

        val thrown = runCatching { arbiter.withCommunication("test") { } }.exceptionOrNull()

        assertTrue(thrown is AudioRouteException.NoCommunicationDeviceAvailable)
        assertEquals(AudioMode.IDLE, arbiter.mode.value)
        assertTrue("must not touch the mode when no device exists", gateway.calls.isEmpty())
    }

    @Test
    fun `HFP down with no SCO input keeps the existing guidance`() = runTest {
        val gateway = FakeSystemAudioGateway(connectedHeadsetAddresses = emptyList())
        val thrown = runCatching { AndroidAudioRouteArbiter(gateway, selectedGlassesAddress = { glassesAddress }).withCommunication("test") {} }.exceptionOrNull()

        assertTrue(thrown is AudioRouteException.NoCommunicationDeviceAvailable)
        assertTrue(thrown?.message.orEmpty().contains("Confirm the glasses are connected"))
    }

    @Test
    fun `selected glasses HFP up without SCO input explains Android microphone recovery`() = runTest {
        val gateway = FakeSystemAudioGateway(connectedHeadsetAddresses = listOf(glassesAddress.lowercase()), scoInputAvailable = false)
        val thrown = runCatching { AndroidAudioRouteArbiter(gateway, selectedGlassesAddress = { glassesAddress }).withCommunication("test") {} }.exceptionOrNull()

        assertTrue(thrown is AudioRouteException.HeadsetConnectedWithoutScoInput)
        assertTrue(thrown?.message.orEmpty().contains("connected for calls"))
        assertTrue(thrown?.message.orEmpty().contains("Turn the glasses off and on again"))
        assertTrue(gateway.calls.isEmpty())
    }

    @Test
    fun `selected glasses without SCO input rejects an offered Bluetooth SCO route before mutation`() = runTest {
        assertMissingScoInputRejectsOfferedRoute(device)
    }

    @Test
    fun `selected glasses without SCO input rejects an offered BLE headset route before mutation`() = runTest {
        assertMissingScoInputRejectsOfferedRoute(
            RouteDevice(id = 8, type = RouteDeviceType.BLE_HEADSET, label = "Another headset"),
        )
    }

    private suspend fun assertMissingScoInputRejectsOfferedRoute(offeredDevice: RouteDevice) {
        val gateway = FakeSystemAudioGateway(
            devices = listOf(offeredDevice),
            connectedHeadsetAddresses = listOf(glassesAddress.lowercase()),
            scoInputAvailable = false,
        )
        val arbiter = AndroidAudioRouteArbiter(
            gateway,
            routeSettleDelayMs = 0,
            selectedGlassesAddress = { " $glassesAddress " },
        )
        var entered = false

        val thrown = runCatching { arbiter.withCommunication("test") { entered = true } }.exceptionOrNull()

        assertTrue(thrown is AudioRouteException.HeadsetConnectedWithoutScoInput)
        assertTrue("must not set a communication device", gateway.calls.none { it.startsWith("setCommunicationDevice") })
        assertTrue("must not enter communication mode", "setMode(IN_COMMUNICATION)" !in gateway.calls)
        assertTrue("must not mutate the gateway", gateway.calls.isEmpty())
        assertEquals(AudioMode.IDLE, arbiter.mode.value)
        assertTrue("the lease block must not run", !entered)
    }

    @Test
    fun `selected glasses with SCO input takes an offered route`() = runTest {
        assertOfferedRouteTaken(
            connectedHeadsetAddresses = listOf(glassesAddress.lowercase()),
            scoInputAvailable = true,
            selectedAddress = " $glassesAddress ",
        )
    }

    @Test
    fun `another connected headset without SCO input takes an offered route`() = runTest {
        assertOfferedRouteTaken(
            connectedHeadsetAddresses = listOf("11:22:33:44:55:66"),
            scoInputAvailable = false,
            selectedAddress = glassesAddress,
        )
    }

    @Test
    fun `unavailable headset proxy without SCO input takes an offered route`() = runTest {
        assertOfferedRouteTaken(
            connectedHeadsetAddresses = null,
            scoInputAvailable = false,
            selectedAddress = glassesAddress,
        )
    }

    @Test
    fun `unknown or blank selected address without SCO input takes an offered route`() = runTest {
        for (address in listOf<String?>(null, "   ")) {
            assertOfferedRouteTaken(
                connectedHeadsetAddresses = listOf(glassesAddress),
                scoInputAvailable = false,
                selectedAddress = address,
            )
        }
    }

    private suspend fun assertOfferedRouteTaken(
        connectedHeadsetAddresses: List<String>?,
        scoInputAvailable: Boolean,
        selectedAddress: String?,
    ) {
        val gateway = FakeSystemAudioGateway(
            devices = listOf(device),
            connectedHeadsetAddresses = connectedHeadsetAddresses,
            scoInputAvailable = scoInputAvailable,
        )
        val arbiter = AndroidAudioRouteArbiter(
            gateway,
            routeSettleDelayMs = 0,
            selectedGlassesAddress = { selectedAddress },
        )
        var entered = false

        arbiter.withCommunication("test") {
            entered = true
            assertEquals(AudioMode.COMMUNICATION_SCO, arbiter.mode.value)
        }

        assertTrue(entered)
        assertTrue("must select the offered route", "setCommunicationDevice(7)" in gateway.calls)
        assertEquals(AudioMode.IDLE, arbiter.mode.value)
    }

    @Test
    fun `HFP up with SCO input takes the available route`() = runTest {
        val gateway = FakeSystemAudioGateway(devices = listOf(device), connectedHeadsetAddresses = listOf(glassesAddress), scoInputAvailable = true)
        var entered = false

        AndroidAudioRouteArbiter(gateway, routeSettleDelayMs = 0).withCommunication("test") { entered = true }

        assertTrue(entered)
    }

    @Test
    fun `unavailable headset proxy keeps existing guidance`() = runTest {
        val gateway = FakeSystemAudioGateway(connectedHeadsetAddresses = null)
        val thrown = runCatching { AndroidAudioRouteArbiter(gateway, selectedGlassesAddress = { glassesAddress }).withCommunication("test") {} }.exceptionOrNull()

        assertTrue(thrown is AudioRouteException.NoCommunicationDeviceAvailable)
    }

    @Test
    fun `unknown selected glasses address keeps existing guidance`() = runTest {
        val gateway = FakeSystemAudioGateway(connectedHeadsetAddresses = listOf(glassesAddress))
        val thrown = runCatching { AndroidAudioRouteArbiter(gateway).withCommunication("test") {} }.exceptionOrNull()

        assertTrue(thrown is AudioRouteException.NoCommunicationDeviceAvailable)
    }

    @Test
    fun `a different connected headset does not trigger the glasses recovery hint`() = runTest {
        val gateway = FakeSystemAudioGateway(connectedHeadsetAddresses = listOf("11:22:33:44:55:66"), scoInputAvailable = false)
        val thrown = runCatching { AndroidAudioRouteArbiter(gateway, selectedGlassesAddress = { glassesAddress }).withCommunication("test") {} }.exceptionOrNull()

        assertTrue(thrown is AudioRouteException.NoCommunicationDeviceAvailable)
    }

    @Test
    fun `ignores non-bluetooth devices when selecting a communication device`() = runTest {
        val speaker = RouteDevice(id = 1, type = RouteDeviceType.OTHER, label = "Speaker")
        val gateway = FakeSystemAudioGateway(devices = listOf(speaker))
        val arbiter = AndroidAudioRouteArbiter(gateway)

        val thrown = runCatching { arbiter.withCommunication("test") { } }.exceptionOrNull()

        assertTrue(thrown is AudioRouteException.NoCommunicationDeviceAvailable)
    }

    @Test
    fun `fails typed and restores mode when the platform rejects the device`() = runTest {
        val gateway = FakeSystemAudioGateway(devices = listOf(device))
        gateway.rejectNextSetCommunicationDevice()
        val arbiter = AndroidAudioRouteArbiter(gateway)

        val thrown = runCatching { arbiter.withCommunication("test") { } }.exceptionOrNull()

        assertTrue(thrown is AudioRouteException.CommunicationDeviceRejected)
        assertEquals(SystemAudioMode.NORMAL, gateway.currentMode())
        assertTrue(
            "must not call clearCommunicationDevice when nothing was ever set",
            !gateway.calls.contains("clearCommunicationDevice"),
        )
    }

    @Test
    fun `serialises concurrent claims rather than interleaving them`() = runTest {
        val gateway = FakeSystemAudioGateway(devices = listOf(device))
        val arbiter = AndroidAudioRouteArbiter(gateway, routeSettleDelayMs = 0)
        val events = mutableListOf<String>()

        val first = launch {
            arbiter.withCommunication("first") {
                events += "first-enter"
                delay(100)
                events += "first-exit"
            }
        }
        val second = launch {
            arbiter.withCommunication("second") {
                events += "second-enter"
                events += "second-exit"
            }
        }

        first.join()
        second.join()

        assertEquals(
            listOf("first-enter", "first-exit", "second-enter", "second-exit"),
            events,
        )
    }
}
