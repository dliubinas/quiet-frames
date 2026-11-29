package com.cy01.link

import com.cy01.link.fake.FakeGlassesMediaServer
import java.io.File
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HttpMediaSyncServiceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: FakeGlassesMediaServer
    private lateinit var destDir: File
    private lateinit var service: HttpMediaSyncService

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun `cancel after file commit joins verification and retains the committed bytes`() = runTest {
        val verification = CompletableDeferred<Unit>()
        val committed = CompletableDeferred<Unit>()
        var verified = false
        var disconnected = false
        val bytes = byteArrayOf(1, 2, 3)
        val localService = HttpMediaSyncService(destDir,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            connectionFactory = { _, url -> object : java.net.HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() { disconnected = true }
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getInputStream() = bytes.inputStream()
                override fun getContentLengthLong() = bytes.size.toLong()
            } },
            onFileCommitted = { uri ->
                committed.complete(Unit)
                verification.await()
                assertArrayEquals(bytes, File(uri).readBytes())
                verified = true
            })
        val fetch = launch { localService.fetch(TransferSession("127.0.0.1"), RemoteMediaItem("sole.jpg", null)) }
        runCurrent()
        assertTrue(committed.isCompleted)
        fetch.cancel()
        runCurrent()
        assertFalse(fetch.isCompleted)
        verification.complete(Unit)
        runCurrent()
        fetch.join()
        assertTrue(verified)
        assertTrue(disconnected)
        assertArrayEquals(bytes, File(destDir, "sole.jpg").readBytes())
        assertEquals(1, destDir.listFiles()!!.size)
    }

    @Before
    fun setUp() {
        server = FakeGlassesMediaServer()
        server.start()
        destDir = tempFolder.newFolder("imported_media")
        service = HttpMediaSyncService(
            destinationDir = destDir,
            sessionProvider = { Result.success(server.session()) },
            connectionFactory = unboundLoopbackConnectionFactory,
        )
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    fun `listRemote retains Lab filtering while guarded import refuses malformed listing`() = runTest {
        server.registerFile("photo_01.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        server.registerFile("video_01.mp4", byteArrayOf(0x00, 0x00, 0x00, 0x18))
        server.registerFile("../../../etc/passwd", "malicious".toByteArray())
        server.registerFile("script.sh", "echo bad".toByteArray())

        val session = server.session()
        assertEquals(setOf("photo_01.jpg", "video_01.mp4"), service.listRemote(session).toList().map { it.filename }.toSet())
        val guarded = HttpMediaSyncService(destDir, connectionFactory = unboundLoopbackConnectionFactory, rejectInvalidListing = true)
        assertTrue(runCatching { guarded.listRemote(session).toList() }.isFailure)
    }

    @Test
    fun `fetch downloads media file safely and returns URI`() = runTest {
        val testData = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        server.registerFile("sample.jpg", testData)

        val session = server.session()
        val item = RemoteMediaItem("sample.jpg", sizeBytes = null)

        val result = service.fetch(session, item)
        assertTrue(result.isSuccess)

        val uri = result.getOrThrow()
        val downloadedFile = File(uri)
        assertTrue(downloadedFile.exists())
        assertEquals(destDir.absolutePath, downloadedFile.parentFile.absolutePath)
        assertArrayEquals(testData, downloadedFile.readBytes())
    }

    @Test
    fun `fetch rejects path traversal filename with SecurityException`() = runTest {
        val session = server.session()
        val maliciousItem = RemoteMediaItem("../evil.jpg", sizeBytes = null)

        val result = service.fetch(session, maliciousItem)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SecurityException)
    }

    @Test
    fun `fetch returns failure on 404 response`() = runTest {
        val session = server.session()
        val missingItem = RemoteMediaItem("nonexistent.jpg", sizeBytes = null)

        val result = service.fetch(session, missingItem)
        assertTrue(result.isFailure)
    }

    @Test
    fun `enterTransferMode calls injected provider`() = runTest {
        val result = service.enterTransferMode()
        assertTrue(result.isSuccess)
        assertEquals(server.session(), result.getOrThrow())
    }

    @Test
    fun `existing import is preserved without replacement`() = runTest {
        server.registerFile("sample.jpg", byteArrayOf(1))
        File(destDir, "sample.jpg").writeBytes(byteArrayOf(9))
        assertTrue(service.fetch(server.session(), RemoteMediaItem("sample.jpg", null)).isFailure)
        assertArrayEquals(byteArrayOf(9), File(destDir, "sample.jpg").readBytes())
        assertEquals(1, destDir.listFiles()!!.size)
    }

    @Test
    fun `all requests receive the exact session binding and redirects are disabled`() = runTest {
        val binding = TransferSession("127.0.0.1", 80, "test-binding")
        val connections = mutableListOf<java.net.HttpURLConnection>()
        val boundService = HttpMediaSyncService(destDir, connectionFactory = { session, url ->
            assertEquals(binding, session)
            object : java.net.HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 302
            }.also { connections += it }
        })
        assertTrue(runCatching { boundService.listRemote(binding).toList() }.isFailure)
        assertTrue(boundService.fetch(binding, RemoteMediaItem("a.jpg", null)).isFailure)
        assertEquals(2, connections.size)
        assertTrue(connections.none { it.instanceFollowRedirects })
        assertTrue(destDir.listFiles()!!.isEmpty())
    }

    @Test
    fun `isValidMediaFilename correctly accepts valid and rejects malicious patterns`() {
        assertTrue(HttpMediaSyncService.isValidMediaFilename("photo.jpg"))
        assertTrue(HttpMediaSyncService.isValidMediaFilename("PHOTO_2026_09_07.JPEG"))
        assertTrue(HttpMediaSyncService.isValidMediaFilename("video-clip.mp4"))
        assertTrue(HttpMediaSyncService.isValidMediaFilename("movie.avi"))
        assertTrue(HttpMediaSyncService.isValidMediaFilename("audio_note.opus"))

        assertFalse(HttpMediaSyncService.isValidMediaFilename(""))
        assertFalse(HttpMediaSyncService.isValidMediaFilename("   "))
        assertFalse(HttpMediaSyncService.isValidMediaFilename("../photo.jpg"))
        assertFalse(HttpMediaSyncService.isValidMediaFilename("foo/bar.jpg"))
        assertFalse(HttpMediaSyncService.isValidMediaFilename("foo\\bar.jpg"))
        assertFalse(HttpMediaSyncService.isValidMediaFilename("exploit.sh"))
        assertFalse(HttpMediaSyncService.isValidMediaFilename("payload.exe"))
        assertFalse(HttpMediaSyncService.isValidMediaFilename("photo.jpg\u0000.sh"))
    }
}
