package com.cy01.companion.library

import android.app.Application
import androidx.room.Room
import com.cy01.companion.media.OnePhotoImportState
import com.cy01.data.db.*
import com.cy01.link.MediaSyncState
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Restores last-synced synthetic directory entries/data; not a claim about native power loss. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class ImportedOriginalDurabilityTest {
    @get:Rule val temp = TemporaryFolder()
    private class Crash : Error()
    private class DurableFilesystem(private val base: File) : LibraryDurability {
        private val bytes = mutableMapOf<String, ByteArray>()
        private var directories = emptySet<String>()
        private val entries = mutableMapOf<String, Map<String, ByteArray>>()
        private val roots = listOf("imported_media", "imported_media_cleanup")
        override fun file(channel: FileChannel, file: File) {
            channel.force(true)
            val data = file.readBytes(); bytes[LibraryAssetStore.bytesIdentity(data).hash] = data
        }
        override fun directory(directory: File) {
            if (directory == base) directories = roots.filter { File(base, it).isDirectory }.toSet()
            else entries[directory.name] = directory.listFiles().orEmpty().associate { file ->
                file.name to requireNotNull(bytes[LibraryAssetStore.bytesIdentity(file.readBytes()).hash])
            }
        }
        fun seed(file: File) {
            FileChannel.open(file.toPath(), java.nio.file.StandardOpenOption.WRITE).use { file(it, file) }
            directory(base); directory(file.parentFile!!)
        }
        fun crash() {
            for (name in roots) {
                val dir = File(base, name)
                dir.listFiles().orEmpty().forEach { check(it.parentFile == dir && it.isFile); Files.delete(it.toPath()) }
                if (name !in directories) { if (dir.exists()) Files.delete(dir.toPath()) }
                else {
                    if (!dir.exists()) check(dir.mkdir())
                    entries[name].orEmpty().forEach { (name, data) -> File(dir, name).writeBytes(data) }
                }
            }
        }
    }
    private suspend fun database() = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), Cy01Database::class.java)
        .build().also { it.utteranceDao().getById(1) }
    private val syncs = listOf("CREATE_IMPORTED_MEDIA_CLEANUP", "DELETE_FILE", "DELETE_DESTINATION", "DELETE_SOURCE",
        "UNLINK", "CLEANUP_PARENT", "CLEANUP_ORIGINALS", "CLEANUP_QUARANTINE")

    @Test fun `OS crashes around every durability barrier retain ledger ownership or complete durable deletion`() = runBlocking {
        val points = syncs.flatMap { listOf("BEFORE_${it}_SYNC", "AFTER_${it}_SYNC") } +
            listOf("BEFORE_DELETE_LEDGER_ENQUEUE", "AFTER_DELETE_LEDGER_ENQUEUE", "BEFORE_COMMIT", "AFTER_COMMIT",
                "AFTER_RENAME", "AFTER_UNLINK", "BEFORE_LEDGER_RETIRE", "AFTER_LEDGER_RETIRE")
        for (point in points) {
            val db = database()
            try {
                val base = temp.newFolder(); val disk = DurableFilesystem(base)
                val assets = LibraryAssetStore(base, disk)
                var hit = false
                val fault: (String) -> Unit = { if (it == point) { hit = true; throw Crash() } }
                val store = ImportedOriginalStore(base, assets.coordinator,
                    { OriginalImportActivity(MediaSyncState.Idle, OnePhotoImportState.Ready) }, disk, fault)
                store.originals.mkdir()
                val file = File(store.originals, "owner.jpg").apply { writeText("only owner copy") }; disk.seed(file)
                val id = db.mediaItemDao().insert(MediaItemEntity(localUri = file.toURI().toString(), mimeType = "image/jpeg",
                    capturedAtEpochMs = 1, captureOrigin = "CAPTURED_PHOTO", residency = "ON_DEVICE_ONLY"))
                val cleanup = LocalFileDeletionReconciler({ db }, assets, checkpoint = fault, originals = store)
                val repo = OriginalDeletionRepository({ db }, store, cleanup, checkpoint = fault)
                try { repo.delete(repo.preview(OriginalSelection(file.toURI().toString(), id))); fail(point) }
                catch (_: Crash) { }
                assertTrue(point, hit); disk.crash()
                val recovery = ImportedOriginalStore(base, assets.coordinator,
                    { OriginalImportActivity(MediaSyncState.Idle, OnePhotoImportState.Ready) }, disk)
                val reconciler = LocalFileDeletionReconciler({ db }, assets, originals = recovery)
                reconciler.reconcile()
                val rows = db.pendingFileDeletionDao().observeAll().first()
                reconciler.reconcile(); assertEquals(rows, db.pendingFileDeletionDao().observeAll().first())
                val surviving = recovery.originals.listFiles().orEmpty().toList() + recovery.quarantine.listFiles().orEmpty().toList()
                assertTrue(surviving.all { it.readText() == "only owner copy" })
                if (db.mediaItemDao().getById(id) != null) {
                    assertEquals("only owner copy", file.readText()); assertTrue(rows.isEmpty())
                } else if (rows.isEmpty()) assertTrue(point, surviving.isEmpty())
                else {
                    assertEquals("BLOCKED", rows.single().state)
                    assertTrue(point, surviving.isNotEmpty())
                    assertTrue(surviving.all { it.name == rows.single().relativePath || it.name == "${rows.single().id}.deleted" })
                }
            } finally { db.close() }
        }
    }

    @Test fun `failed directory or data sync never retires recovery ledger even after visible unlink`() = runBlocking {
        for (stage in syncs) {
            val db = database()
            try {
                val base = temp.newFolder(); val disk = DurableFilesystem(base)
                val assets = LibraryAssetStore(base, disk)
                val store = ImportedOriginalStore(base, assets.coordinator,
                    { OriginalImportActivity(MediaSyncState.Idle, OnePhotoImportState.Ready) }, disk,
                    { if (it == "BEFORE_${stage}_SYNC") throw IOException("SYNC_REFUSED") })
                store.originals.mkdir()
                val file = File(store.originals, "owner.jpg").apply { writeText("owner") }; disk.seed(file)
                val cleanup = LocalFileDeletionReconciler({ db }, assets, originals = store)
                val repo = OriginalDeletionRepository({ db }, store, cleanup)
                assertFalse(stage, repo.delete(repo.preview(OriginalSelection(file.toURI().toString(), null))))
                assertEquals(1, db.pendingFileDeletionDao().observeAll().first().size)
                disk.crash()
                val recovered = ImportedOriginalStore(base, assets.coordinator,
                    { OriginalImportActivity(MediaSyncState.Idle, OnePhotoImportState.Ready) }, disk)
                LocalFileDeletionReconciler({ db }, assets, originals = recovered).reconcile()
                val rows = db.pendingFileDeletionDao().observeAll().first()
                assertTrue(rows.isEmpty() || rows.single().state == "BLOCKED")
            } finally { db.close() }
        }
    }
}
