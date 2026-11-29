package com.cy01.companion.ask

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cy01.companion.assistant.AssistantPipeline
import com.cy01.companion.assistant.AssistantSettings
import com.cy01.companion.shell.AppOperationCoordinator
import com.cy01.companion.vision.VisionControls
import com.cy01.companion.vision.VisionNarrationPipeline
import com.cy01.companion.vision.VisionSettings
import com.cy01.companion.voice.VoiceEngine

@Composable
fun AskRoute(
    controller: AskController,
    assistant: AssistantPipeline,
    settings: AssistantSettings,
    coordinator: AppOperationCoordinator,
    onVoiceModeChange: (Boolean) -> Unit,
    activeEngine: VoiceEngine,
    onSettings: () -> Unit,
    onVoiceSetup: () -> Unit,
    visionSettings: VisionSettings,
    visionPipeline: VisionNarrationPipeline,
    modifier: Modifier = Modifier,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val enabled by settings.enabled.collectAsStateWithLifecycle()
    val provider by settings.provider.collectAsStateWithLifecycle()
    val stopping by coordinator.stopping.collectAsStateWithLifecycle()
    val requestBusy by assistant.busy.collectAsStateWithLifecycle()
    val replayBusy by controller.replay.busy.collectAsStateWithLifecycle()
    val replayFailure by controller.replay.failure.collectAsStateWithLifecycle()
    AskScreen(state, provider.displayName, enabled, !stopping, requestBusy || state.preparing, replayBusy, replayFailure,
        onStart = {
            controller.startListening(activeEngine.displayName) { onVoiceModeChange(true) }
        }, onEdit = controller::editDraft, onCheckFinal = controller::checkFinal,
        onReplay = controller::replay, onSettings = onSettings, onVoiceSetup = onVoiceSetup,
        photoControls = {
            VisionControls(visionSettings, visionPipeline,
                showConfiguration = false, showResultCards = true)
        }, modifier = modifier)
}
