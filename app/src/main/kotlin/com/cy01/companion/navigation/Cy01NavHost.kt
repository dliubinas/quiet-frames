package com.cy01.companion.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navigation
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cy01.companion.diagnostics.DiagnosticsViewModel
import com.cy01.companion.hub.DeviceHubViewModel
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.cy01.companion.R
import com.cy01.companion.connection.GlassesConnectionController
import com.cy01.companion.assistant.AssistantControls
import com.cy01.companion.vision.VisionControls
import com.cy01.companion.vision.VisionSettings
import com.cy01.companion.vision.VisionNarrationPipeline
import com.cy01.companion.voice.VoiceSetup
import androidx.navigation.compose.rememberNavController
import com.cy01.companion.assistant.AssistantPipeline
import com.cy01.companion.assistant.AssistantSettings
import com.cy01.data.db.AssistantTurnEntity
import kotlinx.coroutines.flow.StateFlow
import com.cy01.companion.diagnostics.DiagnosticsRoute
import com.cy01.companion.hub.DeviceHubRoute
import com.cy01.companion.media.MediaScreen
import com.cy01.companion.trace.SessionNotes
import com.cy01.companion.voice.VoiceModeController
import com.cy01.companion.voice.VoiceRoute
import com.cy01.companion.voice.VoiceEngine
import com.cy01.link.Cy01Session
import com.cy01.link.MediaSyncCoordinator
import com.cy01.companion.media.DeletionTestController
import com.cy01.link.media.P2pNetworkCheck

