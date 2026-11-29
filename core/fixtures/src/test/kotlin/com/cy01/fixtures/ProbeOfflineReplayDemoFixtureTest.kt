package com.cy01.fixtures

import com.cy01.protocol.Cy01Event
import com.cy01.protocol.Cy01NotificationDecoder
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden-trace test for `fixtures/probe-offline-replay-demo.ndjson`.
 *
 * The probe uses the same generated packets in its offline replay action.
 * The assertions guard the decoded event sequence and the deliberate CRC error.
 */
class ProbeOfflineReplayDemoFixtureTest {
    @Test
    fun decodesToTheExpectedEventSequence() = runBlocking {
        val link = FixtureGattLink.fromResource("fixtures/probe-offline-replay-demo.ndjson")

        val results = link.notifications.toList().map { Cy01NotificationDecoder.decode(it) }

        assertEquals(8, results.size)

        val battery = results[0]
        assertTrue(battery.valid())
        assertEquals(Cy01Event.Kind.BATTERY, battery.event().kind())
        assertEquals(50, battery.event().values()["percent"])
        assertEquals(0, battery.event().values()["charging"])

        val mediaCounts = results[1]
        assertTrue(mediaCounts.valid())
        assertEquals(Cy01Event.Kind.MEDIA_COUNTS, mediaCounts.event().kind())
        assertEquals(2, mediaCounts.event().values()["photos"])
        assertEquals(1, mediaCounts.event().values()["videos"])
        assertEquals(1, mediaCounts.event().values()["recordings"])

        val volume = results[2]
        assertTrue(volume.valid())
        assertEquals(Cy01Event.Kind.VOLUME, volume.event().kind())
        assertEquals(11, volume.event().values()["music"])
        assertEquals(15, volume.event().values()["call"])
        assertEquals(10, volume.event().values()["system"])
        assertEquals(3, volume.event().values()["activeMode"])

        val touchStatus = results[3]
        assertTrue(touchStatus.valid())
        assertEquals(Cy01Event.Kind.DEVICE_STATUS, touchStatus.event().kind())
        assertEquals(0x24, touchStatus.event().values()["code"])

        val recognitionReady = results[4]
        assertTrue(recognitionReady.valid())
        assertEquals(Cy01Event.Kind.RECOGNITION_PHOTO_READY, recognitionReady.event().kind())

        val opus1 = results[5]
        assertTrue(opus1.valid())
        assertEquals(Cy01Event.Kind.OPUS_AUDIO, opus1.event().kind())
        assertEquals(40, opus1.event().values()["bytes"])

        val opus2 = results[6]
        assertTrue(opus2.valid())
        assertEquals(Cy01Event.Kind.OPUS_AUDIO, opus2.event().kind())
        assertEquals(40, opus2.event().values()["bytes"])

        // The session ends on a corrupted packet (single-bit CRC flip on what would
        // otherwise be a microphone-start report): decoding must fail safely, not throw.
        val malformed = results[7]
        assertFalse(malformed.valid())
        assertTrue(malformed.summary().contains("CRC"))
    }

    @Test
    fun recordedMtuMatchesTheMaximumAndroidAttMtu() {
        val session = RecordedSession.loadResource("fixtures/probe-offline-replay-demo.ndjson")

        assertEquals(517, session.meta.mtu)
    }
}
