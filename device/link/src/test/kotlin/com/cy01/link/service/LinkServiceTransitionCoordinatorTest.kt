package com.cy01.link.service

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkServiceTransitionCoordinatorTest {
    @Test
    fun microphoneRejectionStopsCaptureBeforeConnectedDeviceFallback() = runTest {
        val calls = mutableListOf<String>()
        val owner = RecordingOwner(calls)
        val coordinator = LinkServiceTransitionCoordinator(
            promote = { capturing, _ ->
                calls += "promote:$capturing"
                if (capturing) throw SecurityException("background launch")
            },
            owner = owner,
            stopService = { calls += "stop" },
        )

        coordinator.onStart(capturing = true)

        assertEquals(
            listOf(
                "promote:true",
                "stopCapture:background launch",
                "promote:false",
                "ready:false",
            ),
            calls,
        )
        assertTrue(owner.captureStopped)
    }

    @Test
    fun connectedDeviceRejectionStopsWithoutRetryLoop() = runTest {
        val calls = mutableListOf<String>()
        val coordinator = LinkServiceTransitionCoordinator(
            promote = { _, _ -> calls += "promote"; throw SecurityException("denied") },
            owner = RecordingOwner(calls),
            stopService = { calls += "stop" },
        )

        coordinator.onStart(capturing = false)
        coordinator.onStart(capturing = true)

        assertEquals(listOf("promote", "stopped:denied", "stop"), calls)
    }

    @Test
    fun staleCaptureCommandCannotRestartAfterFailure() = runTest {
        val calls = mutableListOf<String>()
        val owner = RecordingOwner(calls)
        val coordinator = LinkServiceTransitionCoordinator(
            promote = { capturing, _ ->
                calls += "promote:$capturing"
                if (capturing) throw SecurityException("denied")
            },
            owner = owner,
            stopService = { calls += "stop" },
        )

        coordinator.onStart(false)
        coordinator.onStart(true)
        coordinator.onStart(true)

        assertFalse(calls.drop(4).any { it == "promote:true" })
    }

    @Test
    fun laterConnectedDeviceUpdateStillRefreshesBleIndicatorAfterCaptureFailure() = runTest {
        val calls = mutableListOf<String>()
        val coordinator = LinkServiceTransitionCoordinator(
            promote = { capturing, ble ->
                calls += "promote:$capturing:$ble"
                if (capturing) throw IllegalStateException("not allowed")
            },
            owner = RecordingOwner(calls),
            stopService = { calls += "stop" },
        )

        coordinator.onStart(capturing = true, bleCapturing = true)
        coordinator.onStart(capturing = false, bleCapturing = false)

        assertEquals("promote:false:false", calls.last { it.startsWith("promote:") })
    }

    @Test
    fun destroyNotifiesOwnerOnlyOnce() = runTest {
        val calls = mutableListOf<String>()
        val coordinator = LinkServiceTransitionCoordinator(
            promote = { _, _ -> throw SecurityException("denied") },
            owner = RecordingOwner(calls),
            stopService = { calls += "stop" },
        )

        coordinator.onStart(capturing = false)
        coordinator.onDestroy()

        assertEquals(1, calls.count { it.startsWith("stopped:") })
    }

    private class RecordingOwner(private val calls: MutableList<String>) : LinkServiceOwner {
        var captureStopped = false

        override suspend fun stopCaptureForServiceFailure(message: String) {
            calls += "stopCapture:$message"
            captureStopped = true
        }

        override fun onLinkServiceStopped(message: String?) {
            calls += "stopped:$message"
        }

        override fun onLinkServiceReady(capturing: Boolean) {
            calls += "ready:$capturing"
        }
    }
}
