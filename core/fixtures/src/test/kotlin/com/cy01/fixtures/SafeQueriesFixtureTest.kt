package com.cy01.fixtures

import com.cy01.link.WriteResult
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01Event
import com.cy01.protocol.Cy01NotificationDecoder
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round-trip test for `fixtures/safe-queries-battery-media-volume.ndjson`.
 *
 * Unlike the other pre-hardware fixtures this one has `write` entries, which
 * is what makes it useful: it pairs each of the three allow-listed queries
 * (`Cy01CommandFactory.batteryQuery()`, `.mediaCountsQuery()`,
 * `.volumeQuery()`) with a response, so replaying it exercises both halves of
 * [FixtureGattLink] - writes checked against what the file records, and the
 * paired responses decoded.
 *
 * This generated fixture preserves the original authored scenario, which
 * answers all three queries in the `0x73` unsolicited-report framing.
 * It covers exact write matching and decoder tolerance. The generated
 * `safe-query-responses.ndjson` uses the solicited response opcodes (`42`, `41`, `51`)
 * observed live on one CY01 unit.
 */
class SafeQueriesFixtureTest {
    @Test
    fun decodesEachQueryResponseToItsExpectedEvent() = runBlocking {
        val link = FixtureGattLink.fromResource("fixtures/safe-queries-battery-media-volume.ndjson")

        val results = link.notifications.toList().map { Cy01NotificationDecoder.decode(it) }

        assertEquals(3, results.size)
        assertEquals(Cy01Event.Kind.BATTERY, results[0].event().kind())
        assertEquals(50, results[0].event().values()["percent"])
        assertEquals(Cy01Event.Kind.MEDIA_COUNTS, results[1].event().kind())
        assertEquals(2, results[1].event().values()["photos"])
        assertEquals(Cy01Event.Kind.VOLUME, results[2].event().kind())
        assertEquals(11, results[2].event().values()["music"])
    }

    @Test
    fun replayingTheRealCommandFactoryOutputSatisfiesTheRecordedWrites() = runBlocking {
        val link = FixtureGattLink.fromResource("fixtures/safe-queries-battery-media-volume.ndjson")

        // These are exactly what MainActivity's "Query battery / media counts / volume"
        // buttons send. If Cy01CommandFactory ever changes what it produces, this
        // fixture fails here instead of only failing silently on live hardware.
        assertEquals(WriteResult.Success, link.write(Cy01CommandFactory.batteryQuery()))
        assertEquals(WriteResult.Success, link.write(Cy01CommandFactory.mediaCountsQuery()))
        assertEquals(WriteResult.Success, link.write(Cy01CommandFactory.volumeQuery()))
        assertTrue(link.allRecordedWritesConsumed())
    }

    @Test
    fun connectionIsRecordedReadyBeforeAnyQueryIsSent() {
        val session = RecordedSession.loadResource("fixtures/safe-queries-battery-media-volume.ndjson")

        val gatt = session.entries.filterIsInstance<RecordedEntry.GattEvent>().single()
        assertEquals("connectionStateChange", gatt.event)
        assertEquals(0, gatt.status)
        assertEquals(2, gatt.state) // BluetoothProfile.STATE_CONNECTED
    }
}
