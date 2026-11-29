package com.cy01.companion.voice

import android.content.res.Configuration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.cy01.companion.assistant.AssistantState
import com.cy01.companion.assistant.AssistantSettings
import com.cy01.companion.assistant.AssistantControls
import com.cy01.data.db.AssistantTurnEntity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.cy01.companion.R
import com.cy01.companion.theme.Cy01Theme
import com.cy01.companion.theme.GlassesTheme
import com.cy01.data.db.UtteranceEntity
import com.cy01.link.MicQuality
import kotlinx.coroutines.delay

/**
 * Voice mode: one user-visible switch, the capture state above it, full-text search,
 * and the live or searched transcripts.
 *
 * The indicator card is a hard requirement, not UI polish: the platform shows
 * no privacy indicator for BLE audio, so this screen carries its own
 * whenever capture is live. The SCO path will also raise the system
 * indicator, but the app never relies on that being visible.
 */
@Composable
fun VoiceScreen(
    uiState: VoiceUiState,
    onVoiceModeChange: (Boolean) -> Unit,
    onSearchQueryChange: (String) -> Unit = {},
    onImportModel: () -> Unit = {},
    setupStatus: String = "",
    activeEngine: VoiceEngine = VoiceEngine.PARAKEET,
    onSelectEngine: (VoiceEngine) -> Unit = {},
    // Defaulted so a caller that has not wired the assistant still renders a working screen
    // with no assistant affordances, rather than one with buttons that do nothing.
    assistant: AssistantState = AssistantState.Idle,
    onAsk: ((String) -> Unit)? = null,
    onCancelAssistant: () -> Unit = {},
    assistantSettings: AssistantSettings? = null,
    assistantTurns: List<AssistantTurnEntity> = emptyList(),
    modifier: Modifier = Modifier,
    showSetup: Boolean = true,
    showSettings: Boolean = true,
    extraControls: (@Composable () -> Unit)? = null,
) {
    val assistantVendor = assistantSettings?.let { it.provider.collectAsStateWithLifecycle().value.displayName }
        ?: "the cloud assistant"
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (extraControls != null) item(key = "extra_controls") { extraControls() }
        if (showSetup) item(key = "setup") {
            VoiceSetup(uiState.capturing, setupStatus, activeEngine, onSelectEngine, onImportModel)
        }
        item(key = "switch") { VoiceModeCard(uiState, onVoiceModeChange) }
        if (showSettings && assistantSettings != null) {
            item(key = "assistant_settings") { AssistantControls(assistantSettings) }
        }
        if (uiState.capturing) {
            item(key = "indicator") { CaptureIndicatorCard(uiState) }
        }
        uiState.failure?.let { failure ->
            item(key = "failure") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                ) {
                    Text(
                        text = stringResource(R.string.voice_failure_format, failure),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }
        uiState.traceFailure?.let { failure ->
            item(key = "trace_failure") {
                Text("Capture trace incomplete: $failure", color = MaterialTheme.colorScheme.error)
            }
        }

        item(key = "search_bar") {
            OutlinedTextField(
                value = uiState.searchQuery,
                onValueChange = onSearchQueryChange,
                placeholder = { Text(stringResource(R.string.voice_search_placeholder)) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null,
                    )
                },
                trailingIcon = {
                    if (uiState.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onSearchQueryChange("") }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.voice_search_clear),
                            )
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (uiState.searchResults != null) {
            item(key = "search_header") {
                Text(
                    text = stringResource(R.string.voice_search_results_header, uiState.searchResults.size),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            if (uiState.searchResults.isEmpty()) {
                item(key = "search_empty") {
                    Text(
                        text = stringResource(R.string.voice_search_no_results, uiState.searchQuery),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(uiState.searchResults, key = { "search_${it.id}" }) { item ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = item.text,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = item.residency,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        } else {
            if (assistant !is AssistantState.Idle) {
                item(key = "assistant") {
                    AssistantCard(assistant, assistantVendor, onCancelAssistant)
                }
            }
            item(key = "transcripts_header") {
                Text(
                    text = stringResource(R.string.voice_section_transcripts),
                    style = MaterialTheme.typography.titleMedium,
                )
                // Shown wherever Ask is offered, not only when the assistant is off. It is the
                // only place the user is told that Ask uploads, so it belongs beside the button
                // that does the uploading rather than in a settings screen they may never open.
                if (onAsk != null) {
                    Text(
                        text = stringResource(R.string.voice_assistant_upload_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (uiState.transcripts.isEmpty() && uiState.partial == null) {
                item(key = "transcripts_empty") {
                    Text(
                        text = stringResource(R.string.voice_transcripts_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                uiState.partial?.let { partial ->
                    item(key = "partial") {
                        Text(
                            text = stringResource(R.string.voice_partial_format, partial),
                            style = MaterialTheme.typography.bodyMedium,
                            fontStyle = FontStyle.Italic,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(uiState.transcripts) { transcript ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = transcript,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f).padding(bottom = 8.dp),
                        )
                        if (onAsk != null) {
                            TextButton(
                                onClick = { onAsk(transcript) },
                                // One ask at a time: a second would supersede the first, which
                                // is rarely what someone means by tapping twice.
                                enabled = assistant !is AssistantState.Thinking &&
                                    assistant !is AssistantState.Speaking,
                            ) {
                                Text(stringResource(R.string.voice_assistant_ask))
                            }
                        }
                    }
                }
            }
        }
        item(key = "assistant_history_header") {
            Text("Assistant history", style = MaterialTheme.typography.titleMedium)
        }
        if (assistantTurns.isEmpty()) {
            item(key = "assistant_history_empty") { Text("No saved replies yet") }
        } else {
            items(assistantTurns, key = { "assistant_turn_${it.id}" }) { turn ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(turn.prompt, style = MaterialTheme.typography.labelMedium)
                        Text(turn.responseText, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceModeCard(uiState: VoiceUiState, onVoiceModeChange: (Boolean) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.voice_section_mode),
                style = MaterialTheme.typography.labelLarge,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.voice_mode_label),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        text = stringResource(
                            R.string.voice_mode_detail,
                            micQualityLabel(uiState.micQuality),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = uiState.capturing,
                    onCheckedChange = onVoiceModeChange,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = GlassesTheme.colors.capture,
                        checkedTrackColor = GlassesTheme.colors.captureContainer,
                        checkedBorderColor = GlassesTheme.colors.capture,
                    ),
                )
            }
        }
    }
}

/**
 * Shows when capture is live, with the on-device
 * promise stated rather than implied, because it is the product's central
 * privacy claim.
 */
@Composable
private fun CaptureIndicatorCard(uiState: VoiceUiState) {
    val dotColor = GlassesTheme.colors.capture
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = GlassesTheme.colors.captureContainer,
            contentColor = GlassesTheme.colors.capture,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Semantic attention colour rather than a hardcoded red: the
                // theme can retint it without this screen knowing.
                Canvas(modifier = Modifier.size(12.dp)) {
                    drawCircle(color = dotColor)
                }
                Text(
                    text = stringResource(R.string.voice_capture_indicator),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            CaptureElapsed(startedAtEpochMs = uiState.startedAtEpochMs)
            if (uiState.onDeviceOnly) {
                Text(
                    text = stringResource(R.string.voice_capture_privacy_note),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun CaptureElapsed(startedAtEpochMs: Long?) {
    if (startedAtEpochMs == null) return
    var nowEpochMs by remember(startedAtEpochMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startedAtEpochMs) {
        while (true) {
            nowEpochMs = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val elapsedSeconds = ((nowEpochMs - startedAtEpochMs) / 1_000).coerceAtLeast(0)
    Text(
        text = stringResource(R.string.voice_capture_elapsed, elapsedSeconds),
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun micQualityLabel(quality: MicQuality?): String = when (quality) {
    MicQuality.NARROWBAND_SCO -> stringResource(R.string.voice_quality_sco)
    MicQuality.WIDEBAND_OPUS -> stringResource(R.string.voice_quality_opus)
    MicQuality.FIXTURE -> stringResource(R.string.voice_quality_fixture)
    null -> stringResource(R.string.voice_quality_none)
}

// ---- Previews -------------------------------------------------------------

@Preview(name = "Off", showBackground = true)
@Preview(name = "Off — dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun VoiceScreenOffPreview() {
    Cy01Theme() {
        VoiceScreen(uiState = VoiceUiState(), onVoiceModeChange = {})
    }
}

@Preview(name = "Capturing", showBackground = true)
@Composable
private fun VoiceScreenCapturingPreview() {
    Cy01Theme() {
        VoiceScreen(
            uiState = VoiceUiState(
                capturing = true,
                micQuality = MicQuality.FIXTURE,
                startedAtEpochMs = 0L,
                partial = "Voice mode is running against a fake micro…",
                transcripts = listOf(
                    "Voice mode is running against a fake microphone. No hardware is connected in this build.",
                ),
            ),
            onVoiceModeChange = {},
        )
    }
}

@Preview(name = "Search Results", showBackground = true)
@Composable
private fun VoiceScreenSearchPreview() {
    Cy01Theme() {
        VoiceScreen(
            uiState = VoiceUiState(
                searchQuery = "coffee",
                searchResults = listOf(
                    UtteranceEntity(
                        id = 1L,
                        sessionId = null,
                        startedAtEpochMs = 1_000L,
                        endedAtEpochMs = 2_000L,
                        text = "meet me at the coffee shop on fifth",
                        captureOrigin = "AMBIENT",
                        residency = "ON_DEVICE_ONLY",
                    ),
                ),
            ),
            onVoiceModeChange = {},
        )
    }
}

@Preview(name = "Failed", showBackground = true)
@Composable
private fun VoiceScreenFailedPreview() {
    Cy01Theme() {
        VoiceScreen(
            uiState = VoiceUiState(
                capturing = false,
                micQuality = MicQuality.FIXTURE,
                failure = "microphone closed",
            ),
            onVoiceModeChange = {},
        )
    }
}

/**
 * The assistant's current state, with a stop affordance while it is working.
 *
 * Deliberately shows the prompt it is working on: the reply is spoken aloud, so the screen is
 * the only place to confirm *which* transcript was sent to the provider.
 */
@Composable
private fun AssistantCard(state: AssistantState, vendor: String, onCancel: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.voice_section_assistant),
                style = MaterialTheme.typography.titleSmall,
            )
            when (state) {
                is AssistantState.Thinking -> {
                    Text(
                        text = stringResource(R.string.voice_assistant_thinking, state.prompt, vendor),
                        style = MaterialTheme.typography.bodyMedium,
                        fontStyle = FontStyle.Italic,
                    )
                    TextButton(onClick = onCancel) {
                        Text(stringResource(R.string.voice_assistant_cancel))
                    }
                }
                is AssistantState.Speaking -> {
                    Text(text = state.reply, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = stringResource(R.string.voice_assistant_speaking),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onCancel) {
                        Text(stringResource(R.string.voice_assistant_cancel))
                    }
                }
                is AssistantState.Completed ->
                    Text(text = state.reply, style = MaterialTheme.typography.bodyMedium)
                is AssistantState.Failed ->
                    Text(
                        text = stringResource(R.string.voice_assistant_failed, state.reason),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                AssistantState.Idle -> Unit
            }
        }
    }
}

@Composable
fun VoiceSetup(capturing: Boolean, setupStatus: String, activeEngine: VoiceEngine,
    onSelectEngine: (VoiceEngine) -> Unit, onImportModel: () -> Unit) {
    var showDetails by remember { mutableStateOf(false) }
    Column {
        Text(stringResource(com.cy01.companion.glasses.voiceSetupLabel(setupStatus)))
        Text(stringResource(R.string.setup_local_voice_explanation))
        Text(stringResource(R.string.setup_active_engine, activeEngine.displayName))
        Text(stringResource(R.string.setup_engine_choice_note))
        androidx.compose.foundation.layout.FlowRow {
            VoiceEngine.entries.forEach { engine ->
                TextButton(onClick = { onSelectEngine(engine) }, enabled = !capturing && engine != activeEngine) {
                    Text(engine.displayName)
                }
            }
        }
        TextButton(onClick = onImportModel, enabled = !capturing) {
            Text(stringResource(R.string.setup_import_engine, activeEngine.displayName))
        }
        Text(stringResource(R.string.setup_import_limits))
        TextButton(onClick = { showDetails = true }) { Text(stringResource(R.string.setup_recognition_details)) }
        com.cy01.companion.ui.components.Disclosure(stringResource(R.string.technical_details)) {
            Text(setupStatus)
        if (activeEngine == VoiceEngine.PARAKEET) {
            Text(stringResource(R.string.setup_parakeet_packaging))
        } else {
            Text(stringResource(R.string.setup_vosk_packaging))
        }
        Text(stringResource(R.string.setup_about_speech_engines), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.setup_parakeet_licences),
            style = MaterialTheme.typography.labelSmall)
        Text(stringResource(R.string.setup_vosk_licences),
            style = MaterialTheme.typography.labelSmall)
        }
    }
    if (showDetails) {
        com.cy01.companion.shell.ContentDialog(
            onDismissRequest = { showDetails = false },
            title = { Text(stringResource(R.string.setup_recognition_details)) },
            text = { Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                Text(stringResource(R.string.setup_recognition_details_note))
            } },
            confirmButton = {},
        )
    }
}
