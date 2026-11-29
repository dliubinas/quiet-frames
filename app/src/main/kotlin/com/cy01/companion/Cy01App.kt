package com.cy01.companion

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import com.cy01.companion.navigation.TabIcons
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cy01.companion.shell.AppOperationCoordinator
import com.cy01.companion.shell.SheetHost
import com.cy01.companion.ui.components.StatusCard
import com.cy01.companion.ui.components.StatusFacts
import com.cy01.companion.ui.components.StopFooter
import com.cy01.companion.vision.LocalPhotoPreviewSheet
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.navigation.NavGraph.Companion.findStartDestination
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.cy01.companion.navigation.Cy01Destination
import com.cy01.companion.navigation.Cy01NavHost
import com.cy01.companion.theme.GlassesTheme
import com.cy01.companion.trace.SessionNotes
import com.cy01.companion.voice.VoiceModeController
import com.cy01.link.Cy01Session
import com.cy01.link.MediaSyncCoordinator
import com.cy01.companion.media.DeletionTestController
import com.cy01.link.media.P2pNetworkCheck
import com.cy01.companion.connection.GlassesConnectionController
import com.cy01.companion.vision.VisionSettings
import com.cy01.companion.assistant.AssistantPipeline
import com.cy01.companion.assistant.AssistantSettings
import com.cy01.data.db.AssistantTurnEntity
import kotlinx.coroutines.flow.StateFlow
import com.cy01.companion.assistant.AssistantState
import kotlinx.coroutines.flow.MutableStateFlow
import com.cy01.companion.vision.VisionNarrationPipeline
import com.cy01.companion.vision.VisionNarrationState

