package com.cy01.companion.voice

import com.cy01.ai.SpeechRecognizer
import com.cy01.audio.ScoMicrophoneException
import com.cy01.fixtures.RecordedEntry
import com.cy01.data.db.UtteranceDao
import com.cy01.data.db.UtteranceEntity
import com.cy01.link.MicQuality
import com.cy01.link.MicrophoneSource
import com.cy01.model.Provenance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * What voice mode is doing. [capturing] means audio is flowing right now.
 *
 * Android shows no privacy indicator for BLE audio, so `capturing` is the
 * flag the app-level banner and the voice screen both render their
 * indicators from, and it must be true exactly while a collector is attached
 * to the microphone.
 */
data class CapturedFinal(
    val key: String,
    val text: String,
    val utteranceId: Long?,
    val asrProvenance: com.cy01.ai.AiProvenance?,
)

data class VoiceUiState(
    val capturing: Boolean = false,
    val micQuality: MicQuality? = null,
    /** When the current capture started, for the elapsed-time readout. */
    val startedAtEpochMs: Long? = null,
    /** The in-flight partial transcript; cleared when its final arrives. */
    val partial: String? = null,
    /** Completed transcripts, newest first. */
    val transcripts: List<String> = emptyList(),
    val captureId: String? = null,
    /** Actual recognizer finals with stable identity; never derived from partial words. */
    val finals: List<CapturedFinal> = emptyList(),
    /** Why capture stopped unexpectedly, if it did. */
    val failure: String? = null,
    /** A capture trace write was not saved; this remains visible after capture stops. */
    val traceFailure: String? = null,
    /** Local mic tests publish words here but never insert them into history. */
    val transientCapture: Boolean = false,
    /**
     * Whether the recogniser guarantees on-device processing. The privacy
     * note is shown only when this is true — never asserted, always derived
     * from the recogniser's own capability declaration.
     */
    val onDeviceOnly: Boolean = true,
    /** Active full-text search query, or empty string if not searching. */
    val searchQuery: String = "",
    /** Search results from the local FTS4 personal log, or null if search is inactive. */
    val searchResults: List<UtteranceEntity>? = null,
)

/**
 * Owns voice mode: the switch handler, the capture state above it, and the
 * transcript stream under it.
 *
 * Process-scoped capture state lets the shell's banner stay visible across
 * tab switches. The voice screen and the banner observe the same [uiState].
 * A foreground user action still starts capture.
 *
 * The [MicrophoneSource] and [SpeechRecognizer] interfaces are injected, and
 * production supplies the SCO-backed source and local Vosk recognizer.
 *
 * When [utteranceDao] is supplied, completed transcripts are persisted as
 * [UtteranceEntity] rows with their on-device [Provenance], and full-text
 * search queries are dispatched to the local SQLite FTS4 index.
 *
 * Cancellation is the stop path, not an error path: turning voice mode off
 * cancels the collector, which cancels the microphone flow through the
 * recogniser's contract. A microphone flow that *ends* by itself (the
 * firmware's silence timeout, once the BLE path lands) is a normal end of
 * capture, not a failure; only a throw surfaces as [VoiceUiState.failure].
 */
