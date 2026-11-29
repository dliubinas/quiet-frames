package com.cy01.companion.media

import android.app.Application
import android.graphics.Bitmap
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OriginalPhotoVerifierTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun `real JPEG is decoded and size and SHA256 reflect its bytes`() = runTest {
        val file = files.newFile("sole.jpg")
        val bitmap = Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
        bitmap.recycle()
        val verified = checkNotNull(verifyOriginalPhoto(file))
        assertEquals(32, verified.width)
        assertEquals(16, verified.height)
        assertEquals(file.length(), verified.sizeBytes)
        val expected = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals(expected, verified.sha256)
    }

    @Test fun `missing empty and corrupt local files are never verified`() = runTest {
        val empty = files.newFile("empty.jpg")
        val corrupt = files.newFile("corrupt.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertNull(verifyOriginalPhoto(java.io.File(files.root, "missing.jpg")))
        assertNull(verifyOriginalPhoto(empty))
        assertNull(verifyOriginalPhoto(corrupt))
    }
}
