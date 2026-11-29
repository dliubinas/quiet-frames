package com.cy01.companion.diagnostics

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cy01.companion.trace.SessionNotes
import com.cy01.link.Cy01Session
import com.cy01.link.media.P2pNetworkCheck

/**
 * Wires [DiagnosticsViewModel] to [DiagnosticsScreen].
 *
 * The permission gate mirrors the media flow's: check the exact runtime
 * permission first, ask for it if missing, and start the check after the
 * system dialog. If the grant does not land, the diagnostic is still started —
 * it refuses with a visible `PERMISSION_DENIED` report and makes no P2P call,
 * which is the honest failure path rather than a silent no-op.
 */
@Composable
fun DiagnosticsRoute(
    session: Cy01Session,
    notes: SessionNotes,
    p2pCheck: P2pNetworkCheck,
    modifier: Modifier = Modifier,
    viewModel: DiagnosticsViewModel = viewModel(
        factory = DiagnosticsViewModel.factory(session, notes, p2pCheck),
    ),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.startP2pCheck()
    }
    DiagnosticsScreen(
        uiState = uiState,
        onNoteDraftChange = viewModel::updateNoteDraft,
        onAddNote = viewModel::addNote,
        onRunP2pCheck = {
            val required = p2pRequiredPermissions()
            if (required.all {
                    context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
                }
            ) {
                viewModel.startP2pCheck()
            } else {
                permissionLauncher.launch(required)
            }
        },
        onReleaseP2pDwell = viewModel::releaseP2pDwell,
        modifier = modifier,
    )
}

/** Exactly the permissions the import path needs, so the two gates agree. */
private fun p2pRequiredPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 33) {
    arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
} else {
    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
}
