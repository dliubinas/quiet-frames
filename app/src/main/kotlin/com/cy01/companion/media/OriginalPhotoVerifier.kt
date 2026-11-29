package com.cy01.companion.media

import android.graphics.BitmapFactory
import com.cy01.link.HttpMediaSyncService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** Verifies real local bytes; dimensions alone never mean a decodable file was saved. */
internal suspend fun verifyOriginalPhoto(file: File): PhotoDetails? = withContext(Dispatchers.IO) {
    val size = file.length()
    if (size <= 0 || size > HttpMediaSyncService.MAX_FILE_BYTES) return@withContext null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
    val decode = BitmapFactory.Options().apply {
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1024) sample *= 2
        inSampleSize = sample
    }
    val bitmap = BitmapFactory.decodeFile(file.absolutePath, decode) ?: return@withContext null
    bitmap.recycle()
    val digest = MessageDigest.getInstance("SHA-256")
    var readBytes = 0L
    file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            readBytes += read
            digest.update(buffer, 0, read)
        }
    }
    if (readBytes != size || file.length() != size) return@withContext null
    val hash = digest.digest().joinToString("") { "%02x".format(it) }
    PhotoDetails(file, bounds.outWidth, bounds.outHeight, size, hash)
}