/**
 * The app shell: a top bar and a bottom navigation bar over the navigation
 * host, and — whenever capture is live — an app-level capture banner.
 *
 * Android shows no privacy indicator for BLE audio, so the shell shows
 * its own on every tab during capture. It is rendered from the process-scoped
 * [VoiceModeController.uiState], so it is visible exactly while a collector
 * is attached to the microphone.
 *
 * [Scaffold]'s default container colour already tracks
 * `MaterialTheme.colorScheme.background`, so nothing here hardcodes a colour
 * that would only look right in one theme mode.
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun Cy01App(
    session: Cy01Session,
    voiceMode: VoiceModeController,
    notes: SessionNotes,
    mediaCoordinator: MediaSyncCoordinator,
    deletionTest: DeletionTestController,
    onRunDeletionTest: (Boolean) -> Unit,
    onePhotoImport: com.cy01.companion.media.OnePhotoImportController,
    onRunPhotoImport: (Boolean) -> Unit,
    p2pCheck: P2pNetworkCheck,
    connection: GlassesConnectionController,
    visionSettings: VisionSettings,
    visionPipeline: VisionNarrationPipeline,
    /** Null leaves the voice screen with no ask affordances at all. */
    assistantPipeline: AssistantPipeline? = null,
    assistantSettings: AssistantSettings? = null,
    assistantTurns: StateFlow<List<AssistantTurnEntity>>? = null,
    onConnect: () -> Unit,
    onPair: () -> Unit,
    onVoiceModeChange: (Boolean) -> Unit,
    onImportVoiceModel: () -> Unit,
    voiceSetupStatus: kotlinx.coroutines.flow.StateFlow<String>,
    activeVoiceEngine: kotlinx.coroutines.flow.StateFlow<com.cy01.companion.voice.VoiceEngine> =
        MutableStateFlow(com.cy01.companion.voice.VoiceEngine.PARAKEET),
    onSelectVoiceEngine: (com.cy01.companion.voice.VoiceEngine) -> Unit = {},
    operationCoordinator: AppOperationCoordinator? = null,
    askController: com.cy01.companion.ask.AskController? = null,
    glassesViewModel: com.cy01.companion.glasses.GlassesViewModel? = null,
    localAudioTests: com.cy01.companion.glasses.LocalAudioTests? = null,
    onMicTest: () -> Unit = {},
    extraSheets: (@Composable () -> Unit)? = null,
) {
    val navController = rememberNavController()
    val fallbackScope = androidx.compose.runtime.rememberCoroutineScope()
    val operations = operationCoordinator ?: remember(voiceMode, assistantPipeline, visionPipeline, askController) {
        AppOperationCoordinator.forControllers(fallbackScope, voiceMode, assistantPipeline, visionPipeline,
            stopVoiceRequest = { onVoiceModeChange(false) }, extraOperations = buildList {
                add(com.cy01.companion.shell.StopOperation(onePhotoImport.operationBusy, onePhotoImport::cancelAndJoin))
                askController?.let {
                    add(com.cy01.companion.shell.StopOperation(it.busy, it::cancelAndJoin))
                    add(com.cy01.companion.shell.StopOperation(it.replay.busy, it.replay::cancelAndJoin))
                }
            }).also { coordinator ->
            askController?.startsAllowed = { coordinator.startsAllowed }
            askController?.replay?.startsAllowed = { coordinator.startsAllowed }
            onePhotoImport.startsAllowed = { coordinator.startsAllowed }
            coordinator.observe("Deletion experiment", deletionTest.state.map { it is com.cy01.companion.media.DeletionTestState.Running })
        }
    }
    val observedP2p = remember(p2pCheck) {
        if (p2pCheck is com.cy01.companion.shell.ObservedP2pCheck) p2pCheck
        else com.cy01.companion.shell.ObservedP2pCheck(p2pCheck)
    }
    androidx.compose.runtime.LaunchedEffect(operations, observedP2p) {
        if (operationCoordinator == null) operations.observe("P2P experiment", observedP2p.running)
    }
    val assistantState by (assistantPipeline?.state ?: remember { MutableStateFlow(AssistantState.Idle) }).collectAsStateWithLifecycle()
    val visionState by visionPipeline.state.collectAsStateWithLifecycle()
    val textProvider by (assistantPipeline?.uploadProvider ?: remember { MutableStateFlow<String?>(null) }).collectAsStateWithLifecycle()
    val imageProvider by visionPipeline.uploadProvider.collectAsStateWithLifecycle()
    val textUploads by (assistantPipeline?.uploads ?: remember { MutableStateFlow<Map<Long, String>>(emptyMap()) }).collectAsStateWithLifecycle()
    val imageUploads by visionPipeline.uploads.collectAsStateWithLifecycle()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val voiceState by voiceMode.uiState.collectAsStateWithLifecycle()
    val controls by connection.controls.collectAsStateWithLifecycle()
    val telemetry by session.telemetry.collectAsStateWithLifecycle()
    val sessionState by session.state.collectAsStateWithLifecycle()
    val setupStatus by voiceSetupStatus.collectAsStateWithLifecycle()
    val engine by activeVoiceEngine.collectAsStateWithLifecycle()
    val stopping by operations.stopping.collectAsStateWithLifecycle()
    val busy by operations.busy.collectAsStateWithLifecycle()
    val observed by operations.observed.collectAsStateWithLifecycle()
    val stopFailure by operations.failure.collectAsStateWithLifecycle()
    val importState by onePhotoImport.state.collectAsStateWithLifecycle()
    val importStage by onePhotoImport.progress.collectAsStateWithLifecycle()
    val importCancelling by onePhotoImport.cancelling.collectAsStateWithLifecycle()
    val importPermissionPending by onePhotoImport.permissionPending.collectAsStateWithLifecycle()

    val keyboardVisible = WindowInsets.isImeVisible
    Scaffold(
        topBar = {
            if (!keyboardVisible) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Glasses", style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = {
                    // Enter the parent first so Back from settings always returns to Glasses.
                    navController.navigate(Cy01Destination.Glasses.route) { launchSingleTop = true }
                    navController.navigate(Cy01Destination.Privacy.route) { launchSingleTop = true }
                }) { Text("Settings") }
            }
        },
        bottomBar = {
            if (!keyboardVisible) NavigationBar {
                bottomDestinations.forEach { item ->
                    NavigationBarItem(
                        selected = currentDestination?.hierarchy?.any { it.route == item.destination.route } == true,
                        onClick = {
                            navController.navigate(item.destination.route) {
                                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(item.icon, contentDescription = stringResource(item.labelRes)) },
                        label = { Text(stringResource(item.labelRes)) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(Modifier.padding(innerPadding).imePadding()) {
            StatusCard(
                facts = StatusFacts(
                    controls = stringResource(com.cy01.companion.glasses.connectionLabel(sessionState)),
                    input = "", output = "",
                    battery = telemetry.batteryPercent?.let { "Battery $it%" } ?: "Battery unknown",
                    batteryFreshness = if (telemetry.batteryPercent == null) "" else "Freshness unknown",
                    textCloud = "", imageCloud = "",
                ), compact = true, expandDescription = "Open glasses status",
                onExpand = { navController.navigate(Cy01Destination.Glasses.route) },
                modifier = Modifier.testTag("shellStatus"),
            )
            if (voiceState.capturing) CaptureBanner(label = stringResource(R.string.microphone_active))
            if (controls.bleCapturing) CaptureBanner(label = "Glasses microphone active")
            if (showsCloudBanner(assistantState) || textUploads.isNotEmpty()) AssistantCloudBanner(provider = textUploads.values.joinToString().ifEmpty { textProvider.orEmpty() })
            if (showsVisionCloudBanner(visionState) || imageUploads.isNotEmpty()) VisionCloudBanner(provider = imageUploads.values.joinToString().ifEmpty { imageProvider.orEmpty() })
            SheetHost(Modifier.weight(1f).fillMaxWidth().clipToBounds().testTag("shellNavHost")) {
                Cy01NavHost(
                    session = session, voiceMode = voiceMode, notes = notes,
                    mediaCoordinator = mediaCoordinator, deletionTest = deletionTest,
                    onRunDeletionTest = onRunDeletionTest, onePhotoImport = onePhotoImport,
                    onRunPhotoImport = onRunPhotoImport, p2pCheck = observedP2p,
                    onVoiceModeChange = { on -> if (!on || operations.startsAllowed) onVoiceModeChange(on) },
                    onImportVoiceModel = onImportVoiceModel, voiceSetupStatus = setupStatus,
                    activeVoiceEngine = engine, onSelectVoiceEngine = onSelectVoiceEngine,
                    assistant = assistantPipeline, assistantSettings = assistantSettings, assistantTurns = assistantTurns,
                    connection = connection, onConnect = onConnect, onPair = onPair,
                    visionSettings = visionSettings, visionPipeline = visionPipeline,
                    askController = askController, operationCoordinator = operations,
                    glassesViewModel = glassesViewModel, localAudioTests = localAudioTests, onMicTest = onMicTest,
                    navController = navController,
                )
                if (askController == null || currentDestination?.route != "ask/home") {
                    LocalPhotoPreviewSheet(visionPipeline)
                }
                extraSheets?.invoke()
            }
            if (currentDestination?.route == "ask/home" && askController != null && assistantPipeline != null) {
                com.cy01.companion.ask.AskActionRoute(askController, assistantPipeline, operations, engine, onVoiceModeChange)
            }
            StopFooter(
                summary = (if (stopFailure != null) stopFailure
                    else if (importPermissionPending) "Waiting for Wi-Fi permission. Stop cancels this import request."
                    else if (importState is com.cy01.companion.media.OnePhotoImportState.Running ||
                    importState is com.cy01.companion.media.OnePhotoImportState.TransportUnresponsive ||
                    (!busy && !stopping && observed.isEmpty() && !controls.bleCapturing))
                    com.cy01.companion.media.importStatus(importState, importStage, importCancelling) else null)
                    ?: footerSummary(stopping, busy, observed, controls.bleCapturing, stopFailure),
                stopLabel = "Stop", stoppingLabel = "Stopping…", stopEnabled = busy,
                stopping = stopping, onStop = operations::stop, compact = true, modifier = Modifier.testTag("shellStop"),
                actionLabel = if (controls.bleCapturing) "Disconnect to stop receiving" else null,
                actionEnabled = !controls.stopping, onAction = { connection.disconnect() },
            )
        }
    }
}

internal fun footerSummary(stopping: Boolean, busy: Boolean, observed: Set<String>, bleCapturing: Boolean,
    failure: String?): String = when {
    failure != null -> failure
    stopping -> "Stopping app-owned work; waiting for cleanup…"
    observed.isNotEmpty() -> "${observed.joinToString()} in progress. Stop can't interrupt it safely; it finishes its own cleanup." +
        if (busy) " Stop can cancel capture, requests and speech." else ""
    busy -> "Stop capture, requests and speech. Uploads already sent cannot be recalled."
    bleCapturing -> "Glasses microphone active. Disconnect to stop receiving."
    else -> "Nothing recording or sending"
}

/**
 * Slim by design — a state line, not a second screen. The voice screen adds
 * elapsed time and quality detail; this banner is the always-visible
 * guarantee, wherever the user has navigated.
 */
@Composable
private fun CaptureBanner(label: String, modifier: Modifier = Modifier) {
    val dotColor = GlassesTheme.colors.capture
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = GlassesTheme.colors.captureContainer,
        contentColor = GlassesTheme.colors.capture,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Semantic attention colour rather than a hardcoded red: the
            // theme can retint it without this screen knowing.
            Canvas(modifier = Modifier.size(10.dp)) {
                drawCircle(color = dotColor)
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )

        }
    }
}

/** Upload presentation predicates; the shell also observes requests still unwinding cancellation. */
internal fun showsCloudBanner(state: AssistantState): Boolean = state is AssistantState.Thinking

/** A photo is with the vision provider only while scene analysis is in progress. */
internal fun showsVisionCloudBanner(state: VisionNarrationState): Boolean =
    state is VisionNarrationState.AnalyzingScene

/**
 * Shown on every tab while a transcript is with the cloud provider.
 *
 * The shell keeps the upload visible after the user leaves the Voice tab.
 * Like the capture banner, it follows the active operation across tabs.
 *
 * Deliberately shown for [AssistantState.Thinking] only. That is the window in which the transcript
 * is actually with the provider. By [AssistantState.Speaking] the reply has already come back and
 * the exchange is over, so a banner claiming the transcript is in the cloud would be false — and an
 * indicator that overstates is worse than none, because it teaches people to ignore it.
 */
@Composable
private fun AssistantCloudBanner(modifier: Modifier = Modifier, provider: String? = null) {
    val dotColor = GlassesTheme.colors.upload
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = GlassesTheme.colors.uploadContainer,
        contentColor = GlassesTheme.colors.upload,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Canvas(modifier = Modifier.size(10.dp)) {
                drawCircle(color = dotColor)
            }
            Text(
                text = stringResource(R.string.assistant_cloud_indicator),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = provider ?: stringResource(R.string.assistant_cloud_note),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

/** Shown on every tab while a wearer-view photo is uploaded for scene analysis. */
@Composable
private fun VisionCloudBanner(modifier: Modifier = Modifier, provider: String? = null) {
    val dotColor = GlassesTheme.colors.upload
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = GlassesTheme.colors.uploadContainer,
        contentColor = GlassesTheme.colors.upload,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Canvas(modifier = Modifier.size(10.dp)) { drawCircle(color = dotColor) }
            Text(text = stringResource(R.string.vision_cloud_indicator), style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold)
            Text(text = provider ?: stringResource(R.string.vision_cloud_note), style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** One bottom-bar tab: where it goes, what it is called, what it looks like. */
private data class BottomDestination(
    val destination: Cy01Destination,
    val labelRes: Int,
    val icon: ImageVector,
)

private val bottomDestinations = listOf(
    BottomDestination(Cy01Destination.Ask, R.string.nav_ask, TabIcons.Ask),
    BottomDestination(Cy01Destination.Library, R.string.nav_library, TabIcons.Library),
    BottomDestination(Cy01Destination.Glasses, R.string.nav_glasses, TabIcons.Glasses),
)
