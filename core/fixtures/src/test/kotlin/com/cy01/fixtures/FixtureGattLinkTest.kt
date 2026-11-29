package com.cy01.fixtures

import com.cy01.link.WriteResult
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FixtureGattLinkTest {

    @Test
    fun instantReplayEmitsEveryRecordedNotificationInOrder() = runBlocking {
        val link = FixtureGattLink.fromResource(
            "fixtures/probe-offline-replay-demo.ndjson",
            ReplayTiming.INSTANT,
        )

        val notifications = link.notifications.toList()

        assertEquals(8, notifications.size)
        assertEquals("BC 73 03 00 74 A1 05 32 00", Hex.encode(notifications.first()))
        assertEquals("BC 73 02 00 C1 80 03 01", Hex.encode(notifications.last()))
    }

    @Test
    fun instantReplayDoesNotWaitForRecordedTimestamps() = runTest {
        val link = FixtureGattLink.fromResource(
            "fixtures/top-button-single-press-mic-start.ndjson",
            ReplayTiming.INSTANT,
        )

        link.notifications.toList()

        // The last recorded entry is at t=386ms; instant replay must not have delayed for it.
        assertEquals(0, currentTime)
    }

    @Test
    fun realTimeReplayReproducesTheRecordedGaps() = runTest {
        val link = FixtureGattLink.fromResource(
            "fixtures/top-button-single-press-mic-start.ndjson",
            ReplayTiming.REAL_TIME,
        )

        val observedTimes = mutableListOf<Long>()
        link.notifications.collect { observedTimes.add(currentTime) }

        // The fixture's own recorded timestamps: 0, 226, 266, 306, 346, 386. It is
        // a SYNTHETIC trace, so that even 40ms spacing is authored, not a device
        // measurement. This test checks that REAL_TIME replay
        // reproduces recorded gaps exactly, whatever they happen to be.
        assertEquals(listOf(0L, 226L, 266L, 306L, 346L, 386L), observedTimes)
    }

    @Test
    fun mtuComesFromRecordedMeta() {
        val link = FixtureGattLink.fromResource("fixtures/probe-offline-replay-demo.ndjson")

        assertEquals(517, link.mtu.value)
    }

    @Test
    fun matchingWritesInOrderAllSucceed() = runBlocking {
        val link = FixtureGattLink.fromResource("fixtures/safe-queries-battery-media-volume.ndjson")

        assertEquals(WriteResult.Success, link.write(Hex.decode("BC 42 02 00 01 B0 00 00")))
        assertFalse(link.allRecordedWritesConsumed())
        assertEquals(WriteResult.Success, link.write(Hex.decode("BC 41 02 00 01 13 02 04")))
        assertEquals(WriteResult.Success, link.write(Hex.decode("BC 51 01 00 7E 80 01")))
        assertTrue(link.allRecordedWritesConsumed())
    }

    @Test
    fun writeThatDoesNotMatchTheRecordingFailsLoudly() {
        val link = FixtureGattLink.fromResource("fixtures/safe-queries-battery-media-volume.ndjson")

        val error = assertThrows(UnexpectedWriteException::class.java) {
            runBlocking { link.write(Hex.decode("BC 41 02 00 01 13 02 04")) }
        }
        assertTrue(error.message!!.contains("battery"))
    }

    @Test
    fun writeBeyondWhatWasRecordedFailsLoudly() {
        val link = FixtureGattLink.fromResource("fixtures/safe-queries-battery-media-volume.ndjson")
        runBlocking {
            link.write(Hex.decode("BC 42 02 00 01 B0 00 00"))
            link.write(Hex.decode("BC 41 02 00 01 13 02 04"))
            link.write(Hex.decode("BC 51 01 00 7E 80 01"))
        }

        assertThrows(UnexpectedWriteException::class.java) {
            runBlocking { link.write(Hex.decode("BC 42 02 00 01 B0 00 00")) }
        }
    }

    @Test
    fun writeAfterCloseReportsNotConnected() = runBlocking {
        val link = FixtureGattLink.fromResource("fixtures/safe-queries-battery-media-volume.ndjson")

        link.close()

        assertEquals(WriteResult.NotConnected, link.write(Hex.decode("BC 42 02 00 01 B0 00 00")))
    }
}
