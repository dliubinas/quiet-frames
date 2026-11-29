package com.cy01.companion.library

import android.app.Application
import android.graphics.Bitmap
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryPreviewTest {
    @get:Rule val temp = TemporaryFolder()
    private fun item(file: File, photo: Boolean = true) = LibraryItem.Asset("file:${file.path}", 1, file,
        file.name, file.length(), photo, true, emptyList())

    @Test fun `missing and corrupt referenced images are unavailable`() {
        val reader = LibraryPreviewReader(temp.root)
        assertEquals(LibraryPreview.Unavailable, reader.read(item(File(temp.root, "missing.jpg"))))
        val corrupt = temp.newFile("corrupt.jpg").apply { writeText("not a jpeg") }
        assertEquals(LibraryPreview.Unavailable, reader.read(item(corrupt)))
    }

    @Test fun `oversize files are rejected before decoding and files outside root are refused`() {
        val large = temp.newFile("large.jpg")
        RandomAccessFile(large, "rw").use { it.setLength(LibraryPreviewReader.MAX_FILE_BYTES + 1) }
        val reader = LibraryPreviewReader(temp.root)
        assertEquals(LibraryPreview.Unavailable, reader.read(item(large)))
        assertEquals(LibraryPreview.Unavailable, reader.read(item(File(temp.root.parentFile, "other.jpg"))))
    }

    @Test fun `sample bounds cap wide tall and large images without allocating originals`() {
        listOf(8192 to 8192, 100000 to 1, 1 to 100000, 1025 to 1025).forEach { (width, height) ->
            val sample = LibraryPreviewReader.sampleSize(width, height)
            val w = (width + sample - 1) / sample
            val h = (height + sample - 1) / sample
            assertTrue(w <= 1024 && h <= 1024)
            assertTrue(w.toLong() * h <= LibraryPreviewReader.MAX_PREVIEW_PIXELS)
        }
    }

    @Test fun `actual JPEG decode keeps source dimensions and limits preview pixels`() {
        val file = temp.newFile("large-source.jpg")
        val original = Bitmap.createBitmap(3200, 1600, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(original.compress(Bitmap.CompressFormat.JPEG, 80, it)) }
        original.recycle()
        val preview = LibraryPreviewReader(temp.root).read(item(file)) as LibraryPreview.Photo
        assertEquals(3200, preview.width)
        assertEquals(1600, preview.height)
        assertTrue(preview.bitmap.width <= 1024)
        assertTrue(preview.bitmap.width.toLong() * preview.bitmap.height <= LibraryPreviewReader.MAX_PREVIEW_PIXELS)
        preview.bitmap.recycle()
    }

    @Test fun `nonphoto file remains available without pretending to have a photo preview`() {
        val file = temp.newFile("audio.wav").apply { writeText("bytes") }
        assertEquals(LibraryPreview.FileInfo(5), LibraryPreviewReader(temp.root).read(item(file, photo = false)))
    }
}
