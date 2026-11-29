package com.cy01.data.db

import com.cy01.model.CaptureOrigin
import com.cy01.model.ImageRef
import com.cy01.model.Provenance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MediaItemDaoTest {
    private lateinit var db: Cy01Database
    private lateinit var dao: MediaItemDao

    @Before
    fun createDb() {
        db = inMemoryCy01Database()
        dao = db.mediaItemDao()
    }

    @After
    fun closeDb() {
        db.close()
    }

    @Test
    fun captured_derivesResidencyFromImageProvenance() = runTest {
        val image = ImageRef(
            bytes = byteArrayOf(1, 2, 3),
            provenance = Provenance(CaptureOrigin.CAPTURED_PHOTO, 1_000L),
        )
        val item = MediaItemEntity.captured(
            sessionId = null,
            localUri = "file:///data/media/photo1.jpg",
            capturedAtEpochMs = 1_000L,
            image = image,
        )

        dao.insert(item)

        val stored = dao.observeAll().first().single()
        // CAPTURED_PHOTO is the one CaptureOrigin with a legitimate cloud path.
        assertEquals("CLOUD_ALLOWED", stored.residency)
        assertEquals("image/jpeg", stored.mimeType)
    }

    @Test
    fun markSentToCloud_recordsThatTheAllowedSendActuallyHappened() = runTest {
        val image = ImageRef(byteArrayOf(9), provenance = Provenance(CaptureOrigin.CAPTURED_PHOTO, 1_000L))
        val id = dao.insert(
            MediaItemEntity.captured(
                sessionId = null,
                localUri = "file:///data/media/photo2.jpg",
                capturedAtEpochMs = 1_000L,
                image = image,
            ),
        )

        dao.markSentToCloud(id, atEpochMs = 5_000L, providerId = "vision-provider")

        val stored = dao.observeAll().first().single { it.id == id }
        assertTrue(stored.sentToCloud)
        assertEquals(5_000L, stored.sentToCloudAtEpochMs)
        assertEquals("vision-provider", stored.sentToProviderId)
    }

    @Test
    fun observeAll_ordersByCaptureTimeDescending() = runTest {
        val image = ImageRef(byteArrayOf(1), provenance = Provenance(CaptureOrigin.CAPTURED_PHOTO, 1_000L))
        dao.insert(MediaItemEntity.captured(null, "file:///a.jpg", 1_000L, image))
        dao.insert(MediaItemEntity.captured(null, "file:///b.jpg", 3_000L, image))
        dao.insert(MediaItemEntity.captured(null, "file:///c.jpg", 2_000L, image))

        val ordered = dao.observeAll().first()

        assertEquals(listOf("file:///b.jpg", "file:///c.jpg", "file:///a.jpg"), ordered.map { it.localUri })
    }
}
