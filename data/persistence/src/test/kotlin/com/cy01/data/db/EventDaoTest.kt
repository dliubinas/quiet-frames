package com.cy01.data.db

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EventDaoTest {
    private lateinit var db: Cy01Database
    private lateinit var eventDao: EventDao
    private var sessionId: Long = 0

    @Before
    fun createDb() = runTest {
        db = inMemoryCy01Database()
        eventDao = db.eventDao()
        db.deviceDao().upsert(DeviceEntity("AA:BB:CC:DD:EE:FF", "CY 01_0000", 1_000L, 1_000L))
        sessionId = db.sessionDao().insert(SessionEntity(deviceId = "AA:BB:CC:DD:EE:FF", startedAtEpochMs = 1_000L))
    }

    @After
    fun closeDb() {
        db.close()
    }

    @Test
    fun insert_batteryReport_roundTripsDecodedFieldsAndRawHex() = runTest {
        val entity = EventEntity(
            sessionId = sessionId,
            receivedAtEpochMs = 2_000L,
            eventType = EventType.BATTERY_REPORT,
            rawHex = "0B0102FF",
            batteryPercent = 87,
            charging = true,
        )

        eventDao.insert(entity)

        val stored = eventDao.observeForSession(sessionId).first().single()
        assertEquals("0B0102FF", stored.rawHex)
        assertEquals(87, stored.batteryPercent)
        assertEquals(true, stored.charging)
    }

    @Test
    fun insert_opaqueStatus_stillRetainsRawHexEvenWithoutADecodedMeaning() = runTest {
        // The 0B 22-27 family: no decoded columns are filled in, but rawHex must
        // survive so the row can be re-decoded once the code is identified.
        val entity = EventEntity(
            sessionId = sessionId,
            receivedAtEpochMs = 2_000L,
            eventType = EventType.OPAQUE_STATUS,
            rawHex = "0B22",
            opaqueStatusCode = 0x22,
        )

        eventDao.insert(entity)

        val undecoded = eventDao.observeUndecoded().first()
        assertEquals(1, undecoded.size)
        assertEquals("0B22", undecoded.single().rawHex)
        assertEquals(0x22, undecoded.single().opaqueStatusCode)
    }

    @Test
    fun observeByType_filtersToExactlyThatEventType() = runTest {
        eventDao.insert(
            EventEntity(
                sessionId = sessionId,
                receivedAtEpochMs = 1_000L,
                eventType = EventType.BATTERY_REPORT,
                rawHex = "AA",
                batteryPercent = 50,
            ),
        )
        eventDao.insert(
            EventEntity(
                sessionId = sessionId,
                receivedAtEpochMs = 2_000L,
                eventType = EventType.MEDIA_COUNTS,
                rawHex = "BB",
                photos = 3,
                videos = 1,
                recordings = 0,
            ),
        )

        val batteryEvents = eventDao.observeByType(EventType.BATTERY_REPORT).first()

        assertEquals(1, batteryEvents.size)
        assertEquals(EventType.BATTERY_REPORT, batteryEvents.single().eventType)
    }

    @Test
    fun observeForSession_ordersChronologically() = runTest {
        eventDao.insert(
            EventEntity(sessionId = sessionId, receivedAtEpochMs = 3_000L, eventType = EventType.MICROPHONE_STARTED, rawHex = "01"),
        )
        eventDao.insert(
            EventEntity(sessionId = sessionId, receivedAtEpochMs = 1_000L, eventType = EventType.MICROPHONE_STARTED, rawHex = "02"),
        )
        eventDao.insert(
            EventEntity(sessionId = sessionId, receivedAtEpochMs = 2_000L, eventType = EventType.MICROPHONE_STARTED, rawHex = "03"),
        )

        val ordered = eventDao.observeForSession(sessionId).first()

        assertEquals(listOf(1_000L, 2_000L, 3_000L), ordered.map { it.receivedAtEpochMs })
    }
}
