package com.cy01.data.db

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import androidx.room.Room
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class LibraryV3DaoTest {
    private val oracle get() = LibraryMigrationOracle
    private val hash = "a".repeat(64)

    /** Run every semantic guard on both generated fresh and actual migrated schemas. */
    private fun both(block: suspend (Cy01Database) -> Unit) = runBlocking {
        inMemoryCy01Database().use { block(it) }
        val context = RuntimeEnvironment.getApplication()
        // Robolectric includes the method name in its Windows temp path: keep DB names short.
        val name = "v3.db"
        try {
            oracle.helper(name, 2).use { oracle.seed(it.writableDatabase, 2) }
            Room.databaseBuilder(context, Cy01Database::class.java, name)
                .addMigrations(Cy01DatabaseFactory.MIGRATION_2_3).build().use { block(it) }
        } finally { context.deleteDatabase(name) }
    }

    private suspend fun raw(db: Cy01Database): Long = db.utteranceDao().insert(UtteranceEntity(
        sessionId = null, startedAtEpochMs = 10, endedAtEpochMs = 20, text = "raw café coffee",
        captureOrigin = "AMBIENT", residency = "ON_DEVICE_ONLY", embedding = byteArrayOf(0, -1, 17)))

    private fun turn(utteranceId: Long?, correctionId: Long? = null) = AssistantTurnEntity(
        utteranceId = utteranceId, correctionId = correctionId, createdAtEpochMs = 30,
        prompt = "exact checked prompt", responseText = "actual response", providerId = "openai",
        modelId = "gpt-4.1-mini", latencyMs = 123, residency = "CLOUD_ALLOWED", tokenCount = 42)

    private suspend fun thumbnail(db: Cy01Database, sourceId: String? = null): Long = db.mediaItemDao().insert(MediaItemEntity(
        localUri = "file:///synthetic/shared.jpg", mimeType = "image/jpeg", capturedAtEpochMs = 40,
        captureOrigin = "CAPTURED_PHOTO", residency = "CLOUD_ALLOWED", mediaKind = "THUMBNAIL",
        widthPx = 384, heightPx = 288, sha256 = hash, photoSourceId = sourceId,
        sourceLinkBasis = sourceId?.let { "CAPTURE_EVENT" }))

    private fun vision(media: Long) = VisionTurnEntity(thumbnailMediaId = media, thumbnailSourceKey = "m:$media",
        thumbnailSha256 = hash, thumbnailWidthPx = 384, thumbnailHeightPx = 288,
        prompt = "exact sent image prompt", responseText = "returned description", requestedAtEpochMs = 50,
        createdAtEpochMs = 60, providerId = "openrouter", modelId = "actual/model", latencyMs = 456,
        residency = "CLOUD_ALLOWED", tokenCount = 77)

    private suspend fun rejects(block: suspend () -> Unit) {
        try { block(); fail("invalid mutation was accepted") } catch (_: IllegalArgumentException) { }
    }

    @Test fun `metadata title pin and guards never modify a source or FTS`() = both { db ->
        val id = raw(db)
        val before = oracle.inventory(db.openHelper.writableDatabase, 2)
        val dao = db.momentMetadataDao()
        val row = MomentMetadataEntity("u:$id", utteranceId = id, createdAtEpochMs = 1, updatedAtEpochMs = 1)
        dao.insert(row)
        dao.setTitle(row.sourceKey, "  ${"😀".repeat(100)}  ", 2)
        dao.setPinned(row.sourceKey, true, 3)
        assertEquals("😀".repeat(100), dao.getByKey(row.sourceKey)!!.title)
        assertEquals(3L, dao.getByKey(row.sourceKey)!!.updatedAtEpochMs)
        assertEquals(1L, dao.getByKey(row.sourceKey)!!.createdAtEpochMs)
        assertEquals(row.sourceKey, dao.pinned(1).single().sourceKey)
        rejects { dao.setTitle(row.sourceKey, "😀".repeat(101), 4) }
        dao.setTitle(row.sourceKey, "  ", 5)
        assertNull(dao.getByKey(row.sourceKey)!!.title)
        rejects { dao.insert(row.copy(sourceKey = "t:$id")) }
        rejects { dao.insert(row.copy(sourceKey = "u:999999", utteranceId = null)) }
        rejects { dao.insert(row.copy(turnId = id)) }
        rejects { dao.pinned(-1) }
        // FK rejects missing source, unique typed FK rejects duplicate ownership.
        try { dao.insert(row.copy(sourceKey = "u:999999", utteranceId = 999999)); fail("missing FK accepted") }
        catch (_: android.database.sqlite.SQLiteConstraintException) { }
        try { dao.insert(row); fail("duplicate metadata accepted") }
        catch (_: android.database.sqlite.SQLiteConstraintException) { }
        assertEquals(before, oracle.inventory(db.openHelper.writableDatabase, 2))
    }

    @Test fun `append concurrent full revisions keeps raw attribution embedding and FTS`() = both { db ->
        val id = raw(db)
        val before = oracle.inventory(db.openHelper.writableDatabase, 2)
        val dao = db.utteranceCorrectionDao()
        coroutineScope { (1..12).map { n -> async(Dispatchers.Default) { dao.append(id, "revision words $n", 100L - n) } }.awaitAll() }
        val revisions = dao.history(id, 100)
        assertEquals((12 downTo 1).toList(), revisions.map { it.revision })
        assertEquals(12, revisions.map { it.id }.distinct().size)
        assertTrue(revisions.all { it.rawText == "raw café coffee" && it.authorKind == "OWNER" })
        val revert = dao.append(id, "raw café coffee", 0)
        assertEquals(13, dao.getById(revert)!!.revision)
        assertEquals(revert, dao.history(id, 1).single().id) // revision, never wall clock
        rejects { dao.append(999999, "orphan", 1) }
        rejects { dao.history(id, -1) }
        assertEquals(before, oracle.inventory(db.openHelper.writableDatabase, 2))
        assertNull(db.utteranceDao().getById(id)!!.asrProviderId)
    }

    @Test fun `corrected turn refuses missing or cross source link and keeps frozen prompt after delete`() = both { db ->
        val id = raw(db)
        val other = raw(db)
        val correction = db.utteranceCorrectionDao().append(id, "corrected words", 1)
        rejects { db.assistantTurnDao().insert(turn(other, correction)) }
        rejects { db.assistantTurnDao().insert(turn(null, correction)) }
        rejects { db.assistantTurnDao().insert(turn(id, 999999)) }
        val answer = db.assistantTurnDao().insert(turn(id, correction))
        val typed = db.assistantTurnDao().insert(turn(null))
        db.momentMetadataDao().insert(MomentMetadataEntity("u:$id", utteranceId = id, createdAtEpochMs = 1, updatedAtEpochMs = 1))
        db.momentMetadataDao().insert(MomentMetadataEntity("t:$answer", turnId = answer, createdAtEpochMs = 1, updatedAtEpochMs = 1))
        db.utteranceDao().delete(db.utteranceDao().getById(id)!!)
        assertNull(db.utteranceCorrectionDao().getById(correction))
        assertNull(db.momentMetadataDao().getByKey("u:$id"))
        assertNotNull(db.momentMetadataDao().getByKey("t:$answer"))
        val retained = db.assistantTurnDao().observeAll().first().single { it.id == answer }
        assertNull(retained.utteranceId)
        assertNull(retained.correctionId)
        assertEquals("exact checked prompt", retained.prompt)
        assertEquals("openai", retained.providerId)
        assertNull(db.assistantTurnDao().observeAll().first().single { it.id == typed }.utteranceId)
        assertEquals(emptyList<List<String>>(), oracle.rows(db.openHelper.writableDatabase, "SELECT rowid FROM utterances_fts WHERE rowid = $id"))
        oracle.checkIntegrity(db.openHelper.writableDatabase)
    }

    @Test fun `photo UUID and independent original thumbnail links survive orphan cleanup refusal`() = both { db ->
        val dao = db.photoSourceDao()
        val uuid = UUID.randomUUID().toString()
        dao.insert(PhotoSourceEntity(uuid, protocolPhotoId = 7, observedAtEpochMs = 50))
        val second = UUID.randomUUID().toString()
        dao.insert(PhotoSourceEntity(second, protocolPhotoId = 7, observedAtEpochMs = 60))
        rejects { dao.insert(PhotoSourceEntity("7", observedAtEpochMs = 1)) }
        val media = thumbnail(db, uuid)
        val original = db.mediaItemDao().insert(db.mediaItemDao().observeAll().first().single { it.id == media }
            .copy(id = 0, mediaKind = "ORIGINAL"))
        assertNotEquals(media, original) // same URI/hash need not mean same item
        assertEquals(0, dao.deleteOrphan(uuid))
        db.openHelper.writableDatabase.execSQL("DELETE FROM media_items WHERE id = $media")
        assertEquals(0, dao.deleteOrphan(uuid))
        assertEquals(uuid, db.mediaItemDao().observeAll().first().single { it.id == original }.photoSourceId)
        assertEquals(1, dao.deleteOrphan(second))
    }

    @Test fun `media new field guards refuse invalid bounds hash kind and paired source basis`() = both { db ->
        val id = thumbnail(db)
        val row = db.mediaItemDao().observeAll().first().single { it.id == id }.copy(id = 0)
        rejects { db.mediaItemDao().insert(row.copy(mediaKind = "guessed")) }
        rejects { db.mediaItemDao().insert(row.copy(widthPx = 0)) }
        rejects { db.mediaItemDao().insert(row.copy(heightPx = -1)) }
        rejects { db.mediaItemDao().insert(row.copy(sha256 = "ABC")) }
        rejects { db.mediaItemDao().insert(row.copy(photoSourceId = UUID.randomUUID().toString())) }
        rejects { db.mediaItemDao().insert(row.copy(sourceLinkBasis = "OWNER_ATTACHMENT")) }
        rejects { db.mediaItemDao().insert(row.copy(photoSourceId = UUID.randomUUID().toString(), sourceLinkBasis = "GUESS")) }
    }

    @Test fun `vision provenance and exact payload survive source delete with independent metadata`() = both { db ->
        val media = thumbnail(db)
        val row = vision(media)
        val id = db.visionTurnDao().insert(row)
        val noTokens = db.visionTurnDao().insert(row.copy(tokenCount = null, createdAtEpochMs = 70))
        db.momentMetadataDao().insert(MomentMetadataEntity("m:$media", mediaId = media, createdAtEpochMs = 1, updatedAtEpochMs = 1))
        db.momentMetadataDao().insert(MomentMetadataEntity("v:$id", visionId = id, createdAtEpochMs = 1, updatedAtEpochMs = 1))
        assertEquals(row.copy(id = id), db.visionTurnDao().getById(id))
        assertEquals(noTokens, db.visionTurnDao().recent(1).single().id)
        db.openHelper.writableDatabase.execSQL("DELETE FROM media_items WHERE id = $media")
        assertEquals(row.copy(id = id, thumbnailMediaId = null), db.visionTurnDao().getById(id))
        assertNull(db.momentMetadataDao().getByKey("m:$media"))
        assertNotNull(db.momentMetadataDao().getByKey("v:$id"))
        oracle.checkIntegrity(db.openHelper.writableDatabase)
    }

    @Test fun `vision invalid source payload snapshot and provenance guards match on both schemas`() = both { db ->
        val media = thumbnail(db)
        val row = vision(media)
        val dao = db.visionTurnDao()
        rejects { dao.recent(-1) }
        rejects { dao.insert(row.copy(thumbnailMediaId = null)) }
        rejects { dao.insert(row.copy(thumbnailMediaId = 999999)) }
        rejects { dao.insert(row.copy(thumbnailSourceKey = "m:999999")) }
        rejects { dao.insert(row.copy(thumbnailWidthPx = 0)) }
        rejects { dao.insert(row.copy(thumbnailHeightPx = 200)) }
        rejects { dao.insert(row.copy(thumbnailSha256 = "b".repeat(64))) }
        rejects { dao.insert(row.copy(thumbnailSha256 = "no hash")) }
        rejects { dao.insert(row.copy(payloadKind = "ORIGINAL")) }
        rejects { dao.insert(row.copy(providerId = "")) }
        rejects { dao.insert(row.copy(modelId = "")) }
        rejects { dao.insert(row.copy(latencyMs = -1)) }
        rejects { dao.insert(row.copy(tokenCount = -1)) }
        rejects { dao.insert(row.copy(residency = "UNKNOWN")) }
        val original = db.mediaItemDao().insert(db.mediaItemDao().observeAll().first().single { it.id == media }.copy(id = 0, mediaKind = "ORIGINAL"))
        rejects { dao.insert(row.copy(thumbnailMediaId = original, thumbnailSourceKey = "m:$original")) }
    }

    @Test fun `ledger retains intent across failures bounded state transitions and source deletion`() = both { db ->
        val dao = db.pendingFileDeletionDao()
        val id = UUID.randomUUID().toString()
        val row = PendingFileDeletionEntity(id, "LIBRARY_THUMBNAILS", "asset.jpg", hash, 123, 100)
        dao.enqueue(row)
        assertEquals(row, dao.getById(id))
        try { dao.enqueue(row.copy(id = UUID.randomUUID().toString())); fail("duplicate path accepted") }
        catch (_: android.database.sqlite.SQLiteConstraintException) { }
        assertEquals(1, dao.recordAttempt(id, 200, "IO_FAILURE", false))
        assertEquals(1, dao.recordAttempt(id, 300, "HASH_MISMATCH", true))
        assertEquals(row.copy(attemptCount = 2, lastAttemptAtEpochMs = 300, lastErrorCode = "HASH_MISMATCH", state = "BLOCKED"), dao.getById(id))
        assertTrue(dao.pending(1).isEmpty())
        rejects { dao.recordAttempt(id, 400, "private/path exception", true) }
        rejects { dao.recordAttempt(id, 400, null, true) }
        dao.retryBlocked(id)
        assertEquals(id, dao.pending(1).single().id)
        val media = thumbnail(db)
        db.openHelper.writableDatabase.execSQL("DELETE FROM media_items WHERE id = $media")
        assertNotNull(dao.getById(id)) // no FK, intent outlives selected media
        assertEquals(1, dao.removeCompleted(id))
        assertNull(dao.getById(id))
        val missing = row.copy(id = UUID.randomUUID().toString(), expectedSha256 = null, expectedSizeBytes = null)
        dao.enqueue(missing)
        assertNull(dao.getById(missing.id)!!.expectedSha256)
    }

    @Test fun `ledger rejects partial identity and malformed initial states`() = both { db ->
        val dao = db.pendingFileDeletionDao()
        val row = PendingFileDeletionEntity(UUID.randomUUID().toString(), "LIBRARY_THUMBNAILS", "asset.jpg", hash, 1, 100)
        rejects { dao.pending(-1) }
        rejects { dao.enqueue(row.copy(id = "not-uuid")) }
        rejects { dao.enqueue(row.copy(expectedSha256 = null)) }
        rejects { dao.enqueue(row.copy(expectedSizeBytes = null)) }
        rejects { dao.enqueue(row.copy(expectedSizeBytes = -1)) }
        rejects { dao.enqueue(row.copy(expectedSha256 = "ABC")) }
        rejects { dao.enqueue(row.copy(state = "BLOCKED")) }
        rejects { dao.enqueue(row.copy(attemptCount = 1)) }
        rejects { dao.enqueue(row.copy(lastErrorCode = "IO_FAILURE")) }
    }

    @Test fun `new rows metadata and frozen provenance survive closing and reopening`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "reopen.db"
        context.deleteDatabase(name)
        fun open() = Room.databaseBuilder(context, Cy01Database::class.java, name).build()
        val source = PhotoSourceEntity(UUID.randomUUID().toString(), protocolPhotoId = 65535,
            observedAtEpochMs = 40, capturedAtEpochMs = 30)
        val ledger = PendingFileDeletionEntity(UUID.randomUUID().toString(), "LIBRARY_THUMBNAILS", "pending.jpg",
            queuedAtEpochMs = 70)
        var utteranceId = 0L
        var correctionId = 0L
        var mediaId = 0L
        var visionId = 0L
        var answerId = 0L
        lateinit var metadata: MomentMetadataEntity
        try {
            open().use { db ->
                utteranceId = raw(db)
                correctionId = db.utteranceCorrectionDao().append(utteranceId, "durable correction", 25)
                answerId = db.assistantTurnDao().insert(turn(utteranceId, correctionId))
                db.photoSourceDao().insert(source)
                mediaId = thumbnail(db, source.id)
                visionId = db.visionTurnDao().insert(vision(mediaId))
                metadata = MomentMetadataEntity("v:$visionId", visionId = visionId, title = "Owner title",
                    pinned = true, createdAtEpochMs = 60, updatedAtEpochMs = 65)
                db.momentMetadataDao().insert(metadata)
                db.pendingFileDeletionDao().enqueue(ledger)
                db.pendingFileDeletionDao().recordAttempt(ledger.id, 80, "IO_FAILURE", true)
            }
            open().use { db ->
                assertEquals("raw café coffee", db.utteranceDao().getById(utteranceId)!!.text)
                assertEquals("durable correction", db.utteranceCorrectionDao().getById(correctionId)!!.correctedText)
                assertEquals(turn(utteranceId, correctionId).copy(id = answerId), db.assistantTurnDao().observeAll().first().single())
                assertEquals(source, db.photoSourceDao().getById(source.id))
                assertEquals(vision(mediaId).copy(id = visionId), db.visionTurnDao().getById(visionId))
                assertEquals(metadata, db.momentMetadataDao().getByKey(metadata.sourceKey))
                assertEquals(ledger.copy(attemptCount = 1, lastAttemptAtEpochMs = 80, lastErrorCode = "IO_FAILURE", state = "BLOCKED"),
                    db.pendingFileDeletionDao().getById(ledger.id))
                oracle.checkIntegrity(db.openHelper.writableDatabase)
            }
        } finally { context.deleteDatabase(name) }
    }
}