/** The shell's navigation graph: device hub, voice mode, media sync gallery and diagnostics. */
@Composable
fun Cy01NavHost(
    session: Cy01Session,
    voiceMode: VoiceModeController,
    notes: SessionNotes,
    mediaCoordinator: MediaSyncCoordinator,
    deletionTest: DeletionTestController,
    onRunDeletionTest: (Boolean) -> Unit,
    onePhotoImport: com.cy01.companion.media.OnePhotoImportController,
    onRunPhotoImport: (Boolean) -> Unit,
    p2pCheck: P2pNetworkCheck,
    onVoiceModeChange: (Boolean) -> Unit,
    onImportVoiceModel: () -> Unit,
    voiceSetupStatus: String,
    activeVoiceEngine: VoiceEngine = VoiceEngine.PARAKEET,
    onSelectVoiceEngine: (VoiceEngine) -> Unit = {},
    /** Null when no assistant is configured; the voice screen then shows no ask affordances. */
    assistant: AssistantPipeline? = null,
    assistantSettings: AssistantSettings? = null,
    assistantTurns: StateFlow<List<AssistantTurnEntity>>? = null,
    connection: GlassesConnectionController,
    onConnect: () -> Unit,
    onPair: () -> Unit,
    visionSettings: VisionSettings,
    visionPipeline: VisionNarrationPipeline,
    askController: com.cy01.companion.ask.AskController? = null,
    operationCoordinator: com.cy01.companion.shell.AppOperationCoordinator? = null,
    glassesViewModel: com.cy01.companion.glasses.GlassesViewModel? = null,
    localAudioTests: com.cy01.companion.glasses.LocalAudioTests? = null,
    onMicTest: () -> Unit = {},
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
) {
    // Leaving a Lab detail must only change the view, including while a P2P check runs.
    val context = androidx.compose.ui.platform.LocalContext.current
    val developerSettings = androidx.compose.runtime.remember(context.applicationContext) {
        com.cy01.companion.settings.DeveloperSettings(context)
    }
    val developerEnabled by developerSettings.enabled.collectAsStateWithLifecycle()
    val shellOwner = checkNotNull(LocalViewModelStoreOwner.current)
    val projectionScope = androidx.compose.runtime.rememberCoroutineScope()
    val glassesFacts = glassesViewModel ?: androidx.compose.runtime.remember(session, connection) {
        com.cy01.companion.glasses.GlassesViewModel(session, connection.deviceContext,
            object : com.cy01.audio.AudioRouteReadiness {
                override val observations = kotlinx.coroutines.flow.MutableStateFlow(com.cy01.audio.AudioReadinessState())
            }, scope = projectionScope)
    }
    NavHost(navController, startDestination = Cy01Destination.Ask.route, modifier = modifier) {
        navigation(startDestination = "ask/home", route = Cy01Destination.Ask.route) {
            composable("ask/home") {
                if (askController != null && assistant != null && assistantSettings != null && operationCoordinator != null) {
                    com.cy01.companion.ask.AskRoute(askController, assistant, assistantSettings, operationCoordinator,
                        onVoiceModeChange, activeVoiceEngine, onSettings = {
                            navController.navigate(Cy01Destination.Glasses.route) { launchSingleTop = true }
                            navController.navigate(Cy01Destination.Privacy.route) { launchSingleTop = true }
                        }, onVoiceSetup = {
                            navController.navigate(Cy01Destination.Glasses.route) { launchSingleTop = true }
                            navController.navigate(Cy01Destination.VoiceSetup.route)
                        }, visionSettings, visionPipeline)
                } else {
                    com.cy01.companion.ui.components.Notice(com.cy01.companion.ui.components.NoticeKind.Error,
                        stringResource(R.string.ux_ask_unavailable), stringResource(R.string.ux_ask_unavailable_hint),
                        actionLabel = stringResource(R.string.ux_check_glasses),
                        onAction = { navController.navigate(Cy01Destination.Glasses.route) })
                }
            }
        }
        navigation(startDestination = "library/files", route = Cy01Destination.Library.route) {
            composable("library/files") {
                val application = androidx.compose.ui.platform.LocalContext.current.applicationContext as? com.cy01.companion.Cy01Application
                val repository = application?.libraryRepository
                if (repository != null) com.cy01.companion.library.LibraryRoute(repository,
                    onImportOriginal = { navController.navigate("library/original") },
                    onAsk = { navController.navigate(Cy01Destination.Ask.route) { launchSingleTop = true } })
                else com.cy01.companion.ui.components.Notice(com.cy01.companion.ui.components.NoticeKind.Error,
                    stringResource(R.string.ux_storage_unavailable), stringResource(R.string.ux_library_unconfigured_hint))
            }
            composable("library/original") {
                com.cy01.companion.media.OriginalImportScreen(onePhotoImport, onRunPhotoImport,
                    onBack = { navController.popBackStack() })
            }
        }
        navigation(startDestination = "glasses/home", route = Cy01Destination.Glasses.route) {
            composable("glasses/home") {
                com.cy01.companion.glasses.GlassesRoute(glassesFacts, connection, voiceMode, localAudioTests,
                    operationCoordinator, onConnect, onPair, onMicTest,
                    onPrivacy = { navController.navigate(Cy01Destination.Privacy.route) },
                    onAppSettings = { navController.navigate(Cy01Destination.AppSettings.route) },
                    onVoiceSetup = { navController.navigate(Cy01Destination.VoiceSetup.route) },
                    voiceSetupStatus)
            }

            composable(Cy01Destination.AppSettings.route) {
                com.cy01.companion.settings.AppSettingsScreen(developerEnabled,
                    { navController.navigate(Cy01Destination.DeveloperTools.route) },
                    { if (developerEnabled) navController.navigate(Cy01Destination.Lab.route) },
                    { navController.popBackStack() })
            }
            composable(Cy01Destination.DeveloperTools.route) {
                com.cy01.companion.settings.DeveloperToolsScreen(developerEnabled,
                    developerSettings::setEnabled, { navController.popBackStack() })
            }
            composable(Cy01Destination.VoiceSetup.route) {
                val capture by voiceMode.uiState.collectAsStateWithLifecycle()
                val busy by (operationCoordinator?.busy ?: androidx.compose.runtime.remember {
                    kotlinx.coroutines.flow.MutableStateFlow(false)
                }).collectAsStateWithLifecycle()
                val stopping by (operationCoordinator?.stopping ?: androidx.compose.runtime.remember {
                    kotlinx.coroutines.flow.MutableStateFlow(false)
                }).collectAsStateWithLifecycle()
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    TextButton(onClick = { navController.popBackStack() }) { Text(stringResource(R.string.back_glasses)) }
                    Text(stringResource(R.string.voice_setup), style = MaterialTheme.typography.headlineLarge)
                    VoiceSetup(capture.capturing || busy || stopping, voiceSetupStatus, activeVoiceEngine,
                        onSelectVoiceEngine, onImportVoiceModel)
                }
            }

            composable(Cy01Destination.Privacy.route) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    TextButton(onClick = { navController.popBackStack() }) { Text("Back to Glasses") }
                    Text("Privacy and providers", style = MaterialTheme.typography.headlineMedium)
                    assistantSettings?.let { AssistantControls(it, showConsentToggle = true) }
                    VisionControls(visionSettings, visionPipeline, showPhotoControls = false, showConsentToggle = true)
                }
            }
            composable(Cy01Destination.Lab.route) {
                if (!developerEnabled) {
                    com.cy01.companion.settings.DeveloperToolsScreen(false, developerSettings::setEnabled, { navController.popBackStack() })
                } else Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    TextButton(onClick = { navController.popBackStack() }) { Text(stringResource(R.string.back_settings)) }
                    Text("Lab", style = MaterialTheme.typography.headlineMedium)
                    listOf("Device hub detail" to Cy01Destination.DeviceHub, "Voice and transcription" to Cy01Destination.Voice,
                        "Media and session experiments" to Cy01Destination.Media, "Diagnostics and P2P check" to Cy01Destination.Diagnostics)
                        .forEach { (label, destination) ->
                            TextButton(onClick = { navController.navigate(destination.route) }) { Text(label) }
                        }
                }
            }
            composable(Cy01Destination.DeviceHub.route) {
                val hub: DeviceHubViewModel = viewModel(viewModelStoreOwner = shellOwner,
                    factory = DeviceHubViewModel.factory(session))
                LabDetail(navController, developerEnabled, developerSettings::setEnabled) { DeviceHubRoute(session, viewModel = hub) }
            }
            composable(Cy01Destination.Voice.route) {
                LabDetail(navController, developerEnabled, developerSettings::setEnabled) {
                    Column {
                        VoiceRoute(voiceMode, onVoiceModeChange, onImportVoiceModel, voiceSetupStatus,
                            activeVoiceEngine, onSelectVoiceEngine, modifier = Modifier.weight(1f),
                            extraControls = { VisionControls(visionSettings, visionPipeline) },
                            assistant = assistant, settings = assistantSettings, assistantTurns = assistantTurns)
                    }
                }
            }
            composable(Cy01Destination.Media.route) {
                val localItems by mediaCoordinator.localItems.collectAsStateWithLifecycle()
                val telemetry by mediaCoordinator.telemetry.collectAsStateWithLifecycle()
                val deletionState by deletionTest.state.collectAsStateWithLifecycle()
                val importState by onePhotoImport.state.collectAsStateWithLifecycle()
                LabDetail(navController, developerEnabled, developerSettings::setEnabled) {
                    MediaScreen(localItems, telemetry, mediaCoordinator::refreshLocalItems,
                        deletionTestState = deletionState, onRunDeletionTest = onRunDeletionTest,
                        onePhotoImportState = importState, onRunPhotoImport = { confirmed ->
                            if (confirmed) navController.navigate("library/original")
                        })
                }
            }
            composable(Cy01Destination.Diagnostics.route) {
                val diagnostics: DiagnosticsViewModel = viewModel(viewModelStoreOwner = shellOwner,
                    factory = DiagnosticsViewModel.factory(session, notes, p2pCheck))
                LabDetail(navController, developerEnabled, developerSettings::setEnabled) { DiagnosticsRoute(session, notes, p2pCheck, viewModel = diagnostics) }
            }
        }
    }
}

@Composable
private fun LabDetail(navController: NavHostController, enabled: Boolean, onEnabled: (Boolean) -> Unit, content: @Composable () -> Unit) {
    if (!enabled) {
        com.cy01.companion.settings.DeveloperToolsScreen(false, onEnabled, { navController.popBackStack() })
        return
    }
    Column {
        TextButton(onClick = { navController.popBackStack() }) { Text("Back to Lab") }
        Box(Modifier.weight(1f)) { content() }
    }
}
