package com.cy01.link

import com.cy01.link.fake.FakeGlassesMediaServer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class MediaSyncCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `listing downloads nothing and explicit selection imports only one file`() = runTest {
        val server = FakeGlassesMediaServer()
        server.registerFile("IMG_001.JPG", byteArrayOf(1, 2, 3, 4, 5))
        server.registerFile("VID_002.MP4", byteArrayOf(6, 7, 8))
        server.start()

        val destDir = tempFolder.newFolder("imported_media")
        val syncService = HttpMediaSyncService(
            destinationDir = destDir,
            sessionProvider = { Result.success(server.session()) },
            connectionFactory = unboundLoopbackConnectionFactory,
        )

        val telemetry = MutableStateFlow(
            Cy01Telemetry(photos = 1, videos = 1),
        )
        val realIoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
        val coordinator = MediaSyncCoordinator(
            mediaSyncService = syncService,
            storageDir = destDir,
            telemetry = telemetry,
            scope = realIoScope,
        )

        assertEquals(0, coordinator.localItems.value.size)
        assertEquals(MediaSyncState.Idle, coordinator.syncState.value)

        val job = coordinator.startImport()
        job?.join()

        assertTrue(coordinator.syncState.value.toString(), coordinator.syncState.value is MediaSyncState.AwaitingSelection)
        assertTrue(coordinator.localItems.value.isEmpty())
        assertTrue(destDir.listFiles()!!.isEmpty())
        assertEquals(null, coordinator.importSelected("not-listed.jpg"))
        coordinator.importSelected("IMG_001.JPG")?.join()
        assertEquals(MediaSyncState.Completed(1), coordinator.syncState.value)
        val items = coordinator.localItems.value
        assertEquals(1, items.size)

        val photo = items.firstOrNull { it.isPhoto }
        val video = items.firstOrNull { it.isVideo }

        assertTrue(photo != null)
        assertEquals("IMG_001.JPG", photo?.name)
        assertEquals(5L, photo?.sizeBytes)

        assertEquals(null, video)
        assertEquals(null, coordinator.importSelected("VID_002.MP4"))

        } finally {
            realIoScope.cancel()
            server.stop()
        }
    }

    @Test
    fun `double tap cannot launch duplicate imports and fetch failure is visible`() = runTest {
        var fetches = 0
        var releases = 0
        val service = object : MediaSyncService {
            override suspend fun enterTransferMode() = Result.success(TransferSession("127.0.0.1"))
            override fun listRemote(session: TransferSession) = flowOf(RemoteMediaItem("a.jpg", null), RemoteMediaItem("b.jpg", null))
            override suspend fun fetch(session: TransferSession, item: RemoteMediaItem): Result<URI> {
                fetches++
                return Result.failure(IllegalStateException("Fetch refused"))
            }
            override fun releaseTransfer(session: TransferSession) { releases++ }
        }
        val coordinator = MediaSyncCoordinator(service, tempFolder.newFolder(), MutableStateFlow(Cy01Telemetry()), this)
        coordinator.startImport()
        assertEquals(null, coordinator.startImport())
        runCurrent()
        coordinator.importSelected("a.jpg")
        assertEquals(null, coordinator.importSelected("b.jpg"))
        runCurrent()
        assertEquals(1, fetches)
        assertEquals(1, releases)
        assertEquals(MediaSyncState.Failed("Fetch refused"), coordinator.syncState.value)
    }

    @Test
    fun `cancel before dispatch returns idle and allows another list`() = runTest {
        val service = object : MediaSyncService {
            override suspend fun enterTransferMode(): Result<TransferSession> = awaitCancellation()
            override fun listRemote(session: TransferSession): Flow<RemoteMediaItem> = flowOf()
            override suspend fun fetch(session: TransferSession, item: RemoteMediaItem): Result<URI> = error("No selection")
        }
        val coordinator = MediaSyncCoordinator(service, tempFolder.newFolder(), MutableStateFlow(Cy01Telemetry()), this)
        coordinator.startImport()
        coordinator.cancelImport()
        runCurrent()
        assertEquals(MediaSyncState.Idle, coordinator.syncState.value)
        val retry = coordinator.startImport()
        assertTrue(retry != null)
        coordinator.cancelImport()
        runCurrent()
        assertEquals(MediaSyncState.Idle, coordinator.syncState.value)
    }

    @Test
    fun `coordinator handles failure when server is unreachable`() = runTest {
        val destDir = tempFolder.newFolder("imported_media_err")
        val syncService = HttpMediaSyncService(
            destinationDir = destDir,
            sessionProvider = {
                Result.failure(IllegalStateException("Glasses Wi-Fi connection timed out"))
            },
            // Acquisition fails, so opening a connection would mean we got too far.
            connectionFactory = neverOpenedConnectionFactory,
        )

        val coordinator = MediaSyncCoordinator(
            mediaSyncService = syncService,
            storageDir = destDir,
            telemetry = MutableStateFlow(Cy01Telemetry()),
            scope = this,
        )

        val job = coordinator.startImport()
        job?.join()

        assertTrue(coordinator.syncState.value is MediaSyncState.Failed)
        val failed = coordinator.syncState.value as MediaSyncState.Failed
        assertTrue(failed.error.contains("Glasses Wi-Fi connection timed out"))
    }
}
