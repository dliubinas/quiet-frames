package com.cy01.link

import java.io.File
import java.net.HttpURLConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** All HTTP is an in-memory connection double; no server or socket. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HttpMediaCommitGuardTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `download proceeds outside guard but waiting commit rechecks no replace`() = runTest {
        val guard = Mutex(locked = true)
        var downloaded = false
        var verified = false
        val service = HttpMediaSyncService(temp.root, commitLock = guard,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            connectionFactory = { _, url -> object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getInputStream() = object : java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
                    override fun close() { downloaded = true; super.close() }
                }
                override fun getContentLengthLong() = 3L
            } }, onFileCommitted = { verified = true })
        val fetch = async { service.fetch(TransferSession("127.0.0.1"), RemoteMediaItem("same.jpg", null)) }
        runCurrent()
        assertTrue("The network download does not acquire the guard", downloaded)
        assertFalse(fetch.isCompleted)
        val existing = File(temp.root, "same.jpg").apply { writeText("owner copy") }
        guard.unlock()
        assertTrue(fetch.await().isFailure)
        assertEquals("owner copy", existing.readText())
        assertFalse(verified)
        assertEquals(listOf("same.jpg"), temp.root.list()!!.toList())
    }

    @Test fun `guard includes suspended verification and cancellation still joins it`() = runTest {
        val guard = Mutex()
        val verifying = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var deleted = false
        val service = HttpMediaSyncService(temp.root, commitLock = guard,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            connectionFactory = { _, url -> object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getInputStream() = byteArrayOf(4, 5, 6).inputStream()
                override fun getContentLengthLong() = 3L
            } }, onFileCommitted = { uri ->
                verifying.complete(Unit)
                finish.await()
                assertFalse(deleted)
                assertArrayEquals(byteArrayOf(4, 5, 6), File(uri).readBytes())
            })
        val fetch = launch { service.fetch(TransferSession("127.0.0.1"), RemoteMediaItem("same.jpg", null)) }
        runCurrent(); verifying.await()
        val deletion = launch { guard.withLock { File(temp.root, "same.jpg").delete(); deleted = true } }
        fetch.cancel(); runCurrent()
        assertFalse(fetch.isCompleted)
        assertFalse(deletion.isCompleted)
        assertFalse(deleted)
        finish.complete(Unit); runCurrent()
        fetch.join(); deletion.join()
        assertTrue(deleted)
    }
}
