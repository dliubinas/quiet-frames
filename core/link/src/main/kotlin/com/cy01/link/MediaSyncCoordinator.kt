package com.cy01.link

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Metadata for a media item stored in local app storage.
 */
data class LocalMediaItem(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val isPhoto: Boolean,
    val isVideo: Boolean,
    val lastModifiedEpochMs: Long,
)

/**
 * Status of the Wi-Fi media import process.
 */
sealed interface MediaSyncState {
    data object Idle : MediaSyncState
    data object Connecting : MediaSyncState
    data object Listing : MediaSyncState
    data class AwaitingSelection(val items: List<RemoteMediaItem>) : MediaSyncState
    data object Cancelling : MediaSyncState
    data class Transferring(
        val currentFile: String,
        val completedCount: Int,
        val totalCount: Int,
    ) : MediaSyncState
    data class Completed(val importedCount: Int) : MediaSyncState
    data class Failed(val error: String) : MediaSyncState
}

/**
 * Coordinates media synchronization between the glasses' local HTTP server and the host app.
 *
 * Consults [Cy01Telemetry] for pending media counts (photos/videos), manages transfer session
 * lifecycle through [MediaSyncService], downloads new media files atomically to [storageDir],
 * and maintains the list of locally imported [LocalMediaItem]s.
 */
class MediaSyncCoordinator(
    private val mediaSyncService: MediaSyncService,
    private val storageDir: File,
    val telemetry: StateFlow<Cy01Telemetry>,
    private val scope: CoroutineScope,
) {
    private val _syncState = MutableStateFlow<MediaSyncState>(MediaSyncState.Idle)
    val syncState: StateFlow<MediaSyncState> = _syncState.asStateFlow()

    private val _localItems = MutableStateFlow<List<LocalMediaItem>>(emptyList())
    val localItems: StateFlow<List<LocalMediaItem>> = _localItems.asStateFlow()

    private var activeJob: Job? = null
    private var transferSession: TransferSession? = null
    private var offeredItems = emptyList<RemoteMediaItem>()

    init {
        refreshLocalItems()
    }

    /**
     * Re-scans [storageDir] for downloaded media files and updates [localItems].
     */
    fun refreshLocalItems() {
        if (!storageDir.exists()) {
            storageDir.mkdirs()
        }
        val files = storageDir.listFiles() ?: emptyArray()
        val items = files
            .filter { it.isFile && !it.name.endsWith(".tmp") }
            .sortedByDescending { it.lastModified() }
            .map { file ->
                val lower = file.name.lowercase()
                val isPhoto = lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                val isVideo = lower.endsWith(".mp4") || lower.endsWith(".avi")
                LocalMediaItem(
                    file = file,
                    name = file.name,
                    sizeBytes = file.length(),
                    isPhoto = isPhoto,
                    isVideo = isVideo,
                    lastModifiedEpochMs = file.lastModified(),
                )
            }
        _localItems.value = items
    }

    /**
     * Lists only. A separate explicit owner selection is required before any download.
     */
    fun startImport(): Job? {
        if (activeJob?.isCompleted == false) return null
        releaseSession()
        _syncState.value = MediaSyncState.Connecting
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withTimeout(SESSION_TIMEOUT_MS) {
                    val session = mediaSyncService.enterTransferMode().getOrThrow()
                    transferSession = session
                    _syncState.value = MediaSyncState.Listing
                    val remote = mutableListOf<RemoteMediaItem>()
                    mediaSyncService.listRemote(session).collect { item ->
                        check(remote.size < MAX_LIST_ITEMS) { "Media list exceeds local limit" }
                        remote += item
                    }
                    offeredItems = remote.distinctBy { it.filename }
                    _syncState.value = MediaSyncState.AwaitingSelection(offeredItems)
                }
            } catch (_: TimeoutCancellationException) {
                releaseSession()
                _syncState.value = MediaSyncState.Failed("Media listing timed out")
            } catch (e: Exception) {
                releaseSession()
                if (e is CancellationException) {
                    _syncState.value = MediaSyncState.Idle
                    throw e
                }
                _syncState.value = MediaSyncState.Failed(e.message ?: "Media sync failed")
            }
        }
        activeJob = job
        job.invokeOnCompletion { failure ->
            if (failure is CancellationException && activeJob === job) {
                releaseSession()
                _syncState.value = MediaSyncState.Idle
            }
        }
        job.start()
        return job
    }

    /** Exactly one selected item, never a loop over the remote catalogue. */
    fun importSelected(filename: String): Job? {
        if (activeJob?.isCompleted == false || _syncState.value !is MediaSyncState.AwaitingSelection) return null
        val session = transferSession ?: return null
        val item = offeredItems.singleOrNull { it.filename == filename } ?: return null
        _syncState.value = MediaSyncState.Transferring(filename, 0, 1)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withTimeout(TRANSFER_TIMEOUT_MS) { mediaSyncService.fetch(session, item).getOrThrow() }
                refreshLocalItems()
                _syncState.value = MediaSyncState.Completed(1)
            } catch (_: TimeoutCancellationException) {
                _syncState.value = MediaSyncState.Failed("Media transfer timed out")
            } catch (failure: Exception) {
                if (failure is CancellationException) {
                    _syncState.value = MediaSyncState.Idle
                    throw failure
                }
                _syncState.value = MediaSyncState.Failed(failure.message ?: "Selected file import failed")
            } finally { releaseSession() }
        }
        activeJob = job
        job.invokeOnCompletion { failure ->
            if (failure is CancellationException && activeJob === job) {
                releaseSession()
                _syncState.value = MediaSyncState.Idle
            }
        }
        job.start()
        return job
    }

    fun cancelImport() {
        if (activeJob?.isCompleted == false) {
            _syncState.value = MediaSyncState.Cancelling
            activeJob?.cancel()
        } else {
            releaseSession()
            _syncState.value = MediaSyncState.Idle
        }
    }

    private fun releaseSession() {
        transferSession?.let { mediaSyncService.releaseTransfer(it) }
        transferSession = null
        offeredItems = emptyList()
    }

    companion object {
        internal const val MAX_LIST_ITEMS = 500
        private const val SESSION_TIMEOUT_MS = 30_000L
        private const val TRANSFER_TIMEOUT_MS = 120_000L
    }
}
