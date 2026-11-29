package com.cy01.companion.library

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class LibraryAssetSafetyTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun `absolute drive UNC traversal URI nested and protected names cannot grant authority`() {
        val store = LibraryAssetStore(temp.root)
        val id = UUID.randomUUID().toString()
        for (path in listOf("/tmp/$id.jpg", "C:\\models\\$id.jpg", "\\\\server\\share\\$id.jpg", "../$id.jpg",
            "content://photos/$id", "file:///$id.jpg", "models/$id.jpg", "traces/$id.jpg", "captures/$id.jpg",
            "cy01.db", "cy01.db-wal", "keys", ".", "..", "$id.jpg/child", "$id.jpg\\child")) {
            try { store.resolve(path); fail("accepted unsafe input") } catch (_: Exception) { }
        }
        assertNull(store.relative(File(temp.newFolder(), "$id.jpg").absolutePath))
        assertNull(store.relative("content://$id"))
        assertTrue(temp.root.listFiles().orEmpty().none { it.name in setOf("models", "traces", "captures", "keys") })
    }

    @Test fun `directory masquerading as photo is refused without recursive deletion`() {
        val store = LibraryAssetStore(temp.root)
        val file = store.resolve("${UUID.randomUUID()}.jpg")
        store.photos.mkdir()
        file.mkdir(); val child = File(file, "keep").apply { writeText("untouched") }
        try { store.resolve(file.name); fail("directory accepted") } catch (_: Exception) { }
        assertEquals("untouched", child.readText())
    }

    @Test fun `file symlink and directory symlink are refused when host permits creating links`() {
        val store = LibraryAssetStore(temp.root)
        val target = File(temp.newFolder(), "outside.jpg").apply { writeText("outside") }
        val file = store.resolve("${UUID.randomUUID()}.jpg")
        store.photos.mkdir()
        try { Files.createSymbolicLink(file.toPath(), target.toPath()) }
        catch (failure: Exception) { org.junit.Assume.assumeNoException("host cannot create symlinks", failure) }
        try { store.resolve(file.name); fail("symlink accepted") } catch (_: Exception) { }
        assertEquals("outside", target.readText())
        Files.delete(file.toPath()); Files.delete(store.photos.toPath())
        Files.createSymbolicLink(store.photos.toPath(), requireNotNull(target.parentFile).toPath())
        try { store.resolve(file.name); fail("linked root accepted") } catch (_: Exception) { }
        assertEquals("outside", target.readText())
    }

    @Test fun `Windows directory reparse point refuses authority without touching its target`() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").orEmpty().startsWith("Windows"))
        val app = temp.newFolder("app")
        val target = temp.newFolder("protected")
        val kept = File(target, "keep").apply { writeText("protected") }
        val store = LibraryAssetStore(app)
        val process = ProcessBuilder("cmd.exe", "/c", "mklink", "/J", store.photos.absolutePath, target.absolutePath)
            .redirectErrorStream(true).start()
        val diagnostic = process.inputStream.bufferedReader().readText()
        assertEquals(diagnostic, 0, process.waitFor())
        try {
            assertFalse(store.available())
            try { store.resolve("${UUID.randomUUID()}.jpg"); fail("junction accepted") } catch (_: Exception) { }
            assertEquals("protected", kept.readText())
        } finally { Files.delete(store.photos.toPath()) }
        assertEquals("protected", kept.readText())
    }
}
