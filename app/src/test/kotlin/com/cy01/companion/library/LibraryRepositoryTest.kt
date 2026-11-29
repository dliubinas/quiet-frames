package com.cy01.companion.library

import com.cy01.data.db.*
import com.cy01.link.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class LibraryRepositoryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `opening and punctuation search read local sources without provider device or import calls`() = runTest {
        val transcripts = FakeUtteranceDao()
        transcripts.insert(UtteranceEntity(sessionId = null, startedAtEpochMs = 1, endedAtEpochMs = 2,
            text = "coffee shop", captureOrigin = "USER_INITIATED", residency = "ON_DEVICE_ONLY"))
        val sources = LibrarySources(transcripts.observeAll(), flowOf(emptyList()), flowOf(emptyList()),
            transcripts::searchSanitized, { _, _ -> flowOf(emptyList()) })
        var remoteCalls = 0
        val service = object : MediaSyncService {
            override suspend fun enterTransferMode(): Result<TransferSession> { remoteCalls++; error("remote call") }
            override fun listRemote(session: TransferSession): Flow<RemoteMediaItem> { remoteCalls++; error("remote call") }
            override suspend fun fetch(session: TransferSession, item: RemoteMediaItem): Result<java.net.URI> { remoteCalls++; error("remote call") }
            override fun releaseTransfer(session: TransferSession) { remoteCalls++; error("remote call") }
        }
        val coordinator = MediaSyncCoordinator(service, temp.root, MutableStateFlow(Cy01Telemetry()), backgroundScope)
        val repository = LibraryRepository(flowOf(sources), coordinator.localItems, temp.root)
        assertEquals(1, (repository.observe().first { it is LibraryRead.Ready } as LibraryRead.Ready).items.size)
        assertEquals(1, (repository.observe("coffee: \"shop\"*").first { it is LibraryRead.Ready } as LibraryRead.Ready).items.size)
        assertTrue((repository.observe("!!!").first { it is LibraryRead.Ready } as LibraryRead.Ready).items.isEmpty())
        assertEquals(0, remoteCalls)
        // No cloud capability can be supplied to the repository; read sources above are the complete constructor contract.
    }

    @Test fun `literal answer query and bounded filenames preserve empty versus no results`() = runTest {
        var pattern = ""
        var limit = 0
        val sources = LibrarySources(flowOf(emptyList()), flowOf(emptyList()), flowOf(emptyList()),
            { flowOf(emptyList()) }, { value, cap -> pattern = value; limit = cap; flowOf(emptyList()) })
        val file = File(temp.root, "100%_wow!.txt").apply { writeText("file") }
        val repository = LibraryRepository(flowOf(sources), flowOf(emptyList()), temp.root)
        val result = repository.observe("%_wow!").first { it is LibraryRead.Ready } as LibraryRead.Ready
        assertEquals("%!%!_wow!!%", pattern)
        assertEquals(201, limit)
        assertEquals(file.name, result.items.single().title)
        val noResults = repository.observe("not here").first { it is LibraryRead.Ready } as LibraryRead.Ready
        assertEquals(1, noResults.totalSaved)
        assertTrue(noResults.items.isEmpty())
    }

    @Test fun `file search caps matches and explicitly reports truncation`() = runTest {
        val rows = (1..205).map { index -> LocalMediaItem(File(temp.root, "photo$index.jpg"), "photo$index.jpg", 1, true, false, index.toLong()) }
        val sources = LibrarySources(flowOf(emptyList()), flowOf(emptyList()), flowOf(emptyList()), { flowOf(emptyList()) }, { _, _ -> flowOf(emptyList()) })
        val repository = LibraryRepository(flowOf(sources), flowOf(emptyList()), temp.root, scan = { rows })
        val result = repository.observe("photo").first { it is LibraryRead.Ready } as LibraryRead.Ready
        assertEquals(200, result.items.size)
        assertEquals(205, result.totalSaved)
        assertTrue(result.limited)
    }

    @Test fun `database failure and file IO failure are unavailable rather than empty`() = runTest {
        assertEquals(LibraryRead.Unavailable, LibraryRepository(flowOf(null), flowOf(emptyList()), temp.root)
            .observe().first { it != LibraryRead.Loading })
        val sources = LibrarySources(flowOf(emptyList()), flowOf(emptyList()), flowOf(emptyList()), { flowOf(emptyList()) }, { _, _ -> flowOf(emptyList()) })
        assertEquals(LibraryRead.Unavailable, LibraryRepository(flowOf(sources), flowOf(emptyList()), temp.root,
            scan = { throw IOException("disk failure") }).observe().first { it != LibraryRead.Loading })
        val broken = sources.copy(utterances = flow { throw IOException("db read") })
        assertEquals(LibraryRead.Unavailable, LibraryRepository(flowOf(broken), flowOf(emptyList()), temp.root)
            .observe().first { it != LibraryRead.Loading })
    }

    @Test fun `read only scan does not create absent directories or include staging files`() {
        val missing = File(temp.root, "absent")
        assertTrue(LibraryFiles.scan(missing).isEmpty())
        assertFalse(missing.exists())
        File(temp.root, "a.jpg.tmp").writeText("staging")
        File(temp.root, "b.mp4").writeText("video")
        assertEquals("b.mp4", LibraryFiles.scan(temp.root).single().name)
        val notDirectory = File(temp.root, "not-directory").apply { writeText("x") }
        assertThrows(IOException::class.java) { LibraryFiles.scan(notDirectory) }
    }

    @Test fun `refresh retries a failed local scan without writing anything`() = runTest {
        val sources = LibrarySources(flowOf(emptyList()), flowOf(emptyList()), flowOf(emptyList()),
            { flowOf(emptyList()) }, { _, _ -> flowOf(emptyList()) })
        var fail = true
        val repository = LibraryRepository(flowOf(sources), flowOf(emptyList()), temp.root,
            scan = { if (fail) throw IOException("transient") else emptyList() })
        val results = Channel<LibraryRead>(Channel.UNLIMITED)
        val job = backgroundScope.launch { repository.observe().collect { results.send(it) } }
        assertEquals(LibraryRead.Loading, results.receive())
        assertEquals(LibraryRead.Unavailable, results.receive())
        fail = false
        repository.refresh()
        assertEquals(LibraryRead.Ready(emptyList(), 0), results.receive())
        job.cancel()
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }
}
