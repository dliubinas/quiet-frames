package com.cy01.companion.library

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.cy01.companion.R
import com.cy01.companion.ui.components.Disclosure
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.cy01.companion.ui.components.ProvenanceBadge
import com.cy01.companion.ui.components.SmallPhotoBadge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

@Composable
fun LibraryDetail(item: LibraryItem, zone: ZoneId, previewReader: LibraryPreviewReader,
    onBack: () -> Unit, modifier: Modifier = Modifier, repository: LibraryRepository? = null) {
    val context = LocalContext.current
    val display = item.presentation(context::getString)
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.ux_back_to_library)) }
        Text(display.title, style = MaterialTheme.typography.headlineMedium)
        Text(Instant.ofEpochMilli(item.time).atZone(zone).format(java.time.format.DateTimeFormatter.ofPattern("d MMM uuuu · HH:mm")))
        when (item) {
            is LibraryItem.Voice -> {
                Text(stringResource(R.string.ux_current_words), style = MaterialTheme.typography.titleMedium); Text(item.excerpt)
                Disclosure(stringResource(R.string.original_words)) {
                    Text(item.row.text)
                    item.correction?.let { Text(stringResource(R.string.library_revision, it.revision)) }
                    if (repository?.mutations != null) {
                        val history by produceState<List<com.cy01.data.db.UtteranceCorrectionEntity>>(emptyList(), item) {
                            value = repository.mutations.correctionHistory(item.row.id)
                        }
                        history.forEach { Text(stringResource(R.string.library_revision_words, it.revision, it.correctedText)) }
                        if (history.size == 500) Text(stringResource(R.string.ux_showing_the_latest_500_revisions))
                    }
                }
            }
            is LibraryItem.Answer -> {
                Text(stringResource(R.string.ux_source_words), style = MaterialTheme.typography.titleMedium)
                Text(item.source?.row?.text ?: if (item.row.utteranceId == null) stringResource(R.string.ux_no_source_transcript_linked) else stringResource(R.string.ux_linked_transcript_unavailable))
                item.source?.let { Text(it.presentation(context::getString).processing) }
                Text(stringResource(R.string.ux_prompt_sent), style = MaterialTheme.typography.titleMedium)
                Text(item.row.prompt)
                Text(stringResource(R.string.ux_answer), style = MaterialTheme.typography.titleMedium)
                Text(item.row.responseText)
            }
            is LibraryItem.Asset -> {
                Text(display.excerpt)
                val preview by produceState<LibraryPreview?>(null, item, previewReader) {
                    value = withContext(Dispatchers.IO) { previewReader.coordinatedRead(item) }
                }
                when (val result = preview) {
                    null -> Text(stringResource(R.string.ux_reading_local_file))
                    LibraryPreview.Unavailable -> Text(stringResource(R.string.ux_file_unavailable_hint))
                    is LibraryPreview.FileInfo -> Text(stringResource(R.string.library_file_info, result.sizeBytes))
                    is LibraryPreview.Photo -> {
                        SmallPhotoBadge(stringResource(R.string.library_decoded_photo, result.width, result.height))
                        Image(result.bitmap.asImageBitmap(), contentDescription = stringResource(R.string.library_preview),
                            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp))
                    }
                }
            }
            is LibraryItem.PhotoAnswer -> {
                SmallPhotoBadge(stringResource(R.string.library_small_photo, item.row.thumbnailWidthPx, item.row.thumbnailHeightPx))
                Text(if (item.row.thumbnailMediaId == null) stringResource(R.string.ux_source_removed) else if (item.source?.file?.isFile != true) stringResource(R.string.ux_small_photo_file_missing) else stringResource(R.string.ux_small_photo_saved_on_this_phone))
                item.source?.let { source ->
                    val preview by produceState<LibraryPreview?>(null, source) {
                        value = withContext(Dispatchers.IO) { previewReader.coordinatedRead(source) }
                    }
                    (preview as? LibraryPreview.Photo)?.let { photo ->
                        Image(photo.bitmap.asImageBitmap(), stringResource(R.string.source_small_photo), Modifier.fillMaxWidth().heightIn(max = 320.dp))
                    }
                }
                Text(stringResource(R.string.ux_prompt_sent)); Text(item.row.prompt)
                Text(stringResource(R.string.ux_answer)); Text(item.row.responseText)
            }
        }
        Disclosure(stringResource(R.string.source_privacy)) {
            Text(display.location)
            Text(display.processing)
            Text(display.privacy)
            Disclosure(stringResource(R.string.technical_details)) {
                Text(item.provenance)
                Text(Instant.ofEpochMilli(item.time).atZone(zone).toString())
                if (item is LibraryItem.Asset) Text(item.name)
            }
        }
        repository?.let { LibraryActions(item, it) }
    }
}
