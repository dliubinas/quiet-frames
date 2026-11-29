package com.cy01.companion.media

import androidx.annotation.StringRes
import com.cy01.companion.R
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.transfer.OnePhotoImport
import com.cy01.link.transfer.ImportStage
import com.cy01.link.transfer.ImportListingMismatch
import com.cy01.link.transfer.DeletionTriggerResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

data class PhotoDetails(val file: File, val width: Int, val height: Int, val sizeBytes: Long, val sha256: String)

sealed interface ImportMessage {
    data class Resource(@get:StringRes val id: Int) : ImportMessage
    data class Detail(val text: String) : ImportMessage
}

sealed interface OnePhotoImportState {
    data object Ready : OnePhotoImportState
    data object Running : OnePhotoImportState // Retained for the Lab evidence view.
    data class Finished(val photo: PhotoDetails, val cleanupWarning: String? = null) : OnePhotoImportState
    data class Failed(val reason: ImportMessage, val cleanupWarning: String? = null) : OnePhotoImportState {
        constructor(reason: String, cleanupWarning: String? = null) : this(ImportMessage.Detail(reason), cleanupWarning)
    }
    data class Canceled(val cleanupWarning: String? = null) : OnePhotoImportState
    data class ListingMismatch(val cleanupWarning: String? = null) : OnePhotoImportState
    data class TransportUnresponsive(val photo: PhotoDetails? = null) : OnePhotoImportState
}

data class OriginalImportDecision(
    val revision: Long = 0,
    val checking: Boolean = false,
    val counts: Cy01DomainEvent.MediaCounts? = null,
    val reason: ImportMessage? = ImportMessage.Resource(R.string.original_import_check_first),
    val acknowledged: Boolean = false,
) { val canImport get() = !checking && reason == null && acknowledged }

