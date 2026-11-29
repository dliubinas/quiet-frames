package com.cy01.data.db

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DeviceDaoTest {
    private lateinit var db: Cy01Database
    private lateinit var dao: DeviceDao

    @Before
    fun createDb() {
        db = inMemoryCy01Database()
        dao = db.deviceDao()
    }

    @After
    fun closeDb() {
        db.close()
    }

    @Test
    fun upsertThenGetById_returnsTheSameRow() = runTest {
        val device = DeviceEntity(
            id = "AA:BB:CC:DD:EE:FF",
            displayName = "CY 01_0000",
            firstSeenAtEpochMs = 1_000L,
            lastConnectedAtEpochMs = 1_000L,
        )

        dao.upsert(device)

        assertEquals(device, dao.getById("AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun getById_unknownId_returnsNull() = runTest {
        assertNull(dao.getById("nope"))
    }

    @Test
    fun upsert_onConflict_replacesExistingRow() = runTest {
        val original = DeviceEntity(
            id = "AA:BB:CC:DD:EE:FF",
            displayName = "CY 01_0000",
            firstSeenAtEpochMs = 1_000L,
            lastConnectedAtEpochMs = 1_000L,
        )
        dao.upsert(original)

        val renamed = original.copy(displayName = "Renamed glasses")
        dao.upsert(renamed)

        assertEquals(renamed, dao.getById(original.id))
    }

    @Test
    fun touchLastConnected_updatesOnlyThatColumn() = runTest {
        val device = DeviceEntity(
            id = "AA:BB:CC:DD:EE:FF",
            displayName = "CY 01_0000",
            firstSeenAtEpochMs = 1_000L,
            lastConnectedAtEpochMs = 1_000L,
        )
        dao.upsert(device)

        dao.touchLastConnected(device.id, 5_000L)

        val updated = dao.getById(device.id)
        assertEquals(5_000L, updated?.lastConnectedAtEpochMs)
        assertEquals(device.displayName, updated?.displayName)
    }

    @Test
    fun observeAll_ordersByLastConnectedDescending() = runTest {
        dao.upsert(DeviceEntity("older", "Older", 1_000L, 2_000L))
        dao.upsert(DeviceEntity("newer", "Newer", 1_000L, 9_000L))

        val all = dao.observeAll().first()

        assertEquals(listOf("newer", "older"), all.map { it.id })
    }
}
