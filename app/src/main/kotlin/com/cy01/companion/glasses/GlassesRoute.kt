package com.cy01.companion.glasses

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cy01.companion.connection.GlassesConnectionController
import com.cy01.companion.shell.AppOperationCoordinator
import com.cy01.companion.voice.*

@Composable
fun GlassesRoute(
    viewModel: GlassesViewModel, connection: GlassesConnectionController,
    voice: VoiceModeController, localTests: LocalAudioTests?, operations: AppOperationCoordinator?,
    onConnect: () -> Unit, onPair: () -> Unit, onMicTest: () -> Unit,
    onPrivacy: () -> Unit, onAppSettings: () -> Unit, onVoiceSetup: () -> Unit,
    setupStatus: String,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val controls by connection.controls.collectAsStateWithLifecycle()
    val capture by voice.uiState.collectAsStateWithLifecycle()
    val busy by (operations?.busy ?: kotlinx.coroutines.flow.MutableStateFlow(false)).collectAsStateWithLifecycle()
    val stopping by (operations?.stopping ?: kotlinx.coroutines.flow.MutableStateFlow(false)).collectAsStateWithLifecycle()
    val micBusy by (localTests?.micBusy ?: kotlinx.coroutines.flow.MutableStateFlow(false)).collectAsStateWithLifecycle()
    val playbackBusy by (localTests?.playback?.busy ?: kotlinx.coroutines.flow.MutableStateFlow(false)).collectAsStateWithLifecycle()
    val micResult by (localTests?.micResult ?: kotlinx.coroutines.flow.MutableStateFlow<MicTestResult?>(null)).collectAsStateWithLifecycle()
    val playbackFailure by (localTests?.playback?.failure ?: kotlinx.coroutines.flow.MutableStateFlow<String?>(null)).collectAsStateWithLifecycle()
    GlassesScreen(state, controls, onConnect, { connection.disconnect() }, onPair, onPrivacy, onAppSettings,
        { localTests?.playTestAnswer() }, onMicTest,
        testsEnabled = localTests != null && !busy && !stopping && !capture.capturing && !controls.stopping,
        micBusy, playbackBusy, micResult, playbackFailure, capture.failure,
        setup = {
            com.cy01.companion.ui.components.SettingsRow(
                androidx.compose.ui.res.stringResource(com.cy01.companion.R.string.voice_setup),
                androidx.compose.ui.res.stringResource(voiceSetupLabel(setupStatus)),
                androidx.compose.ui.res.stringResource(com.cy01.companion.R.string.voice_setup_hint),
                androidx.compose.ui.res.stringResource(com.cy01.companion.R.string.voice_setup), onVoiceSetup)
        })
}

/** Interpret only known process messages; arbitrary failures remain in the setup route. */
internal fun voiceSetupLabel(status: String): Int = when {
    status == "On-device transcription ready" -> com.cy01.companion.R.string.voice_model_installed
    status.startsWith("Import a ") && status.endsWith("model ZIP before recording") -> com.cy01.companion.R.string.voice_model_missing
    status.contains("import", ignoreCase = true) && status.contains("progress", ignoreCase = true) ||
        status == "Importing local model…" -> com.cy01.companion.R.string.voice_model_importing
    status.startsWith("Checking local speech models") -> com.cy01.companion.R.string.voice_model_checking
    else -> com.cy01.companion.R.string.voice_model_attention
}