/** Process-owned one-run import. Permission callbacks carry an expiring decision revision. */
class OnePhotoImportController(
    private val scope: CoroutineScope,
    private val openTransfer: (String) -> Cy01TransferCapability?,
    private val resultStore: DeletionResultStore,
    private val session: Cy01Session,
    private val deviceKey: StateFlow<String?>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val currentDeviceKey: () -> String? = { deviceKey.value },
    private val buildImport: (Cy01TransferCapability) -> OnePhotoImport,
) {
    private val _state = MutableStateFlow<OnePhotoImportState>(OnePhotoImportState.Ready)
    val state = _state.asStateFlow()
    private val _decision = MutableStateFlow(OriginalImportDecision())
    val decision = _decision.asStateFlow()
    private val _progress = MutableStateFlow<ImportStage?>(null)
    val progress = _progress.asStateFlow()
    private val _filename = MutableStateFlow<String?>(null)
    val filename = _filename.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private val _permissionPending = MutableStateFlow(false)
    val permissionPending = _permissionPending.asStateFlow()
    val operationBusy = combine(_busy, _permissionPending) { running, permission -> running || permission }
    private val _cancelling = MutableStateFlow(false)
    val cancelling = _cancelling.asStateFlow()
    private var job: Job? = null
    private var checkJob: Job? = null
    private var expiryJob: Job? = null
    private var checkedDevice: String? = null
    private var checkedAt = 0L
    private var checkedCountVersion = 0L
    private var attempted = false
    private var runRevision: Long? = null
    var startsAllowed: () -> Boolean = { true }
    @Volatile var savedPhoto: PhotoDetails? = null

    init {
        var lastContext = deviceKey.value to session.state.value
        scope.launch {
            combine(deviceKey, session.state) { key, state -> key to state }.distinctUntilChanged().collect {
                if (it == lastContext) return@collect
                lastContext = it
                invalidate(if (it.second !is Cy01ConnectionState.Ready) "Controls are disconnected." else "Device changed; check the album again.")
                if (_busy.value) this@OnePhotoImportController.cancel()
            }
        }
        invalidate(ImportMessage.Resource(R.string.original_import_check_first))
        scope.launch {
            session.events.filterIsInstance<Cy01DomainEvent.MediaCounts>().collect { count ->
                val old = _decision.value.counts
                if (old != null && (old.photos != count.photos || old.videos != count.videos || old.recordings != count.recordings)) {
                    invalidate("Album counts changed; check the album again.")
                    // A live import on one unit reported a zero count after fetching the selected file.
                    // After the fetch has started, preserve its local bytes and ordered
                    // cleanup. No second fetch is possible. Device changes still cancel.
                    if (_busy.value && _progress.value in listOf(ImportStage.Entering, ImportStage.Listing))
                        this@OnePhotoImportController.cancel()
                }
            }
        }
    }

    private fun permitReason(): ImportMessage? = when (runCatching { resultStore.importPermitStatus() }.getOrDefault(ImportPermitStatus.Unknown)) {
        ImportPermitStatus.Spent -> ImportMessage.Resource(R.string.original_import_permit_spent)
        ImportPermitStatus.Unknown -> ImportMessage.Resource(R.string.original_import_permit_required)
        ImportPermitStatus.Available -> null
    }

    private fun invalidate(reason: String) = invalidate(ImportMessage.Detail(reason))

    private fun invalidate(reason: ImportMessage) {
        expiryJob?.cancel()
        _permissionPending.value = false
        checkedDevice = null
        _decision.value = OriginalImportDecision(_decision.value.revision + 1, reason = permitReason() ?: reason)
    }

    fun dismiss() {
        if (_busy.value) _decision.value = _decision.value.copy(acknowledged = false)
        else { checkJob?.cancel(); invalidate(ImportMessage.Resource(R.string.original_import_check_first)) }
    }

    fun checkAlbum() {
        if (_busy.value || attempted || !startsAllowed()) return
        checkJob?.cancel()
        invalidate("Checking a fresh album count…")
        val refusal = permitReason() ?: if (session.state.value !is Cy01ConnectionState.Ready || deviceKey.value == null)
            ImportMessage.Detail("Controls are disconnected.") else null
        if (refusal != null) { invalidate(refusal); return }
        val key = currentDeviceKey()
        val revision = _decision.value.revision
        _decision.value = _decision.value.copy(checking = true)
        checkJob = scope.launch {
            try {
                val result = session.freshMediaCounts()
                if (revision != _decision.value.revision || currentDeviceKey() != key || session.state.value !is Cy01ConnectionState.Ready) return@launch
                val count = result.getOrNull()
                val reason = result.exceptionOrNull()?.message ?: when {
                    count == null -> "Album count is unknown."
                    count.photos == 0 && count.videos == 0 && count.recordings == 0 -> "The glasses album is empty."
                    count.videos != 0 -> "The album contains video; importing is unavailable."
                    count.recordings != 0 -> "The album contains audio; importing is unavailable."
                    count.photos != 1 -> "Exactly one photo is required; the glasses report ${count.photos}."
                    else -> null
                }
                checkedDevice = key
                checkedAt = clock()
                checkedCountVersion = session.mediaCountsVersion
                _decision.value = OriginalImportDecision(revision, counts = count, reason = permitReason() ?: reason?.let { ImportMessage.Detail(it) })
                if (reason == null) expiryJob = scope.launch {
                    delay(FRESH_MS + 1)
                    if (!_busy.value && revision == _decision.value.revision) invalidate("Album count is stale; check the album again.")
                }
            } finally {
                if (session.writeCallbackTimedOut) {
                    invalidate("Device writes are barred; turn the glasses off and on before using them again.")
                    _state.value = OnePhotoImportState.TransportUnresponsive()
                }
            }
        }
    }

    fun acknowledge(value: Boolean) {
        if (_decision.value.reason == null && !_busy.value) _decision.value = _decision.value.copy(acknowledged = value)
    }

    fun permissionRequested(revision: Long): Boolean {
        if (!startsAllowed() || validateDecision(revision).isFailure) return false
        _permissionPending.value = true
        return true
    }

    fun permissionFinished(revision: Long): Boolean {
        val pending = _permissionPending.value
        _permissionPending.value = false
        return pending && startsAllowed() && validateDecision(revision).isSuccess
    }

    /** Used by the executor before entry and before fetch, without issuing transfer commands. */
    fun validateDecision(revision: Long): Result<Unit> = runCatching {
        val decision = _decision.value
        val confirmedRun = _busy.value && runRevision == revision && decision.reason == null && !decision.checking
        check(revision == decision.revision && (decision.canImport || confirmedRun)) { "The import acknowledgement is no longer valid." }
        check(currentDeviceKey() != null && currentDeviceKey() == checkedDevice) { "The selected device changed." }
        check(session.state.value is Cy01ConnectionState.Ready) { "Controls are disconnected." }
        check(!session.writeCallbackTimedOut) { "Device writes are barred; turn the glasses off and on before using them again." }
        check(clock() - checkedAt in 0..FRESH_MS) { "Album count is stale; check the album again." }
        check(session.mediaCountsVersion == checkedCountVersion) { "Album counts changed; check the album again." }
        val count = _decision.value.counts
        check(count != null && count.photos == 1 && count.videos == 0 && count.recordings == 0) { "A fresh sole-photo count is required." }
        val live = session.telemetry.value
        check(live.photos == count.photos && live.videos == count.videos && live.recordings == count.recordings) { "Album counts changed; check the album again." }
    }

    fun observe(stage: ImportStage, filename: String?) {
        _progress.value = stage
        if (filename != null) _filename.value = filename
    }

    fun run(ownerConfirmedAlbumMayBeErased: Boolean, revision: Long = _decision.value.revision) {
        if (!ownerConfirmedAlbumMayBeErased || attempted || _busy.value || !startsAllowed()) return
        val failure = permitReason() ?: validateDecision(revision).exceptionOrNull()?.message?.let { ImportMessage.Detail(it) }
        if (failure != null) { invalidate(failure); _state.value = OnePhotoImportState.Failed(failure); return }
        val grant = runCatching { openTransfer("User confirmed single-photo import and possible album loss") }
        val capability = grant.getOrNull()
        if (capability == null) {
            val reason = grant.exceptionOrNull()?.message?.let { ImportMessage.Detail(it) }
                ?: ImportMessage.Resource(R.string.original_import_restart_required)
            invalidate(reason)
            _state.value = OnePhotoImportState.Failed(reason)
            return
        }
        // Obtaining the capability writes nothing. Commit the durable permit before building or
        // running the importer. A failed commit leaves this process unable to issue another grant.
        val permit = runCatching { resultStore.consumeImportPermit() }.getOrNull()
        if (permit !is DeletionTriggerResult.ExitClearsAlbum && permit !is DeletionTriggerResult.ResetClearsAlbum && permit !is DeletionTriggerResult.SurvivesBoth) {
            invalidate(ImportMessage.Resource(R.string.original_import_permit_save_failed))
            _state.value = OnePhotoImportState.Failed(checkNotNull(_decision.value.reason))
            return
        }
        attempted = true
        runRevision = revision
        savedPhoto = null
        _busy.value = true
        _state.value = OnePhotoImportState.Running
        // UNDISPATCHED ensures even an immediate Stop reaches try/finally and a terminal state.
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var importer: OnePhotoImport? = null
            var failure: Throwable? = null
            try {
                importer = buildImport(capability)
                failure = importer.run().exceptionOrNull()
            } catch (cancel: CancellationException) { failure = cancel }
            catch (error: Exception) { failure = error }
            finally {
                val warning = importer?.cleanupWarning
                _state.value = if (importer?.writeCallbackTimedOut == true || session.writeCallbackTimedOut)
                    OnePhotoImportState.TransportUnresponsive(savedPhoto)
                else savedPhoto?.let { OnePhotoImportState.Finished(it, warning ?: failure?.takeUnless { it is CancellationException }?.message) }
                    ?: when (failure) {
                        is CancellationException -> OnePhotoImportState.Canceled(warning)
                        is ImportListingMismatch -> OnePhotoImportState.ListingMismatch(warning)
                        else -> OnePhotoImportState.Failed(failure?.message ?: "Photo verification did not complete.", warning)
                    }
                _busy.value = false
                _cancelling.value = false
                _decision.value = _decision.value.copy(acknowledged = false, reason = permitReason())
            }
        }
    }

    fun cancel() { if (_busy.value) { _cancelling.value = true; job?.cancel() } }
    suspend fun cancelAndJoin() {
        checkJob?.cancelAndJoin()
        if (!_busy.value) { dismiss(); return }
        cancel()
        job?.join()
    }

    companion object { const val FRESH_MS = 15_000L }
}
