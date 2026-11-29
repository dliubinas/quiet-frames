package com.cy01.companion.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cy01.companion.R
import com.cy01.link.transfer.ImportStage

@Composable
fun OriginalImportScreen(controller: OnePhotoImportController, onImport: (Boolean) -> Unit, onBack: () -> Unit) {
    val decision by controller.decision.collectAsStateWithLifecycle()
    val state by controller.state.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    val stage by controller.progress.collectAsStateWithLifecycle()
    val filename by controller.filename.collectAsStateWithLifecycle()
    val cancelling by controller.cancelling.collectAsStateWithLifecycle()
    val permissionPending by controller.permissionPending.collectAsStateWithLifecycle()
    DisposableEffect(controller) { onDispose { controller.dismiss() } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.original_import_back)) }
        val title = stringResource(R.string.original_import_title)
        Text(title, style = MaterialTheme.typography.headlineLarge)
        Text(stringResource(R.string.wifi_import_early_feature), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.original_import_album_warning))
        Text(stringResource(R.string.original_import_permit_warning))
        Text(stringResource(R.string.original_import_listing_requirement))
        Text(stringResource(R.string.original_import_restart_after_test))
        decision.counts?.let { Text(stringResource(R.string.original_import_fresh_counts, it.photos, it.videos, it.recordings)) }
        decision.reason?.takeUnless { it == (state as? OnePhotoImportState.Failed)?.reason }
            ?.let { Text(it.resolve(), color = MaterialTheme.colorScheme.error) }
        filename?.let { Text(stringResource(R.string.original_import_filename, it)) }
        if (!busy && state !is OnePhotoImportState.Finished && state !is OnePhotoImportState.Canceled && state !is OnePhotoImportState.ListingMismatch && state !is OnePhotoImportState.TransportUnresponsive) {
            OutlinedButton(onClick = controller::checkAlbum, enabled = !decision.checking) {
                Text(stringResource(if (decision.checking) R.string.original_import_checking else R.string.original_import_check))
            }
            Row {
                val checkboxLabel = stringResource(R.string.original_import_acknowledge_description)
                Checkbox(decision.acknowledged, controller::acknowledge,
                    modifier = Modifier.semantics { contentDescription = checkboxLabel },
                    enabled = decision.reason == null && !decision.checking)
                Text(stringResource(R.string.original_import_acknowledge),
                    Modifier.padding(top = 12.dp))
            }
            Button(onClick = { onImport(decision.acknowledged) }, enabled = decision.canImport && !permissionPending) { Text(title) }
            if (permissionPending) Text(stringResource(R.string.original_import_permission_pending))
        }
        importStatus(state, stage, cancelling)?.let { Text(it) }
        if (busy) OutlinedButton(onClick = controller::cancel, enabled = !cancelling && stage != ImportStage.Cleanup) { Text(stringResource(R.string.original_import_cancel)) }
        (state as? OnePhotoImportState.Finished)?.let {
            Text(stringResource(R.string.original_import_photo_details, it.photo.width, it.photo.height, it.photo.sizeBytes))
            com.cy01.companion.ui.components.Disclosure(stringResource(R.string.technical_details)) {
                Text(stringResource(R.string.original_import_sha256, it.photo.sha256), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun ImportMessage.resolve(): String = when (this) {
    is ImportMessage.Resource -> stringResource(id)
    is ImportMessage.Detail -> text
}

@Composable
internal fun importStatus(state: OnePhotoImportState, stage: ImportStage?, cancelling: Boolean): String? = when (state) {
    OnePhotoImportState.Ready -> null
    OnePhotoImportState.Running -> stringResource(when {
        stage == ImportStage.Cleanup -> R.string.original_import_cleaning_up
        cancelling -> R.string.original_import_cancelling
        stage == ImportStage.Entering -> R.string.original_import_entering
        stage == ImportStage.Listing -> R.string.original_import_listing
        stage == ImportStage.Receiving -> R.string.original_import_receiving
        stage == ImportStage.SavingAndVerifying -> R.string.original_import_verifying
        else -> R.string.original_import_starting
    })
    is OnePhotoImportState.Finished -> importStatusWithCleanup(
        stringResource(R.string.original_import_saved), state.cleanupWarning, R.string.original_import_cleanup_completed,
    )
    is OnePhotoImportState.Canceled -> importStatusWithCleanup(
        stringResource(R.string.original_import_canceled), state.cleanupWarning, R.string.original_import_cleanup_no_photo,
    )
    is OnePhotoImportState.ListingMismatch -> importStatusWithCleanup(
        stringResource(R.string.original_import_listing_mismatch), state.cleanupWarning, R.string.original_import_cleanup_completed,
    )
    is OnePhotoImportState.Failed -> importStatusWithCleanup(state.reason.resolve(), state.cleanupWarning)
    is OnePhotoImportState.TransportUnresponsive -> stringResource(
        if (state.photo != null) R.string.original_import_unresponsive_saved else R.string.original_import_unresponsive_no_photo,
    )
}

@Composable
private fun importStatusWithCleanup(status: String, warning: String?, @androidx.annotation.StringRes success: Int? = null): String =
    when {
        warning != null -> "$status ${stringResource(R.string.original_import_cleanup_warning, warning)}"
        success != null -> "$status ${stringResource(success)}"
        else -> status
    }
