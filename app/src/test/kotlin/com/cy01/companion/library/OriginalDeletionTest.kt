package com.cy01.companion.library

import android.app.Application
import androidx.room.Room
import com.cy01.companion.media.OnePhotoImportState
import com.cy01.companion.media.PhotoDetails
import com.cy01.data.db.*
import com.cy01.link.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Only synthetic unencrypted Room, synthetic bytes and in-memory HTTP; no real DB or network. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class OriginalDeletionTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: Cy01Database
    private lateinit var assets: LibraryAssetStore
    private lateinit var originals: ImportedOriginalStore
    private lateinit var cleanup: LocalFileDeletionReconciler
    private lateinit var repository: OriginalDeletionRepository
    private var activity = OriginalImportActivity(MediaSyncState.Idle, OnePhotoImportState.Ready)
    private var refreshes = 0
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), Cy01Database::class.java).build()
        runBlocking { db.utteranceDao().getById(1) }
        assets = LibraryAssetStore(temp.newFolder(), ProcessTestDurability)
        originals = store()
        cleanup = reconciler()
        repository = repository()
    }
    @After fun close() { db.close() }
    private fun store(before: (String) -> Unit = {}) = ImportedOriginalStore(assets.photos.parentFile!!,
        assets.coordinator, { activity }, ProcessTestDurability, beforeOperation = before)
    private fun reconciler(store: ImportedOriginalStore = originals, checkpoint: (String) -> Unit = {}) =
        LocalFileDeletionReconciler({ db }, assets, checkpoint = checkpoint, originals = store)
    private fun repository(store: ImportedOriginalStore = originals, cleanup: LocalFileDeletionReconciler = this.cleanup,
        checkpoint: (String) -> Unit = {}) = OriginalDeletionRepository({ db }, store, cleanup,
        refreshLocalItems = { refreshes++ }, checkpoint = checkpoint)
    private fun file(name: String = "owner.jpg", contents: String = "original bytes"): File {
        originals.originals.mkdirs()
        return File(originals.originals, name).apply { writeText(contents) }
    }
    private suspend fun record(file: File) = db.mediaItemDao().insert(MediaItemEntity(localUri = file.toURI().toString(),
        mimeType = "image/jpeg", capturedAtEpochMs = 1, captureOrigin = "CAPTURED_PHOTO", residency = "ON_DEVICE_ONLY",
        mediaKind = "ORIGINAL", sizeBytes = file.length()))
    private fun selection(file: File, id: Long? = null) = OriginalSelection(file.toURI().toString(), id)
    private suspend fun pending() = db.pendingFileDeletionDao().observeAll().first()
    private suspend fun refused(message: String? = null, action: suspend () -> Unit) {
        try { action(); fail("Expected refusal") } catch (failure: Exception) {
            if (message != null) assertTrue(failure.message.orEmpty(), failure.message.orEmpty().contains(message))
        }
    }

    @Test fun `each active import state refuses preview and stale confirmation below UI`() = runBlocking {
        val file = file(); val id = record(file)
        val selected = selection(file, id)
        val preview = repository.preview(selected)
        val states = listOf(MediaSyncState.Connecting, MediaSyncState.Listing, MediaSyncState.AwaitingSelection(emptyList()),
            MediaSyncState.Cancelling, MediaSyncState.Transferring("owner.jpg", 0, 1)).map { activity.copy(sync = it) } +
            listOf(activity.copy(onePhoto = OnePhotoImportState.Running), activity.copy(busy = true),
                activity.copy(checking = true), activity.copy(permissionPending = true))
        for (state in states) {
            activity = state
            assertTrue(repository.unavailableReason(selected)!!.contains("Importing"))
            refused("Importing") { repository.delete(preview) }
            assertEquals("original bytes", file.readText())
            assertNotNull(db.mediaItemDao().getById(id)); assertTrue(pending().isEmpty())
        }
    }

    @Test fun `terminal import states allow other files but retained savedPhoto always refuses`() = runBlocking {
        val file = file(); val selected = selection(file)
        val other = PhotoDetails(File(originals.originals, "other.jpg"), 1, 1, 1, "hash")
        for (sync in listOf(MediaSyncState.Idle, MediaSyncState.Completed(1), MediaSyncState.Failed("test"))) {
            for (state in listOf(OnePhotoImportState.Ready, OnePhotoImportState.Finished(other), OnePhotoImportState.Failed("test"),
                OnePhotoImportState.Canceled(), OnePhotoImportState.ListingMismatch(), OnePhotoImportState.TransportUnresponsive(other))) {
                activity = OriginalImportActivity(sync, state, savedPhoto = other.file)
                assertNull(repository.unavailableReason(selected))
            }
        }
        val preview = repository.preview(selected)
        activity = activity.copy(savedPhoto = file)
        assertTrue(repository.unavailableReason(selected)!!.contains("visible import result"))
        refused("visible import result") { repository.delete(preview) }
        assertTrue(file.isFile); assertTrue(pending().isEmpty())
    }

    @Test fun `indexed deletion removes only selected record and file while answers and small copies stay`() = runBlocking {
        val file = file(); val selectedId = record(file)
        val sibling = file("sibling.jpg"); val siblingId = record(sibling)
        assets.photos.mkdir()
        val small = File(assets.photos, "00000000-0000-0000-0000-000000000001.jpg").apply { writeText("small bytes") }
        val smallIdentity = LibraryAssetStore.bytesIdentity(small.readBytes())
        val smallId = db.mediaItemDao().insert(MediaItemEntity(localUri = small.toURI().toString(), mimeType = "image/jpeg",
            capturedAtEpochMs = 1, captureOrigin = "CAPTURED_PHOTO", residency = "ON_DEVICE_ONLY", mediaKind = "THUMBNAIL",
            sha256 = smallIdentity.hash, widthPx = 1, heightPx = 1, sizeBytes = smallIdentity.size))
        val answer = db.visionTurnDao().insert(VisionTurnEntity(thumbnailMediaId = smallId, thumbnailSourceKey = "m:$smallId",
            thumbnailSha256 = smallIdentity.hash, thumbnailWidthPx = 1, thumbnailHeightPx = 1,
            prompt = "kept prompt", responseText = "kept answer", requestedAtEpochMs = 2, createdAtEpochMs = 3,
            providerId = "synthetic", modelId = "synthetic", latencyMs = 1, residency = "ON_DEVICE_ONLY"))
        assertTrue(repository.delete(repository.preview(selection(file, selectedId))))
        assertFalse(file.exists()); assertNull(db.mediaItemDao().getById(selectedId))
        assertNotNull(db.mediaItemDao().getById(siblingId)); assertEquals("original bytes", sibling.readText())
        assertEquals("small bytes", small.readText()); assertNotNull(db.mediaItemDao().getById(smallId))
        assertEquals("kept answer", db.visionTurnDao().getById(answer)!!.responseText)
        assertTrue(pending().isEmpty()); assertEquals(1, refreshes)
    }

    @Test fun `record deletion keeps original and unindexed original deletion leaves every other row intact`() = runBlocking {
        val file = file(); val id = record(file)
        val mutations = LibraryMutationRepository({ db }, assets, cleanup)
        mutations.delete(mutations.preview("m:$id"))
        assertEquals("original bytes", file.readText()); assertNull(db.mediaItemDao().getById(id))
        val siblingId = record(file("sibling.jpg"))
        val baseline = db.mediaItemDao().references()
        assertTrue(repository.delete(repository.preview(selection(file))))
        assertFalse(file.exists()); assertEquals(baseline, db.mediaItemDao().references())
        assertNotNull(db.mediaItemDao().getById(siblingId)); assertTrue(pending().isEmpty())
    }

    @Test fun `duplicate legacy aliases shared after preview and ambiguous references all refuse`() = runBlocking {
        val file = file(); val id = record(file)
        val selected = selection(file, id)
        val preview = repository.preview(selected)
        val duplicate = db.mediaItemDao().insert(db.mediaItemDao().getById(id)!!.copy(id = 0, localUri = file.path))
        refused("Shared") { repository.preview(selected) }
        refused("Shared") { repository.delete(preview) }
        refused("Shared") { repository.preview(selection(file)) }
        db.mediaItemDao().deleteLibraryItem(duplicate)
        db.mediaItemDao().insert(db.mediaItemDao().getById(id)!!.copy(id = 0, localUri = "content://unknown/reference"))
        refused("Shared") { repository.delete(preview) }
        assertEquals("original bytes", file.readText()); assertTrue(pending().isEmpty())
    }

    @Test fun `changed same-size bytes or source row refuse with a new preview reason`() = runBlocking {
        val file = file(contents = "before"); val id = record(file)
        var preview = repository.preview(selection(file, id))
        file.writeText("after!")
        refused("Item changed; confirm a new preview") { repository.delete(preview) }
        assertEquals("after!", file.readText()); assertNotNull(db.mediaItemDao().getById(id))
        preview = repository.preview(selection(file, id))
        db.mediaItemDao().deleteLibraryItem(id)
        refused("Item changed; confirm a new preview") { repository.delete(preview) }
        assertEquals("after!", file.readText()); assertTrue(pending().isEmpty())
    }

    private class Crash : Error()
    @Test fun `deleting another Library record never runs an original ledger even when pending`() = runBlocking {
        val original = file()
        val crashing = repository(checkpoint = { if (it == "AFTER_COMMIT") throw Crash() })
        try { crashing.delete(crashing.preview(selection(original))) } catch (_: Crash) { }
        assertEquals(1, pending().size)
        val sibling = file("sibling.jpg"); val id = record(sibling)
        val mutations = LibraryMutationRepository({ db }, assets, cleanup)
        mutations.delete(mutations.preview("m:$id"))
        assertEquals("original bytes", original.readText()); assertEquals("original bytes", sibling.readText())
        assertEquals(1, pending().size); assertNull(db.mediaItemDao().getById(id))
    }

    @Test fun `crashes at every ledger rename unlink retirement checkpoint resume exactly once`() = runBlocking {
        for (point in listOf("AFTER_DELETE_LEDGER_ENQUEUE", "BEFORE_COMMIT", "AFTER_COMMIT", "AFTER_RENAME",
            "AFTER_UNLINK", "BEFORE_LEDGER_RETIRE", "AFTER_LEDGER_RETIRE")) {
            val file = file("$point.jpg"); val id = record(file)
            val fault: (String) -> Unit = { if (it == point) throw Crash() }
            val crashingCleanup = reconciler(checkpoint = fault)
            val crashing = repository(cleanup = crashingCleanup, checkpoint = fault)
            try { crashing.delete(crashing.preview(selection(file, id))); fail("Checkpoint $point absent") } catch (_: Crash) { }
            if (point in listOf("AFTER_DELETE_LEDGER_ENQUEUE", "BEFORE_COMMIT")) {
                assertNotNull(db.mediaItemDao().getById(id)); assertTrue(file.isFile); assertTrue(pending().isEmpty())
                repository.delete(repository.preview(selection(file, id)))
            } else {
                assertNull(db.mediaItemDao().getById(id))
                cleanup.reconcile(); cleanup.reconcile()
            }
            assertFalse(point, file.exists()); assertTrue(point, pending().isEmpty())
            assertTrue(originals.quarantine.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun `changed source or quarantine after crash blocks recovery without deleting replacement`() = runBlocking {
        for (point in listOf("AFTER_COMMIT", "AFTER_RENAME")) {
            val file = file("$point.jpg"); val id = record(file)
            val fault: (String) -> Unit = { if (it == point) throw Crash() }
            val crashing = repository(cleanup = reconciler(checkpoint = fault), checkpoint = fault)
            try { crashing.delete(crashing.preview(selection(file, id))) } catch (_: Crash) { }
            val row = pending().single { it.relativePath == file.name }
            val replacement = if (point == "AFTER_COMMIT") file else originals.cleanupFile(row.id)
            replacement.writeText("replacement bytes")
            cleanup.reconcile(); cleanup.reconcile()
            assertEquals("replacement bytes", replacement.readText())
            assertEquals("BLOCKED", db.pendingFileDeletionDao().getById(row.id)!!.state)
        }
    }

    @Test fun `changed file at rename sync or unlink boundary is revalidated and never removed`() = runBlocking {
        for (stage in listOf("RENAME", "AFTER_DELETE_FILE_SYNC", "UNLINK")) {
            val file = file("$stage.jpg")
            val selected = repository.preview(selection(file))
            var replacement: File? = null
            val replace: () -> Unit = {
                replacement = if (stage == "UNLINK") originals.quarantine.listFiles()!!.single() else file
                replacement!!.writeText("boundary replacement")
            }
            val controlled = ImportedOriginalStore(assets.photos.parentFile!!, assets.coordinator, { activity },
                ProcessTestDurability, checkpoint = { if (it == stage) replace() },
                beforeOperation = { if (it == stage) replace() })
            assertFalse(repository(controlled, reconciler(controlled)).delete(selected))
            assertEquals("boundary replacement", replacement!!.readText())
            assertEquals("BLOCKED", pending().single { it.relativePath == file.name }.state)
        }
    }

    @Test fun `successful startup or explicit recovery refreshes importer scan once after retiring original ledger`() = runBlocking {
        val file = file()
        val crashing = repository(checkpoint = { if (it == "AFTER_COMMIT") throw Crash() })
        try { crashing.delete(crashing.preview(selection(file))) } catch (_: Crash) { }
        var scans = 0
        val recovery = LocalFileDeletionReconciler({ db }, assets, originals = originals, onOriginalCleanup = { scans++ })
        recovery.reconcile(); recovery.reconcile()
        assertEquals(1, scans); assertFalse(file.exists()); assertTrue(pending().isEmpty())
    }

    @Test fun `unavailable or closed database causes no file action including recovery`() = runBlocking {
        val file = file(); val id = record(file)
        val selected = selection(file, id); val preview = repository.preview(selected)
        val unavailableCleanup = LocalFileDeletionReconciler({ null }, assets, originals = originals)
        val unavailable = OriginalDeletionRepository({ null }, originals, unavailableCleanup)
        refused("Encrypted storage unavailable") { unavailable.delete(preview) }
        val crashing = repository(checkpoint = { if (it == "AFTER_COMMIT") throw Crash() })
        try { crashing.delete(preview) } catch (_: Crash) { }
        unavailableCleanup.reconcile(); assertEquals("original bytes", file.readText())
        db.close()
        refused { cleanup.reconcile() }
        refused("Encrypted storage unavailable") { repository.preview(selected) }
        assertEquals("original bytes", file.readText()); assertFalse(originals.quarantine.exists())
    }

    @Test fun `pending original is hidden from file scan and recovery never spends retries while importing`() = runBlocking {
        val file = file(); val preview = repository.preview(selection(file))
        val crashing = repository(checkpoint = { if (it == "AFTER_COMMIT") throw Crash() })
        try { crashing.delete(preview) } catch (_: Crash) { }
        activity = activity.copy(sync = MediaSyncState.Listing)
        repeat(5) { cleanup.reconcile() }
        assertEquals(0, pending().single().attemptCount); assertEquals("original bytes", file.readText())
        val library = LibraryRepository(flowOf(LibrarySources.from(db)), flowOf(emptyList()), originals.originals,
            mutations = LibraryMutationRepository({ db }, assets, cleanup), originalDeletions = repository)
        val read = library.observe().first { it is LibraryRead.Ready } as LibraryRead.Ready
        assertTrue(read.items.isEmpty())
        activity = activity.copy(sync = MediaSyncState.Idle)
        cleanup.reconcile(); assertFalse(file.exists()); assertTrue(pending().isEmpty())
    }

    private fun http(verify: suspend (java.net.URI) -> Unit, downloaded: CompletableDeferred<Unit>) =
        HttpMediaSyncService(originals.originals, commitLock = assets.coordinator,
            connectionFactory = { _, url -> object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getContentLengthLong() = 14L
                override fun getInputStream() = object : java.io.ByteArrayInputStream("imported bytes".toByteArray()) {
                    override fun close() { super.close(); downloaded.complete(Unit) }
                }
            } }, onFileCommitted = verify)

    @Test fun `different-name delete waits for full importer verification under the shared guard`() = runBlocking {
        val old = file(); val preview = repository.preview(selection(old))
        val verifying = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        val downloaded = CompletableDeferred<Unit>()
        val service = http({ uri ->
            verifying.complete(Unit); finish.await()
            assertEquals("imported bytes", File(uri).readText()); assertEquals("original bytes", old.readText())
        }, downloaded)
        val fetch = async { service.fetch(TransferSession("127.0.0.1"), RemoteMediaItem("different.jpg", null)) }
        withTimeout(10000) { verifying.await() }
        val attempted = CompletableDeferred<Unit>()
        val delete = async(start = CoroutineStart.UNDISPATCHED) { attempted.complete(Unit); repository.delete(preview) }
        attempted.await()
        assertFalse(delete.isCompleted); assertTrue(old.isFile)
        finish.complete(Unit)
        assertTrue(withTimeout(10000) { fetch.await() }.isSuccess)
        assertTrue(withTimeout(10000) { delete.await() })
        assertFalse(old.exists()); assertEquals("imported bytes", File(originals.originals, "different.jpg").readText())
    }

    @Test fun `same-name import downloads while delete holds guard but commits only after unlink and retirement`() = runBlocking {
        val old = file(); val preview = repository.preview(selection(old))
        val atUnlink = CompletableDeferred<Unit>(); val finish = CountDownLatch(1)
        val controlled = store { if (it == "UNLINK") {
            atUnlink.complete(Unit); check(finish.await(10, TimeUnit.SECONDS))
        } }
        val controlledRepo = repository(controlled, reconciler(controlled))
        val delete = async(Dispatchers.IO) { controlledRepo.delete(preview) }
        withTimeout(10000) { atUnlink.await() }
        assertFalse(old.exists())
        val downloaded = CompletableDeferred<Unit>()
        val service = http({ assertTrue(pending().isEmpty()); assertFalse(delete.isCancelled) }, downloaded)
        val fetch = async { service.fetch(TransferSession("127.0.0.1"), RemoteMediaItem(old.name, null)) }
        try {
            withTimeout(10000) { downloaded.await() }
            assertFalse(fetch.isCompleted); assertFalse(old.exists())
        } finally { finish.countDown() }
        assertTrue(withTimeout(10000) { delete.await() })
        assertTrue(withTimeout(10000) { fetch.await() }.isSuccess)
        assertEquals("imported bytes", old.readText()); assertTrue(pending().isEmpty())
    }
}
