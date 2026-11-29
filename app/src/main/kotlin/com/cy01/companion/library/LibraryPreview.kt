package com.cy01.companion.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

sealed interface LibraryPreview {
    data object Unavailable : LibraryPreview
    data class FileInfo(val sizeBytes: Long) : LibraryPreview
    data class Photo(val bitmap: Bitmap, val width: Int, val height: Int) : LibraryPreview
}

/** Bounds-first decoding off the UI thread, with byte, source-pixel and preview-pixel ceilings. */
class LibraryPreviewReader(private val root: File, private val photoRoot: File? = null,
    private val coordinator: kotlinx.coroutines.sync.Mutex? = null) {
    suspend fun coordinatedRead(item: LibraryItem.Asset): LibraryPreview {
        val lock = coordinator ?: return read(item)
        lock.lock()
        return try { read(item) } finally { lock.unlock() }
    }
    fun read(item: LibraryItem.Asset): LibraryPreview {
        try {
            val file = item.file?.let { LibraryFiles.ownedFile(root, it.path) ?: photoRoot?.let { photo -> LibraryFiles.ownedFile(photo, it.path) } } ?: return LibraryPreview.Unavailable
            if (!file.isFile || !file.canRead()) return LibraryPreview.Unavailable
            if (!item.isPhoto) return LibraryPreview.FileInfo(file.length())
            if (file.length() !in 1..MAX_FILE_BYTES) return LibraryPreview.Unavailable
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                bounds.outWidth.toLong() * bounds.outHeight > MAX_SOURCE_PIXELS) return LibraryPreview.Unavailable
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
                inPreferredConfig = Bitmap.Config.RGB_565
                inScaled = false
            }
            val bitmap = BitmapFactory.decodeFile(file.path, options) ?: return LibraryPreview.Unavailable
            if (bitmap.width > MAX_SIDE || bitmap.height > MAX_SIDE ||
                bitmap.width.toLong() * bitmap.height > MAX_PREVIEW_PIXELS) {
                bitmap.recycle()
                return LibraryPreview.Unavailable
            }
            return LibraryPreview.Photo(bitmap, bounds.outWidth, bounds.outHeight)
        } catch (_: Exception) { return LibraryPreview.Unavailable
        } catch (_: OutOfMemoryError) { return LibraryPreview.Unavailable }
    }

    companion object {
        const val MAX_FILE_BYTES = 32L * 1024 * 1024
        const val MAX_SOURCE_PIXELS = 100_000_000L
        const val MAX_PREVIEW_PIXELS = 1_048_576L
        const val MAX_SIDE = 1024
        fun sampleSize(width: Int, height: Int): Int {
            var sample = 1
            while ((width.toLong() + sample - 1) / sample > MAX_SIDE ||
                (height.toLong() + sample - 1) / sample > MAX_SIDE ||
                ((width.toLong() + sample - 1) / sample) * ((height.toLong() + sample - 1) / sample) > MAX_PREVIEW_PIXELS)
                sample *= 2
            return sample
        }
    }
}
