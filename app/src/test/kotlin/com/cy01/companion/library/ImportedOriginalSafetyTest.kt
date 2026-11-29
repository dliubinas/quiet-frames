package com.cy01.companion.library

import com.cy01.companion.media.OnePhotoImportState
import com.cy01.link.HttpMediaSyncService
import com.cy01.link.MediaSyncState
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class ImportedOriginalSafetyTest {
    @get:Rule val temp = TemporaryFolder()
    private fun store(base: File) = ImportedOriginalStore(base, Mutex(),
        { OriginalImportActivity(MediaSyncState.Idle, OnePhotoImportState.Ready) }, ProcessTestDurability)
    private fun refuses(block: () -> Unit) {
        try { block(); fail("Unsafe path was accepted") } catch (_: Exception) { }
    }

    @Test fun `traversal separators absolute URI tmp and importer temporary names never grant authority`() {
        val store = store(temp.root)
        for (name in listOf("../owner.jpg", "..", ".", "/owner.jpg", "C:\\owner.jpg", "\\\\server\\owner.jpg",
            "sub/owner.jpg", "sub\\owner.jpg", "file:///owner.jpg", "content://owner.jpg", "import-123.tmp",
            "owner.TMP", "owner.jpg.tmp", "owner.jpg\u0000", "cy01.db", "keys", "models", "traces")) {
            refuses { store.resolve(name) }
        }
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun `outside files including missing outside files and nested files are refused untouched`() {
        val base = temp.newFolder(); val store = store(base)
        val outside = File(temp.newFolder(), "owner.jpg").apply { writeText("outside bytes") }
        assertNull(store.relative(outside.path)); assertNull(store.relative(outside.toURI().toString()))
        refuses { store.identity(outside) }
        refuses { store.identity(File(outside.parentFile, "missing.jpg")) }
        val nested = File(store.originals, "nested").apply { mkdirs() }
        val kept = File(nested, "owner.jpg").apply { writeText("nested bytes") }
        assertNull(store.relative(kept.path)); refuses { store.identity(kept) }
        assertEquals("outside bytes", outside.readText()); assertEquals("nested bytes", kept.readText())
    }

    @Test fun `nonregular file and oversize original refuse while files above small-photo cap are supported`() {
        val store = store(temp.root); store.originals.mkdir()
        val directory = File(store.originals, "directory.jpg").apply { mkdir() }
        val child = File(directory, "keep").apply { writeText("kept") }
        refuses { store.resolve(directory.name) }
        assertEquals("kept", child.readText())
        val large = File(store.originals, "large.jpg")
        RandomAccessFile(large, "rw").use { it.setLength(HttpMediaSyncService.MAX_FILE_BYTES + 1) }
        refuses { store.identity(store.resolve(large.name)) }
        assertEquals(HttpMediaSyncService.MAX_FILE_BYTES + 1, large.length())
        val supported = File(store.originals, "supported.jpg")
        RandomAccessFile(supported, "rw").use { it.setLength(LibraryAssetStore.MAX_PHOTO_BYTES + 1L) }
        assertEquals(supported.length(), store.identity(store.resolve(supported.name))!!.size)
        // The small-photo root keeps its original independent constraints.
        refuses { LibraryAssetStore(temp.root).resolve(supported.name) }
    }

    @Test fun `file symlink is refused if this host permits creating it`() {
        val store = store(temp.root); store.originals.mkdir()
        val outside = File(temp.newFolder(), "outside.jpg").apply { writeText("kept outside") }
        val link = File(store.originals, "linked.jpg")
        try { Files.createSymbolicLink(link.toPath(), outside.toPath()) }
        catch (failure: Exception) { Assume.assumeNoException("host cannot create file symlinks", failure) }
        try {
            refuses { store.resolve(link.name) }; assertNull(store.relative(link.path))
            refuses { store.identity(link) }; assertEquals("kept outside", outside.readText())
        } finally { Files.delete(link.toPath()) }
    }

    @Test fun `directory symlink is refused if this host permits creating it`() {
        val base = temp.newFolder(); val store = store(base)
        val outside = temp.newFolder(); val kept = File(outside, "owner.jpg").apply { writeText("outside") }
        try { Files.createSymbolicLink(store.originals.toPath(), outside.toPath()) }
        catch (failure: Exception) { Assume.assumeNoException("host cannot create directory symlinks", failure) }
        try {
            assertFalse(store.available()); refuses { store.resolve(kept.name) }
            assertEquals("outside", kept.readText())
        } finally { Files.delete(store.originals.toPath()) }
    }

    private fun junction(link: File, target: File) {
        val process = ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.path, target.path).redirectErrorStream(true).start()
        val diagnostic = process.inputStream.bufferedReader().readText()
        assertEquals(diagnostic, 0, process.waitFor())
    }

    @Test fun `Windows directory reparse points in either root are refused with target preserved`() {
        Assume.assumeTrue(System.getProperty("os.name").orEmpty().startsWith("Windows"))
        for (quarantine in listOf(false, true)) {
            val store = store(temp.newFolder())
            val target = temp.newFolder(); val kept = File(target, "owner.jpg").apply { writeText("outside") }
            val link = if (quarantine) store.quarantine else store.originals
            junction(link, target)
            try {
                assertFalse(store.available())
                if (quarantine) refuses { store.cleanupFile(UUID.randomUUID().toString()) }
                else refuses { store.resolve("owner.jpg") }
                assertEquals("outside", kept.readText())
            } finally { Files.delete(link.toPath()) }
        }
    }

    @Test fun `framework ancestor alias is pinned but child junction still refuses`() {
        Assume.assumeTrue(System.getProperty("os.name").orEmpty().startsWith("Windows"))
        val real = temp.newFolder(); val alias = File(temp.root, "framework-alias")
        junction(alias, real)
        try {
            val store = store(alias)
            store.originals.mkdir()
            val photo = File(store.originals, "owner.jpg").apply { writeText("owner bytes") }
            val aliasPath = File(File(alias, "imported_media"), photo.name)
            assertEquals(photo.name, store.relative(aliasPath.toURI().toString()))
            assertEquals(11L, store.identity(store.resolve(photo.name))!!.size)
            val target = temp.newFolder(); junction(store.quarantine, target)
            try { assertFalse(store.available()); refuses { store.cleanupFile(UUID.randomUUID().toString()) } }
            finally { Files.delete(store.quarantine.toPath()) }
        } finally { Files.delete(alias.toPath()) }
    }
}
