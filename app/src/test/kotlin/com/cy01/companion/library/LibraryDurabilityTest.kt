package com.cy01.companion.library

import android.app.Application
import android.graphics.Bitmap
import androidx.room.Room
import com.cy01.ai.*
import com.cy01.data.db.Cy01Database
import com.cy01.model.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Models OS recovery from the last synced namespace/data, not merely an Error on a live filesystem. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class LibraryDurabilityTest {
    @get:Rule val temp = TemporaryFolder()
    private class Crash : Error()

    private class DurableFilesystem(private val base: File) : LibraryDurability {
        private val data = mutableMapOf<String, ByteArray>()
        private var directories = emptySet<String>()
        private val entries = mutableMapOf<String, Map<String, ByteArray>>()
        val events = mutableListOf<String>()
        override fun file(channel: FileChannel, file: File) {
            channel.force(true)
            val bytes = file.readBytes()
            data[LibraryAssetStore.bytesIdentity(bytes).hash] = bytes
            events += "file:${file.parentFile!!.name}"
        }
        override fun directory(directory: File) {
            if (directory == base) {
                directories = listOf("library_photos", "library_cleanup").filter { File(base, it).isDirectory }.toSet()
            } else {
                entries[directory.name] = directory.listFiles().orEmpty().associate { file ->
                    val hash = LibraryAssetStore.bytesIdentity(file.readBytes()).hash
                    file.name to requireNotNull(data[hash]) { "Namespace synced before file data" }.copyOf()
                }
            }
            events += "directory:${directory.name}"
        }
        fun crash() {
            // Restore only these synthetic, dedicated direct children. Never recursively delete.
            for (name in listOf("library_photos", "library_cleanup")) {
                val dir = File(base, name)
                dir.listFiles().orEmpty().forEach { file ->
                    check(file.parentFile == dir && file.isFile)
                    Files.delete(file.toPath())
                }
                if (name !in directories) {
                    if (dir.exists()) Files.delete(dir.toPath())
                } else {
                    if (!dir.exists()) check(dir.mkdir())
                    entries[name].orEmpty().forEach { (name, bytes) -> File(dir, name).writeBytes(bytes) }
                }
            }
        }
    }

    private suspend fun database(): Cy01Database = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), Cy01Database::class.java).build().also { it.utteranceDao().getById(1) }
    private fun photo(): ImageRef {
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 80, out)
        return ImageRef(out.toByteArray(), "image/jpeg", Provenance(CaptureOrigin.CAPTURED_PHOTO, 1))
    }
    private suspend fun save(repository: LibraryMutationRepository) = repository.saveVision(17, photo(), "prompt",
        VisionResponse("answer", AiProvenance("actual", "model", 3, Residency.CLOUD_ALLOWED)), 2, 3)

    private suspend fun assertTracked(db: Cy01Database, assets: LibraryAssetStore) {
        val rows = db.pendingFileDeletionDao().observeAll().first()
        val media = db.mediaItemDao().references()
        for (item in media) {
            val file = File(java.net.URI(item.localUri))
            assertTrue("Committed photo must survive OS recovery", file.isFile)
            assertEquals(item.sha256, LibraryAssetStore.bytesIdentity(file.readBytes()).hash)
        }
        for (file in assets.photos.listFiles().orEmpty()) {
            assertTrue("No untracked source bytes", media.any { File(java.net.URI(it.localUri)) == file } ||
                rows.any { it.relativePath == file.name })
        }
        for (file in assets.quarantine.listFiles().orEmpty()) {
            assertTrue("No untracked quarantine bytes", rows.any { "${it.id}.jpg" == file.name })
        }
    }

    @Test fun `OS crashes around every save fsync and ledger step recover the last durable state`() = runBlocking {
        val syncs = listOf("CREATE_LIBRARY_PHOTOS", "CREATE_LIBRARY_CLEANUP", "SAVE_FILE", "SAVE_TEMP_ENTRY",
            "SAVE_DESTINATION", "SAVE_SOURCE")
        val points = syncs.flatMap { listOf("BEFORE_${it}_SYNC", "AFTER_${it}_SYNC") } +
            listOf("BEFORE_RESERVATION", "AFTER_RESERVATION", "BEFORE_SAVE_LEDGER_RETIRE", "AFTER_SAVE_LEDGER_RETIRE",
                "BEFORE_SAVE_COMMIT", "AFTER_SAVE_COMMIT")
        for (point in points) {
            val db = database()
            try {
                val base = temp.newFolder(); val disk = DurableFilesystem(base)
                var hit = false
                val fault: (String) -> Unit = { if (it == point) { hit = true; throw Crash() } }
                val assets = LibraryAssetStore(base, disk, fault)
                val repo = LibraryMutationRepository({ db }, assets, LocalFileDeletionReconciler({ db }, assets), checkpoint = fault)
                try { save(repo); fail("Missing checkpoint $point") } catch (_: Crash) { }
                assertTrue(point, hit)
                disk.crash()
                assertTracked(db, assets)
                val recovery = LibraryAssetStore(base, disk)
                val cleanup = LocalFileDeletionReconciler({ db }, recovery)
                cleanup.reconcile()
                val after = db.pendingFileDeletionDao().observeAll().first()
                cleanup.reconcile()
                assertEquals("Deterministic retry at $point", after, db.pendingFileDeletionDao().observeAll().first())
                assertTracked(db, recovery)
                assertTrue(after.all { it.state == "BLOCKED" }) // Both durable names intentionally block ambiguity.
            } finally { db.close() }
        }
    }

    @Test fun `OS crashes around every delete fsync and ledger step never lose recovery ownership`() = runBlocking {
        val syncs = listOf("CREATE_LIBRARY_CLEANUP", "DELETE_FILE", "DELETE_DESTINATION", "DELETE_SOURCE", "UNLINK",
            "CLEANUP_PARENT", "CLEANUP_PHOTOS", "CLEANUP_QUARANTINE")
        val points = syncs.flatMap { listOf("BEFORE_${it}_SYNC", "AFTER_${it}_SYNC") } +
            listOf("BEFORE_DELETE_LEDGER_ENQUEUE", "AFTER_DELETE_LEDGER_ENQUEUE",
                "BEFORE_COMMIT", "AFTER_COMMIT", "BEFORE_LEDGER_RETIRE", "AFTER_LEDGER_RETIRE")
        for (point in points) {
            val db = database()
            try {
                val base = temp.newFolder(); val disk = DurableFilesystem(base)
                val original = LibraryAssetStore(base, disk)
                val seed = LibraryMutationRepository({ db }, original, LocalFileDeletionReconciler({ db }, original))
                val turn = db.visionTurnDao().getById(save(seed))!!
                var hit = false
                val fault: (String) -> Unit = { if (it == point) { hit = true; throw Crash() } }
                val assets = LibraryAssetStore(base, disk, fault)
                val cleanup = LocalFileDeletionReconciler({ db }, assets, checkpoint = fault)
                val repo = LibraryMutationRepository({ db }, assets, cleanup, checkpoint = fault)
                try { repo.delete(repo.preview("m:${turn.thumbnailMediaId}")); fail("Missing checkpoint $point") }
                catch (_: Crash) { }
                assertTrue(point, hit)
                disk.crash(); assertTracked(db, assets)
                val recovery = LibraryAssetStore(base, disk)
                val reconciler = LocalFileDeletionReconciler({ db }, recovery)
                reconciler.reconcile()
                val after = db.pendingFileDeletionDao().observeAll().first()
                reconciler.reconcile()
                assertEquals(after, db.pendingFileDeletionDao().observeAll().first())
                assertTracked(db, recovery)
                assertTrue(after.all { it.state == "BLOCKED" })
            } finally { db.close() }
        }
    }

    @Test fun `failed save fsync at each barrier retains reservation and publishes no answer`() = runBlocking {
        for (stage in listOf("CREATE_LIBRARY_PHOTOS", "CREATE_LIBRARY_CLEANUP", "SAVE_FILE", "SAVE_TEMP_ENTRY",
            "SAVE_DESTINATION", "SAVE_SOURCE")) {
            val db = database()
            try {
                val base = temp.newFolder(); val disk = DurableFilesystem(base)
                val assets = LibraryAssetStore(base, disk, { if (it == "BEFORE_${stage}_SYNC") throw IOException("SYNC_FAILED") })
                val repo = LibraryMutationRepository({ db }, assets, LocalFileDeletionReconciler({ db }, assets))
                try { save(repo); fail(stage) } catch (_: IOException) { }
                assertTrue(db.visionTurnDao().recent(500).isEmpty())
                assertEquals(1, db.pendingFileDeletionDao().observeAll().first().size)
                disk.crash(); assertTracked(db, assets)
                val restored = LibraryAssetStore(base, disk)
                LocalFileDeletionReconciler({ db }, restored).reconcile(); assertTracked(db, restored)
            } finally { db.close() }
        }
    }

    @Test fun `failed delete fsync at each barrier retains ledger including visible missing-file retry`() = runBlocking {
        for (stage in listOf("CREATE_LIBRARY_CLEANUP", "DELETE_FILE", "DELETE_DESTINATION", "DELETE_SOURCE", "UNLINK",
            "CLEANUP_PARENT", "CLEANUP_PHOTOS", "CLEANUP_QUARANTINE")) {
            val db = database()
            try {
                val base = temp.newFolder(); val disk = DurableFilesystem(base)
                val original = LibraryAssetStore(base, disk)
                val seed = LibraryMutationRepository({ db }, original, LocalFileDeletionReconciler({ db }, original))
                val turn = db.visionTurnDao().getById(save(seed))!!
                val assets = LibraryAssetStore(base, disk, { if (it == "BEFORE_${stage}_SYNC") throw IOException("SYNC_FAILED") })
                val repo = LibraryMutationRepository({ db }, assets, LocalFileDeletionReconciler({ db }, assets))
                repo.delete(repo.preview("m:${turn.thumbnailMediaId}"))
                assertEquals(1, db.pendingFileDeletionDao().observeAll().first().size)
                disk.crash(); assertTracked(db, assets)
                val restored = LibraryAssetStore(base, disk)
                LocalFileDeletionReconciler({ db }, restored).reconcile(); assertTracked(db, restored)
            } finally { db.close() }
        }
    }
}
