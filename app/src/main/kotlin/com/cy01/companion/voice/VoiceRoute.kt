package com.cy01.companion.voice

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.cy01.companion.assistant.AssistantPipeline
import com.cy01.companion.assistant.AssistantState
import com.cy01.companion.assistant.AssistantSettings
import com.cy01.data.db.AssistantTurnEntity
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Wires the process-scoped [VoiceModeController] to [VoiceScreen].
 *
 * The controller arrives from [com.cy01.companion.Cy01Application] rather
 * than being created here, because capture — and its privacy indicator
 * obligation — outlives the screen: the shell's banner shows the same state
 * on every tab.
 */
@Composable
fun VoiceRoute(
    voiceMode: VoiceModeController,
    onVoiceModeChange: (Boolean) -> Unit,
    onImportModel: () -> Unit,
    setupStatus: String,
    activeEngine: VoiceEngine = VoiceEngine.PARAKEET,
    onSelectEngine: (VoiceEngine) -> Unit = {},
    modifier: Modifier = Modifier,
    showSetup: Boolean = true,
    showSettings: Boolean = true,
    extraControls: (@Composable () -> Unit)? = null,
    // Null when no assistant is configured, which hides the affordances entirely rather than
    // offering a button that reports a failure when tapped.
    assistant: AssistantPipeline? = null,
    settings: AssistantSettings? = null,
    assistantTurns: StateFlow<List<AssistantTurnEntity>>? = null,
) {
    val uiState by voiceMode.uiState.collectAsStateWithLifecycle()
    val assistantState by (assistant?.state ?: remember { MutableStateFlow(AssistantState.Idle) })
        .collectAsStateWithLifecycle()
    val turns by (assistantTurns ?: remember { MutableStateFlow(emptyList<AssistantTurnEntity>()) })
        .collectAsStateWithLifecycle()
    VoiceScreen(
        uiState = uiState,
        onVoiceModeChange = onVoiceModeChange,
        onImportModel = onImportModel,
        setupStatus = setupStatus,
        activeEngine = activeEngine,
        onSelectEngine = onSelectEngine,
        onSearchQueryChange = voiceMode::setSearchQuery,
        assistant = assistantState,
        assistantSettings = settings,
        assistantTurns = turns,
        onAsk = assistant?.let { pipeline -> { transcript -> pipeline.ask(transcript) } },
        onCancelAssistant = { assistant?.cancel() },
        modifier = modifier,
        showSetup = showSetup,
        showSettings = showSettings,
        extraControls = extraControls,
    )
}