class VoiceModeController(
    private val microphone: MicrophoneSource,
    private val recognizer: SpeechRecognizer,
    private val utteranceDao: UtteranceDao? = null,
    private val utteranceDaoProvider: () -> UtteranceDao? = { utteranceDao },
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxTranscripts: Int = MAX_TRANSCRIPTS,
    private val startupFailure: () -> String? = { null },
    private val captureTrace: (RecordedEntry.Capture) -> Unit = {},
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {

    private val scope = scope

    private val _uiState = MutableStateFlow(
        VoiceUiState(onDeviceOnly = recognizer.capabilities.onDevice),
    )
    val uiState: StateFlow<VoiceUiState> = _uiState.asStateFlow()

    var startsAllowed: () -> Boolean = { true }
    private var captureJob: Job? = null
    private var searchJob: Job? = null
    private var stoppingForService = false
    private var restartAfterCleanup = false
    private var restartPersistsTranscripts = true
    private var stoppingCapture = false
    private var requestedStopCause = "ownerStop"
    private val captureMutex = Mutex()

    /** Await microphone flow cleanup before Android may remove the microphone service type. */
    suspend fun stopForServiceFailure(message: String) {
        stoppingForService = true
        restartAfterCleanup = false
        try { stopAndJoin(message) } finally { stoppingForService = false }
    }

    /** Cancel capture and await the source/recogniser finally blocks. */
    suspend fun stopAndJoin() = stopAndJoin(null)

    private suspend fun stopAndJoin(failure: String?) = captureMutex.withLock {
        if (!startsAllowed()) restartAfterCleanup = false
        stoppingCapture = true
        requestedStopCause = if (failure == null) "ownerStop" else "otherError"
        captureJob?.cancelAndJoin()
        captureJob = null
        _uiState.update { it.copy(capturing = false, partial = null, failure = failure ?: it.failure) }
        stoppingCapture = false
        if (restartAfterCleanup && !stoppingForService) {
            restartAfterCleanup = false
            startCapture(restartPersistsTranscripts)
        }
    }

    /** Publish an initialization or service error without crashing the capture owner. */
    fun reportFailure(message: String) {
        _uiState.update { it.copy(failure = message) }
    }

    /** The switch handler: starts capture from a user act, or stops it. */
    fun setVoiceMode(on: Boolean, persistTranscripts: Boolean = true) {
        if (on) {
            startCapture(persistTranscripts)
        } else {
            stopCapture()
        }
    }

    /** Dispatches a full-text search query across local transcripts. */
    fun setSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        searchJob?.cancel()
        val dao = try {
            utteranceDaoProvider()
        } catch (failure: Exception) {
            _uiState.update { it.copy(searchResults = null, failure = failure.message ?: failure.javaClass.simpleName) }
            return
        }
        if (query.isBlank() || dao == null) {
            _uiState.update { it.copy(searchResults = null) }
            return
        }
        searchJob = scope.launch {
            try {
                dao.searchSanitized(query).collect { results ->
                    _uiState.update { it.copy(searchResults = results) }
                }
            } catch (cancellation: CancellationException) { throw cancellation
            } catch (failure: Exception) {
                _uiState.update { it.copy(searchResults = null, failure = failure.message ?: failure.javaClass.simpleName) }
            }
        }
    }

    /** Releases the controller's scope. Called for symmetry; the process owns the lifetime. */
    fun close() {
        restartAfterCleanup = false
        captureJob?.cancel()
        searchJob?.cancel()
        searchJob = null
        scope.cancel()
    }

    private fun startCapture(persistTranscripts: Boolean = true) {
        if (!startsAllowed()) return
        if (stoppingForService) return
        if (stoppingCapture) {
            // A rapid off/on is serialized through stopAndJoin; do not let the
            // new session share the old source or recognizer instance.
            restartAfterCleanup = true
            restartPersistsTranscripts = persistTranscripts
            return
        }
        if (captureJob?.isCompleted == false) return
        try {
            startupFailure()?.let { reportFailure(it); return }
        } catch (failure: Exception) {
            reportFailure(failure.message ?: failure.javaClass.simpleName)
            return
        }
        val startedAt = clock()
        val captureId = UUID.randomUUID().toString()
        requestedStopCause = "ownerStop"
        _uiState.update { state ->
            VoiceUiState(
                capturing = true,
                micQuality = microphone.quality,
                startedAtEpochMs = startedAt,
                captureId = captureId,
                transientCapture = !persistTranscripts,
                onDeviceOnly = recognizer.capabilities.onDevice,
                searchQuery = state.searchQuery,
                searchResults = state.searchResults,
            )
        }
        captureJob = scope.launch {
            var finalSequence = 0L
            fun record(event: String, cause: String? = null, route: String? = null) {
                // Trace I/O must never interrupt microphone cleanup.
                runCatching { captureTrace(RecordedEntry.Capture(clock(), event, captureId, cause, route)) }
                    .onFailure { error ->
                        _uiState.update { state ->
                            val detail = "$event: ${error.message ?: error.javaClass.simpleName}"
                            state.copy(traceFailure = listOfNotNull(state.traceFailure, detail).joinToString("; "))
                        }
                    }
            }
            record("start")
            var anchorEpochMs: Long? = null
            var provenance: Provenance? = null
            var stopCause = "completed"
            try {
                val audio = kotlinx.coroutines.flow.flow {
                    microphone.open().collect { pcm ->
                        val first = provenance
                        if (first == null) {
                            provenance = pcm.provenance
                            anchorEpochMs = pcm.provenance.capturedAtEpochMs
                        } else if (first.origin != pcm.provenance.origin || first.residency != pcm.provenance.residency) {
                            throw IllegalStateException("Audio provenance changed during capture")
                        }
                        emit(pcm)
                    }
                }
                recognizer.transcribe(audio).collect { chunk ->
                    if (chunk.isFinal) {
                        if (chunk.text.isBlank()) return@collect
                        val sourceProvenance = checkNotNull(provenance) { "Recognizer returned text without source audio" }
                        val anchor = checkNotNull(anchorEpochMs)
                        require(chunk.startMs >= 0 && chunk.endMs >= chunk.startMs) { "Invalid ASR offsets" }
                        val startMs = Math.addExact(anchor, chunk.startMs)
                        val endMs = Math.addExact(anchor, chunk.endMs)
                        val finalKey = "$captureId/${++finalSequence}"
                        // Publish the real final even if the subsequent local insert fails or is canceled.
                        _uiState.update { state -> state.copy(
                            partial = null,
                            transcripts = (listOf(chunk.text) + state.transcripts).take(maxTranscripts),
                            finals = (listOf(CapturedFinal(finalKey, chunk.text, null, chunk.provenance)) + state.finals)
                                .take(maxTranscripts),
                        ) }
                        val utteranceId = (if (persistTranscripts) utteranceDaoProvider() else null)?.insert(
                            UtteranceEntity.captured(
                                sessionId = null,
                                startedAtEpochMs = startMs,
                                endedAtEpochMs = endMs,
                                text = chunk.text,
                                provenance = sourceProvenance,
                                speakerId = chunk.speakerId,
                                asrProvenance = chunk.provenance,
                            ),
                        )
                        _uiState.update { state ->
                            state.copy(
                                finals = state.finals.map { if (it.key == finalKey) it.copy(utteranceId = utteranceId) else it },
                            )
                        }
                    } else {
                        _uiState.update { it.copy(partial = chunk.text) }
                    }
                }
                // The microphone flow completing is the device ending the
                // capture — normal, not a failure.
                _uiState.update { it.copy(capturing = false) }
            } catch (cancellation: CancellationException) {
                stopCause = requestedStopCause
                throw cancellation
            } catch (failure: Exception) {
                if (failure is ScoMicrophoneException.InputRouteChanged) {
                    stopCause = "inputRouteChanged"
                    record("routeChanged", stopCause, "${failure.expectedRoute} -> ${failure.observedRoute}")
                } else {
                    stopCause = "otherError"
                }
                _uiState.update { state ->
                    state.copy(
                        capturing = false,
                        failure = failure.message ?: failure.javaClass.simpleName,
                    )
                }
            } finally {
                record("stop", stopCause)
                _uiState.update { it.copy(capturing = false, partial = null) }
            }
        }
    }

    private fun stopCapture() {
        restartAfterCleanup = false
        stoppingCapture = true
        // Keep capturing=true until cancellation has unwound the source and
        // recogniser. This prevents the privacy banner racing ahead of cleanup.
        scope.launch { stopAndJoin() }
    }

    companion object {
        /** Enough for a long session without an unbounded list in UI state. */
        const val MAX_TRANSCRIPTS = 200
    }
}
