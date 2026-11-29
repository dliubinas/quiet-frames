package com.cy01.companion.ask

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cy01.companion.R
import com.cy01.companion.assistant.AssistantPipeline
import com.cy01.companion.shell.AppOperationCoordinator
import com.cy01.companion.ui.components.PrimaryAction
import com.cy01.companion.voice.VoiceEngine

internal enum class AskAction { START, FINISH, ASK }
internal data class AskActionState(val action: AskAction, val enabled: Boolean)

/** Visibility never owns work; the existing process controllers remain the only writers. */
internal fun askActionState(state: AskUiState, allowed: Boolean, requestBusy: Boolean, replayBusy: Boolean): AskActionState =
    when {
        state.listening || state.finishing -> AskActionState(AskAction.FINISH, allowed && !state.finishing)
        state.draft != null -> AskActionState(AskAction.ASK, allowed && !requestBusy && !replayBusy &&
            !state.preparing && state.draft.checkedText.isNotBlank())
        else -> AskActionState(AskAction.START, allowed && !requestBusy && !replayBusy && !state.preparing)
    }

/** Shell places this immediately above universal Stop, outside content and app-owned sheets. */
@Composable
internal fun AskActionDock(state: AskUiState, allowed: Boolean, requestBusy: Boolean, replayBusy: Boolean,
    onStart: () -> Unit, onFinish: () -> Unit, onAsk: () -> Unit) {
    val action = askActionState(state, allowed, requestBusy, replayBusy)
    val label = stringResource(when {
        !allowed -> R.string.ask_stopping
        state.finishing -> R.string.ask_finishing
        state.preparing -> R.string.ask_preparing
        action.action == AskAction.FINISH -> R.string.ask_finish
        requestBusy -> R.string.ask_waiting
        action.action == AskAction.ASK -> R.string.ask_send
        else -> R.string.ask_start
    })
    Surface {
        PrimaryAction(label, when (action.action) {
            AskAction.START -> onStart
            AskAction.FINISH -> onFinish
            AskAction.ASK -> onAsk
        }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("askAction"), action.enabled)
    }
}

@Composable
internal fun AskActionRoute(controller: AskController, assistant: AssistantPipeline, coordinator: AppOperationCoordinator,
    activeEngine: VoiceEngine, onVoiceModeChange: (Boolean) -> Unit) {
    val state by controller.state.collectAsStateWithLifecycle()
    val stopping by coordinator.stopping.collectAsStateWithLifecycle()
    val requestBusy by assistant.busy.collectAsStateWithLifecycle()
    val replayBusy by controller.replay.busy.collectAsStateWithLifecycle()
    AskActionDock(state, !stopping, requestBusy, replayBusy,
        onStart = { controller.startListening(activeEngine.displayName) { onVoiceModeChange(true) } },
        onFinish = { onVoiceModeChange(false); controller.finish() }, onAsk = controller::ask)
}
