package com.cy01.data.db

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SessionDaoTest {
    private lateinit var db: Cy01Database
    private lateinit var deviceDao: DeviceDao
    private lateinit var sessionDao: SessionDao

    @Before
    fun createDb() {
        db = inMemoryCy01Database()
        deviceDao = db.deviceDao()
        sessionDao = db.sessionDao()
    }

    @After
    fun closeDb() {
        db.close()
    }

    private suspend fun aDevice(id: String = "AA:BB:CC:DD:EE:FF"): String {
        deviceDao.upsert(DeviceEntity(id, "CY 01_0000", 1_000L, 1_000L))
        return id
    }

    @Test
    fun insert_assignsAnId_andRowIsReadable() = runTest {
        val deviceId = aDevice()

        val id = sessionDao.insert(SessionEntity(deviceId = deviceId, startedAtEpochMs = 1_000L))

        val stored = sessionDao.getById(id)
        assertNotNull(stored)
        assertEquals(deviceId, stored?.deviceId)
        assertEquals(null, stored?.endedAtEpochMs)
    }

    @Test
    fun markEnded_setsEndTimeAndCause() = runTest {
        val deviceId = aDevice()
        val id = sessionDao.insert(SessionEntity(deviceId = deviceId, startedAtEpochMs = 1_000L))

        sessionDao.markEnded(id, endedAtEpochMs = 2_000L, cause = "LinkLoss")

        val stored = sessionDao.getById(id)
        assertEquals(2_000L, stored?.endedAtEpochMs)
        assertEquals("LinkLoss", stored?.disconnectCause)
    }

    @Test
    fun observeForDevice_ordersMostRecentFirst_andExcludesOtherDevices() = runTest {
        val deviceA = aDevice("device-a")
        val deviceB = aDevice("device-b")
        sessionDao.insert(SessionEntity(deviceId = deviceA, startedAtEpochMs = 1_000L))
        sessionDao.insert(SessionEntity(deviceId = deviceA, startedAtEpochMs = 3_000L))
        sessionDao.insert(SessionEntity(deviceId = deviceB, startedAtEpochMs = 2_000L))

        val forA = sessionDao.observeForDevice(deviceA).first()

        assertEquals(listOf(3_000L, 1_000L), forA.map { it.startedAtEpochMs })
    }

    @Test
    fun deletingDevice_cascadesToItsSessions() = runTest {
        val deviceId = aDevice()
        sessionDao.insert(SessionEntity(deviceId = deviceId, startedAtEpochMs = 1_000L))

        deviceDao.delete(deviceId)

        assertEquals(0, sessionDao.observeForDevice(deviceId).first().size)
    }
}
