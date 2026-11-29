package com.cy01.audio

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingRouteMonitorTest {
    @Test
    fun `delayed initial notification gates readiness and discards startup PCM`() = runTest {
        val monitor = RecordingRouteMonitor()
        var drains = 0
        val started = async {
            monitor.awaitStartup({ FakeMicRecorder.SCO_INPUT }) { if (drains++ == 0) 320 else 0 }
        }
        runCurrent()
        advanceTimeBy(100)
        assertFalse(started.isCompleted)
        assertEquals(0, drains)
        monitor.onRoutingChanged()
        assertTrue(started.await())
        assertEquals(2, drains)
        assertEquals(1L, monitor.observe { FakeMicRecorder.SCO_INPUT }?.routingRevision)
        monitor.onRoutingChanged()
        assertNull(monitor.observe { FakeMicRecorder.SCO_INPUT })
    }

    @Test
    fun `missing initial notification times out without reading`() = runTest {
        val monitor = RecordingRouteMonitor()
        assertFalse(monitor.awaitStartup({ FakeMicRecorder.SCO_INPUT }) { error("must not read") })
        assertEquals(750L, testScheduler.currentTime)
    }

    @Test
    fun `wrong startup input and route change while draining fail closed`() = runTest {
        val wrong = RecordingRouteMonitor()
        wrong.onRoutingChanged()
        assertFalse(wrong.awaitStartup({ FakeMicRecorder.SCO_INPUT.copy(type = RouteDeviceType.OTHER) }) {
            error("must not read")
        })
        val changed = RecordingRouteMonitor()
        changed.onRoutingChanged()
        assertFalse(changed.awaitStartup({ FakeMicRecorder.SCO_INPUT }) {
            changed.onRoutingChanged()
            320
        })
    }

    @Test
    fun `a recorder that never drains is bounded`() = runTest {
        val monitor = RecordingRouteMonitor()
        monitor.onRoutingChanged()
        assertFalse(monitor.awaitStartup({ FakeMicRecorder.SCO_INPUT }) { 320 })
        assertEquals(750L, testScheduler.currentTime)
    }
}
