package com.cy01.companion

import android.os.Bundle
import android.Manifest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import com.cy01.companion.shell.ContentDialog
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.cy01.link.companion.Cy01AssociationManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.cy01.companion.theme.Cy01Theme
import com.cy01.companion.trace.SessionNotes
import com.cy01.companion.voice.VoiceModeController
import com.cy01.link.Cy01Session

/**
 * Shell activity: theme, top bar, bottom navigation and the Compose host.
 *
 * Everything that must outlive an activity instance — the session, the voice
 * pipeline, the session trace — is owned by [Cy01Application], so a system
 * recreation neither orphans the trace nor silently keeps a capture running
 * without its indicator. This class is a view onto that process state.
 */
class MainActivity : ComponentActivity() {
    private val app get() = application as Cy01Application
    private val associations by lazy { Cy01AssociationManager(this) }
    private var associatedChoices by mutableStateOf<List<String>>(emptyList())
    private var pendingMicTest = false
    private var voicePermissionGeneration: Long? = null
    private var pairAfterPermission = false
    private var pendingDeletionTest = false
    private var pendingPhotoImport = false
    private var photoImportRevision: Long? = null
    private var photoImportStopGeneration: Long? = null
    private val modelPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) app.importVoiceModel(uri)
    }
    private val voicePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val micTest = pendingMicTest
        pendingMicTest = false
        val generation = voicePermissionGeneration
        voicePermissionGeneration = null
        if (generation != app.operationCoordinator.startGeneration || !app.operationCoordinator.startsAllowed) return@registerForActivityResult
        if (voiceRequiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            if (micTest) app.localAudioTests.startMicTest() else app.requestVoiceMode(true)
        } else app.voiceMode.reportFailure("Microphone, Bluetooth and notification permissions are required for voice mode")
    }

    private fun voiceRequiredPermissions() = (requiredPermissions() + Manifest.permission.RECORD_AUDIO).toTypedArray()

    private fun requestMicTest() {
        if (!app.operationCoordinator.startsAllowed || app.operationCoordinator.busy.value) return
        val permissions = voiceRequiredPermissions()
        if (permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) app.localAudioTests.startMicTest()
        else {
            pendingMicTest = true
            voicePermissionGeneration = app.operationCoordinator.startGeneration
            voicePermissions.launch(permissions)
        }
    }

    private fun requestVoiceMode(on: Boolean) {
        pendingMicTest = false
        if (!on) { voicePermissionGeneration = null; app.requestVoiceMode(false); return }
        if (!app.operationCoordinator.startsAllowed) return
        val permissions = voiceRequiredPermissions()
        if (permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) app.requestVoiceMode(true)
        else { voicePermissionGeneration = app.operationCoordinator.startGeneration; voicePermissions.launch(permissions) }
    }
    // The deletion test needs Wi-Fi Direct access; it runs only after the owner's confirmed
    // press and, if needed, the permission grant that follows it.
    private val mediaPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val pending = pendingDeletionTest
        val import = pendingPhotoImport
        val revision = photoImportRevision
        val generation = photoImportStopGeneration
        photoImportRevision = null
        photoImportStopGeneration = null
        pendingDeletionTest = false
        pendingPhotoImport = false
        if (!pending && !import) return@registerForActivityResult
        if (mediaRequiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED } && (pending || import)) {
            if (pending) app.deletionTest.run(ownerConfirmedOneExpendablePhoto = true)
            if (import && revision != null && generation == app.operationCoordinator.startGeneration &&
                app.onePhotoImport.permissionFinished(revision))
                app.onePhotoImport.run(ownerConfirmedAlbumMayBeErased = true, revision = revision)
        } else {
            if (import) app.onePhotoImport.dismiss()
            app.connection.report(if (import) "Wi-Fi permission was not granted; original import did not start."
                else "Wi-Fi permission was not granted; the deletion test did not start.")
        }
    }

    private fun requestPhotoImport(confirmed: Boolean) {
        if (!confirmed || !app.operationCoordinator.startsAllowed) return
        val revision = app.onePhotoImport.decision.value.revision
        if (app.onePhotoImport.validateDecision(revision).isFailure) return
        val required = mediaRequiredPermissions()
        if (required.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            app.onePhotoImport.run(ownerConfirmedAlbumMayBeErased = true, revision = revision)
        } else {
            if (!app.onePhotoImport.permissionRequested(revision)) return
            pendingPhotoImport = true
            photoImportRevision = revision
            photoImportStopGeneration = app.operationCoordinator.startGeneration
            mediaPermissions.launch(required)
        }
    }

    private fun requestDeletionTest(confirmed: Boolean) {
        if (!confirmed) return
        val required = mediaRequiredPermissions()
        if (required.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            app.deletionTest.run(ownerConfirmedOneExpendablePhoto = true)
        } else {
            pendingDeletionTest = true
            mediaPermissions.launch(required)
        }
    }

    private fun mediaRequiredPermissions() = if (Build.VERSION.SDK_INT >= 33)
        arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES) else
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            chooseConnection(pairAfterPermission)
        } else app.connection.report("Allow Nearby devices and notifications in app settings to connect and show capture status.")
    }
    private val picker = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            runCatching { associations.selectedAddress(result.data) }
                .onSuccess { address ->
                    if (address != null) app.connection.connectTo(address)
                    else app.connection.report("No associated glasses were returned. Please select them again.")
                }.onFailure { app.connection.report(it.message ?: "Could not read the selected glasses.") }
        } else app.connection.report("Device selection cancelled.")
    }

    private fun requiredPermissions() = buildList {
        add(Manifest.permission.BLUETOOTH_CONNECT)
        // App policy, not an Android BLE requirement: unsolicited BLE microphone
        // reports need a background indicator because Android shows no mic privacy dot.
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun requestConnection(pair: Boolean) {
        pairAfterPermission = pair
        val missing = requiredPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) permissions.launch(missing.toTypedArray()) else chooseConnection(pair)
    }

    private fun chooseConnection(pair: Boolean) {
        runCatching {
            val known = associations.associations
            when {
                pair || known.isEmpty() -> associations.associate(
                    onPending = { sender ->
                        if (!isFinishing && !isDestroyed) {
                            runCatching { picker.launch(IntentSenderRequest.Builder(sender).build()) }
                                .onFailure { app.connection.report(it.message ?: "Could not open device selection.") }
                        }
                    },
                    onFailure = { app.connection.report(it) },
                )
                known.size == 1 -> app.connection.connectTo(known.single())
                else -> associatedChoices = known
            }
        }.onFailure { app.connection.report(it.message ?: "Device selection is unavailable.") }
    }

    override fun onStart() {
        super.onStart()
        (application as Cy01Application).armGestureBridge()
    }

    override fun onStop() {
        (application as Cy01Application).disarmGestureBridge()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pairAfterPermission = savedInstanceState?.getBoolean("pairAfterPermission") ?: false
        pendingDeletionTest = savedInstanceState?.getBoolean("pendingDeletionTest") ?: false
        // An acknowledgement/permission request is never restored across Activity recreation.
        pendingPhotoImport = false
        if (savedInstanceState != null && app.onePhotoImport.permissionPending.value) app.onePhotoImport.dismiss()
        val app = application as Cy01Application
        setContent {
            Cy01Theme {
                Cy01App(
                    session = app.session,
                    voiceMode = app.voiceMode,
                    notes = app.notes,
                    mediaCoordinator = app.mediaCoordinator,
                    deletionTest = app.deletionTest,
                    onRunDeletionTest = ::requestDeletionTest,
                    onePhotoImport = app.onePhotoImport,
                    onRunPhotoImport = ::requestPhotoImport,
                    p2pCheck = app.observedP2pCheck,
                    operationCoordinator = app.operationCoordinator,
                    askController = app.askController,
                    glassesViewModel = app.glassesViewModel,
                    localAudioTests = app.localAudioTests,
                    onMicTest = ::requestMicTest,
                    extraSheets = {
                        if (associatedChoices.isNotEmpty()) ContentDialog(
                            onDismissRequest = { associatedChoices = emptyList() },
                            title = { Text("Choose associated glasses") },
                            text = {
                                Column(Modifier.verticalScroll(rememberScrollState())) {
                                    associatedChoices.forEach { address ->
                                        TextButton(onClick = { associatedChoices = emptyList(); app.connection.connectTo(address) }) {
                                            Text("Glasses ending ${address.takeLast(5)}")
                                        }
                                    }
                                }
                            }, confirmButton = {},
                        )
                    },
                    connection = app.connection,
                    visionSettings = app.visionSettings,
                    visionPipeline = app.visionPipeline,
                    assistantPipeline = app.assistantPipeline,
                    assistantSettings = app.assistantSettings,
                    assistantTurns = app.assistantTurns,
                    onConnect = { requestConnection(pair = false) },
                    onPair = { requestConnection(pair = true) },
                    onVoiceModeChange = ::requestVoiceMode,
                    onImportVoiceModel = { modelPicker.launch(arrayOf("application/zip", "application/octet-stream")) },
                    voiceSetupStatus = app.voiceSetupStatus,
                    activeVoiceEngine = app.activeVoiceEngine,
                    onSelectVoiceEngine = app::selectVoiceEngine,
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pairAfterPermission", pairAfterPermission)
        outState.putBoolean("pendingDeletionTest", pendingDeletionTest)
        super.onSaveInstanceState(outState)
    }
}
