package com.cy01.audio

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An SCO input that never becomes a communication device keeps the generic
 * "confirm the glasses are connected" guidance because the peer is still unknown.
 */
class AndroidAudioRouteArbiterRecoveryTest {

    private val glasses = "AA:BB:CC:DD:EE:FF"

    @Test
    fun `an SCO input without a communication device keeps the existing guidance`() = runTest {
        val gateway = FakeSystemAudioGateway(
            devices = emptyList(),
            connectedHeadsetAddresses = listOf(glasses),
            scoInputAvailable = true,
        )
        val arbiter = AndroidAudioRouteArbiter(
            gateway,
            selectedGlassesAddress = { glasses },
            routeSettleDelayMs = 0,
        )

        val thrown = runCatching { arbiter.withCommunication("test") {} }.exceptionOrNull()

        assertTrue(thrown is AudioRouteException.NoCommunicationDeviceAvailable)
        assertTrue(thrown?.message.orEmpty().contains("Confirm the glasses are connected"))
        assertTrue("the hint changes no route state", gateway.calls.isEmpty())
    }
}
