package com.cy01.companion.diagnostics

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.cy01.companion.trace.SessionNotes
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.media.P2pDiagnosticPhase
import com.cy01.link.media.P2pDiagnosticReport
import com.cy01.link.media.P2pNetworkCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * One line of the session trace: a decoded device event, or an operator note
 * interleaved with them. Timestamps are what make the trace a trace — they
 * are what lets a note annotate the capture it was taken during.
 */
sealed interface TraceEntry {
    val atEpochMs: Long

    data class Event(override val atEpochMs: Long, val event: Cy01DomainEvent) : TraceEntry

    data class Note(override val atEpochMs: Long, val text: String) : TraceEntry
}

data class DiagnosticsUiState(
    /** Trace entries, newest first. */
    val trace: List<TraceEntry> = emptyList(),
    /** The operator note currently being drafted. */
    val noteDraft: String = "",
    /** Why the last note failed to record, if it did. */
    val noteFailure: String? = null,
    /** The phone-only P2P group check, when one has been run or is running. */
    val p2pCheck: P2pCheckUiState = P2pCheckUiState(),
)

/**
 * One run of the phone-only Wi-Fi Direct check, from the owner's point of view:
 * a phase and dwell countdown while it runs, then the report or a visible
 * failure. [traceNoteFailure] is kept separate because the trace note is a
 * convenience: the check needs no BLE, so the note mechanism (which does) is
 * allowed to fail without failing the check.
 */
data class P2pCheckUiState(
    val running: Boolean = false,
    val phase: P2pDiagnosticPhase? = null,
    val remainingMs: Long? = null,
    val report: P2pDiagnosticReport? = null,
    val failure: String? = null,
    val traceNoteFailure: String? = null,
)

/**
 * Drives the diagnostics screen: the session's decoded event trace on screen,
 * and the operator-note box that records into the persistent session trace.
 *
 * Notes are the app-side counterpart of the probe's `NOTE` log lines — the
 * mechanism used to annotate live captures, persisted through
 * [SessionNotes] into the shared NDJSON session format, so a trace written
 * here loads in the same pipeline as the committed fixtures.
 *
 * The event flow has `replay = 0` by design (a replayed
 * `RecognitionPhotoReady` would double-fire a thumbnail request), so the
 * collector in [init] subscribes unconditionally and eagerly: an event that
 * arrives while nobody is watching is lost forever, and device sessions are
 * too scarce to lose them.
 */
class DiagnosticsViewModel(
    session: Cy01Session,
    private val notes: SessionNotes,
    private val p2pCheck: P2pNetworkCheck,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxTraceLines: Int = MAX_TRACE_LINES,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DiagnosticsUiState())
    val uiState: StateFlow<DiagnosticsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            session.events.collect { event ->
                append(TraceEntry.Event(clock(), event))
            }
        }
    }

    fun updateNoteDraft(text: String) {
        _uiState.update { it.copy(noteDraft = text) }
    }

    /** Records the drafted note; on success it also joins the on-screen trace. */
    fun addNote() {
        val draft = _uiState.value.noteDraft.trim()
        if (draft.isEmpty()) return
        viewModelScope.launch {
            notes.addNote(draft)
                .onSuccess {
                    append(TraceEntry.Note(clock(), draft))
                    _uiState.update { it.copy(noteDraft = "", noteFailure = null) }
                }
                .onFailure { failure ->
                    _uiState.update {
                        it.copy(noteFailure = failure.message ?: failure.javaClass.simpleName)
                    }
                }
        }
    }

    /**
     * Starts the phone-only Wi-Fi Direct check. A second tap while one is
     * running is ignored rather than queued: the check forms a real group on
     * the phone, and two at once would fight over it.
     */
    fun startP2pCheck() {
        if (_uiState.value.p2pCheck.running) return
        _uiState.update {
            it.copy(p2pCheck = P2pCheckUiState(
                running = true,
                phase = P2pDiagnosticPhase.CHECKING_PERMISSIONS,
            ))
        }
        viewModelScope.launch {
            val report = try {
                p2pCheck.run { progress ->
                    _uiState.update { state ->
                        state.copy(p2pCheck = state.p2pCheck.copy(
                            phase = progress.phase,
                            remainingMs = progress.remainingMs,
                        ))
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                _uiState.update {
                    it.copy(p2pCheck = P2pCheckUiState(
                        failure = failure.message ?: failure.javaClass.simpleName,
                    ))
                }
                return@launch
            }
            _uiState.update { it.copy(p2pCheck = P2pCheckUiState(report = report)) }
            recordP2pNote(report)
        }
    }

    /** Ends the ADB dwell early; the diagnostic still removes its group. */
    fun releaseP2pDwell() {
        p2pCheck.releaseDwell()
    }

    /**
     * The trace note is best-effort: without a BLE connection the shared trace
     * writer refuses, and that must not read as a failed group check. The ADB
     * captures taken during the dwell are the durable record.
     */
    private suspend fun recordP2pNote(report: P2pDiagnosticReport) {
        val summary = buildString {
            append("P2P check: ").append(report.outcome)
            report.interfaceName?.let { append(" interface=").append(it) }
            report.groupRemoved?.let { append(" removed=").append(it) }
        }
        notes.addNote(summary)
            .onSuccess { append(TraceEntry.Note(clock(), summary)) }
            .onFailure { failure ->
                _uiState.update {
                    it.copy(p2pCheck = it.p2pCheck.copy(
                        traceNoteFailure = failure.message ?: failure.javaClass.simpleName,
                    ))
                }
            }
    }

    private fun append(entry: TraceEntry) {
        _uiState.update { state ->
            state.copy(trace = (listOf(entry) + state.trace).take(maxTraceLines))
        }
    }

    companion object {
        /** Long enough for a full session without an unbounded list in UI state. */
        const val MAX_TRACE_LINES = 500

        fun factory(
            session: Cy01Session,
            notes: SessionNotes,
            p2pCheck: P2pNetworkCheck,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer { DiagnosticsViewModel(session, notes, p2pCheck) }
        }
    }
}
