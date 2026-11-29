package com.cy01.companion.diagnostics

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.cy01.companion.R
import com.cy01.companion.events.eventDescription
import com.cy01.companion.theme.Cy01Theme
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.media.P2pDiagnosticPhase
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The diagnostics screen: the session trace, and the operator-note box that
 * records into it.
 *
 * The trace interleaves decoded device events with operator notes — the
 * app-side counterpart of the probe's annotated captures — because a note's
 * whole value is its position in the timeline around it.
 *
 * The phone-only P2P check lives here too: it records what it observes on this
 * screen, and its trace note is best-effort (it needs no glasses, and the
 * trace writer does).
 */
@Composable
fun DiagnosticsScreen(
    uiState: DiagnosticsUiState,
    onNoteDraftChange: (String) -> Unit,
    onAddNote: () -> Unit,
    onRunP2pCheck: () -> Unit,
    onReleaseP2pDwell: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item(key = "note_input") {
            NoteCard(uiState, onNoteDraftChange, onAddNote)
        }
        item(key = "p2p_check") {
            P2pCheckCard(uiState.p2pCheck, onRunP2pCheck, onReleaseP2pDwell)
        }
        item(key = "trace_header") {
            Text(
                text = stringResource(R.string.diag_section_trace),
                style = MaterialTheme.typography.titleMedium,
            )
        }
        if (uiState.trace.isEmpty()) {
            item(key = "trace_empty") {
                Text(
                    text = stringResource(R.string.diag_trace_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            // No custom `key`: trace entries repeat legitimately (the same
            // battery percentage twice), and a content-derived key would
            // collide and crash. Position is the only unique guarantee.
            items(uiState.trace) { entry ->
                TraceRow(entry)
            }
        }
    }
}

@Composable
private fun NoteCard(
    uiState: DiagnosticsUiState,
    onNoteDraftChange: (String) -> Unit,
    onAddNote: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.diag_section_notes),
                style = MaterialTheme.typography.labelLarge,
            )
            OutlinedTextField(
                value = uiState.noteDraft,
                onValueChange = onNoteDraftChange,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.diag_note_hint)) },
                minLines = 1,
                maxLines = 3,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                uiState.noteFailure?.let { failure ->
                    Text(
                        text = stringResource(R.string.diag_note_failed, failure),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(end = 12.dp),
                    )
                }
                Button(
                    onClick = onAddNote,
                    enabled = uiState.noteDraft.isNotBlank(),
                ) {
                    Text(stringResource(R.string.diag_note_add))
                }
            }
        }
    }
}

@Composable
private fun P2pCheckCard(
    state: P2pCheckUiState,
    onRun: () -> Unit,
    onRelease: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.diag_p2p_section),
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                text = stringResource(R.string.diag_p2p_detail),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.running) {
                val phase = state.phase?.let { stringResource(p2pPhaseLabel(it)) }.orEmpty()
                Text(
                    text = stringResource(R.string.diag_p2p_running, phase),
                    style = MaterialTheme.typography.bodyMedium,
                )
                state.remainingMs?.let { remaining ->
                    Text(
                        text = stringResource(
                            R.string.diag_p2p_dwell_remaining,
                            (remaining / 1000).toInt(),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = onRelease) {
                        Text(stringResource(R.string.diag_p2p_release))
                    }
                }
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                Button(onClick = onRun) {
                    Text(stringResource(R.string.diag_p2p_run))
                }
            }
            state.failure?.let { failure ->
                Text(
                    text = stringResource(R.string.diag_p2p_failed, failure),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            state.report?.let { report ->
                formatP2pDiagnosticReport(report).forEach { line ->
                    Text(text = line, style = MaterialTheme.typography.bodySmall)
                }
            }
            state.traceNoteFailure?.let { failure ->
                Text(
                    text = stringResource(R.string.diag_p2p_trace_note_failed, failure),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun p2pPhaseLabel(phase: P2pDiagnosticPhase): Int = when (phase) {
    P2pDiagnosticPhase.CHECKING_PERMISSIONS -> R.string.diag_p2p_phase_permissions
    P2pDiagnosticPhase.CHECKING_EXISTING_GROUP -> R.string.diag_p2p_phase_existing
    P2pDiagnosticPhase.CREATING_GROUP -> R.string.diag_p2p_phase_creating
    P2pDiagnosticPhase.WAITING_FOR_GROUP -> R.string.diag_p2p_phase_waiting
    P2pDiagnosticPhase.RESOLVING_NETWORK -> R.string.diag_p2p_phase_resolving
    P2pDiagnosticPhase.HOLDING_FOR_ADB -> R.string.diag_p2p_phase_dwelling
    P2pDiagnosticPhase.REMOVING_GROUP -> R.string.diag_p2p_phase_removing
}

@Composable
private fun TraceRow(entry: TraceEntry) {
    val timestamp = remember(entry.atEpochMs) {
        TRACE_TIME_FORMAT.format(Date(entry.atEpochMs))
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = timestamp,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when (entry) {
                is TraceEntry.Event ->
                    Text(
                        text = eventDescription(entry.event),
                        style = MaterialTheme.typography.bodyMedium,
                    )

                is TraceEntry.Note ->
                    Text(
                        text = stringResource(R.string.diag_note_line, entry.text),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
            }
        }
    }
}

/** Millisecond precision: a note's value is its exact position in the trace. */
private val TRACE_TIME_FORMAT = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

// ---- Previews -------------------------------------------------------------

private val samplePreviewTrace = listOf(
    TraceEntry.Note(atEpochMs = 1_700_000_000_000L, text = "wearing the glasses now"),
    TraceEntry.Event(
        atEpochMs = 1_700_000_001_000L,
        event = Cy01DomainEvent.BatteryReport(percent = 76, charging = false),
    ),
    TraceEntry.Event(
        atEpochMs = 1_700_000_002_000L,
        event = Cy01DomainEvent.MicrophoneStarted,
    ),
    TraceEntry.Event(
        atEpochMs = 1_700_000_003_000L,
        event = Cy01DomainEvent.RecognitionPhotoReady(photoId = 25),
    ),
)

@Preview(name = "With trace", showBackground = true)
@Preview(
    name = "With trace — dark",
    showBackground = true,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun DiagnosticsScreenTracePreview() {
    Cy01Theme() {
        DiagnosticsScreen(
            uiState = DiagnosticsUiState(trace = samplePreviewTrace),
            onNoteDraftChange = {},
            onAddNote = {},
            onRunP2pCheck = {},
            onReleaseP2pDwell = {},
        )
    }
}

@Preview(name = "Empty", showBackground = true)
@Composable
private fun DiagnosticsScreenEmptyPreview() {
    Cy01Theme() {
        DiagnosticsScreen(
            uiState = DiagnosticsUiState(),
            onNoteDraftChange = {},
            onAddNote = {},
            onRunP2pCheck = {},
            onReleaseP2pDwell = {},
        )
    }
}
