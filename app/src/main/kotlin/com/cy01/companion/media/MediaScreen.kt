package com.cy01.companion.media

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cy01.companion.R
import com.cy01.link.Cy01Telemetry
import com.cy01.link.LocalMediaItem
import com.cy01.link.MediaSyncState
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MediaScreen(
    localItems: List<LocalMediaItem>,
    telemetry: Cy01Telemetry,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    deletionTestState: DeletionTestState = DeletionTestState.Ready,
    onRunDeletionTest: (Boolean) -> Unit = {},
    onePhotoImportState: OnePhotoImportState = OnePhotoImportState.Ready,
    onRunPhotoImport: (Boolean) -> Unit = {},
    showExperiments: Boolean = true,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item { GlassesMediaSection(telemetry = telemetry) }

        if (showExperiments) item {
            DeletionTestSection(state = deletionTestState, onRun = onRunDeletionTest)
        }
        if (showExperiments) item { OnePhotoImportSection(onePhotoImportState, onRunPhotoImport) }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.media_section_gallery),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                IconButton(onClick = onRefresh) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Refresh",
                    )
                }
            }
        }

        if (localItems.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.media_gallery_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
        } else {
            items(localItems, key = { it.file.absolutePath }) { mediaItem ->
                MediaItemCard(item = mediaItem)
            }
        }
    }
}

/** The glasses' media counts. */
@Composable
private fun GlassesMediaSection(telemetry: Cy01Telemetry) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.media_section_glasses),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Photos: ${telemetry.photos ?: "unknown"} ? Videos: ${telemetry.videos ?: "unknown"} ? Audio: ${telemetry.recordings ?: "unknown"}" ,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text("Last reported counts; freshness unknown. Local files below are separate from glasses storage.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun MediaItemCard(item: LocalMediaItem) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ThumbnailView(
                file = item.file,
                isPhoto = item.isPhoto,
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(8.dp)),
            )

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(modifier = Modifier.height(4.dp))
                val sizeKb = item.sizeBytes / 1024.0
                val dateStr = remember(item.lastModifiedEpochMs) {
                    val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                    sdf.format(Date(item.lastModifiedEpochMs))
                }
                Text(
                    text = "${stringResource(R.string.media_item_size, sizeKb)} • $dateStr",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ThumbnailView(
    file: File,
    isPhoto: Boolean,
    modifier: Modifier = Modifier,
) {
    val bitmap = remember(file.absolutePath) {
        if (isPhoto && file.exists()) {
            try {
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
    }

    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = file.name,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * List-only test that must qualify the glasses for full-resolution import.
 */
@Composable
private fun DeletionTestSection(state: DeletionTestState, onRun: (Boolean) -> Unit) {
    var confirmed by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.album_safety_test_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.wifi_import_early_feature), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.album_safety_test_description), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.album_safety_test_media_warning), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.album_safety_test_recovery), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.original_import_restart_after_test), style = MaterialTheme.typography.bodyMedium)
        when (state) {
            DeletionTestState.Ready -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = confirmed, onCheckedChange = { confirmed = it })
                    Text(stringResource(R.string.album_safety_test_acknowledge))
                }
                Button(onClick = { onRun(confirmed) }, enabled = confirmed) { Text(stringResource(R.string.album_safety_test_run)) }
            }
            is DeletionTestState.Refused -> Text(stringResource(state.reason), color = MaterialTheme.colorScheme.error)
            is DeletionTestState.Running -> Text(stringResource(R.string.album_safety_test_running))
            is DeletionTestState.Finished -> {
                Text(state.result?.summary ?: stringResource(R.string.album_safety_test_result_save_failed), fontWeight = FontWeight.SemiBold)
                state.trail.forEach { Text("- $it", style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
private fun OnePhotoImportSection(state: OnePhotoImportState, onRun: (Boolean) -> Unit) {
    var confirmed by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.album_safety_import_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.album_safety_import_description))
        when (state) {
            OnePhotoImportState.Ready -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = confirmed, onCheckedChange = { confirmed = it })
                    Text(stringResource(R.string.album_safety_import_acknowledge))
                }
                Button(onClick = { onRun(confirmed) }, enabled = confirmed) { Text(stringResource(R.string.album_safety_import_open)) }
            }
            is OnePhotoImportState.Finished -> {
                ThumbnailView(state.photo.file, true, Modifier.size(160.dp))
                Text("${state.photo.file.name}: ${state.photo.width} × ${state.photo.height}, ${state.photo.sizeBytes} bytes")
                Text("SHA-256: ${state.photo.sha256}")
                state.cleanupWarning?.let { Text(stringResource(R.string.original_import_cleanup_warning, it), color = MaterialTheme.colorScheme.error) }
            }
            else -> importStatus(state, null, false)?.let {
                Text(
                    it,
                    color = if (state is OnePhotoImportState.Failed || state is OnePhotoImportState.TransportUnresponsive)
                        MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified,
                )
            }
        }
    }
}
