package com.cy01.companion.library

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.saveable.rememberSaveable
import com.cy01.companion.R
import androidx.compose.ui.unit.dp
import com.cy01.companion.ui.components.*
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter

@Composable
fun LibraryScreen(
    state: LibraryUiState, onQuery: (String) -> Unit, onType: (LibraryType) -> Unit,
    onRange: (LibraryRange) -> Unit, onDay: (LocalDate?) -> Unit,
    onRefresh: () -> Unit, onOpen: (String) -> Unit, modifier: Modifier = Modifier,
    onPinned: (Boolean) -> Unit = {}, cleanup: List<com.cy01.data.db.PendingFileDeletionEntity> = emptyList(),
    onRetry: (String) -> Unit = {},
    onOlderPhotos: () -> Unit = {},
    onImportOriginal: () -> Unit = {},
    onAsk: () -> Unit = {},
) {
    var dayPicker by remember { mutableStateOf(false) }
    var options by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text(stringResource(R.string.nav_library), style = MaterialTheme.typography.headlineLarge)
            Text(stringResource(R.string.ux_saved_words_answers_and_local_files), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { options = !options }) { Text(stringResource(R.string.library_options)) }
        }
        item {
            OutlinedTextField(state.filter.query, onQuery, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.ux_search_library)) }, singleLine = true)
        }
        if (options) item {
            TextButton(onClick = onImportOriginal) { Text(stringResource(R.string.ux_import_one_original)) }
            SegmentedControl(listOf(SegmentOption("DAY", stringResource(R.string.ux_day)), SegmentOption("WEEK", stringResource(R.string.ux_week))),
                state.filter.range.name, { onRange(LibraryRange.valueOf(it)) })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { dayPicker = true }) { Text(stringResource(R.string.library_choose_day, (state.filter.day ?: state.today).format(DateTimeFormatter.ofPattern("d MMM uuuu")))) }
                TextButton(onClick = { onDay(null) }) { Text(stringResource(R.string.ux_today)) }
                TypeChip(stringResource(R.string.ux_all_dates), state.filter.range == LibraryRange.ALL, { onRange(LibraryRange.ALL) })
                TextButton(onClick = onRefresh) { Text(stringResource(R.string.ux_refresh_local_files)) }
            }
            Text(stringResource(R.string.library_dates, state.zone.id), style = MaterialTheme.typography.bodySmall)
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LibraryType.entries.forEach { type -> TypeChip(stringResource(when (type) {
                    LibraryType.ALL -> R.string.library_all
                    LibraryType.VOICE -> R.string.library_voice
                    LibraryType.ANSWERS -> R.string.library_answers
                    LibraryType.FILES -> R.string.library_files
                }), state.filter.type == type, { onType(type) }) }
                TypeChip(stringResource(R.string.ux_pinned), state.filter.pinned, { onPinned(!state.filter.pinned) })
            }
        }
        if (cleanup.isNotEmpty()) item {
            Text(cleanupSummary(cleanup.size, context::getString))
            TextButton(onClick = { onRetry("") }) { Text(stringResource(R.string.ux_run_local_cleanup)) }
            cleanup.filter { it.state == "BLOCKED" }.take(32).forEach { row ->
                Text(stringResource(R.string.cleanup_blocked))
                Disclosure(stringResource(R.string.technical_details)) { Text(row.lastErrorCode.orEmpty()) }
                TextButton(onClick = { onRetry(row.id) }) { Text(stringResource(R.string.ux_retry_local_cleanup)) }
            }
        }
        when (val read = state.read) {
            LibraryRead.Loading -> item { Text(stringResource(R.string.ux_reading_local_history)) }
            LibraryRead.Unavailable -> item {
                Notice(NoticeKind.Error, stringResource(R.string.ux_storage_unavailable), stringResource(R.string.ux_storage_retention_hint),
                    actionLabel = stringResource(R.string.ux_try_reading_again), onAction = onRefresh)
            }
            is LibraryRead.Ready -> {
                item { Text(stringResource(R.string.library_item_count, state.groups.sumOf { it.items.size })) }
                if (read.limited) item {
                    Text(stringResource(R.string.ux_library_limits))
                    TextButton(onClick = onOlderPhotos) { Text(stringResource(R.string.ux_load_older_photo_answers)) }
                }
                if (read.totalSaved == 0) item {
                    Notice(NoticeKind.Info, stringResource(R.string.ux_nothing_saved), stringResource(R.string.ux_library_empty_hint),
                        actionLabel = stringResource(R.string.ux_go_to_ask), onAction = onAsk)
                } else if (state.groups.isEmpty()) item {
                    Notice(NoticeKind.Info, stringResource(R.string.ux_no_results), stringResource(R.string.ux_library_no_results_hint),
                        actionLabel = stringResource(R.string.ux_clear_filters), onAction = { onQuery(""); onType(LibraryType.ALL); onPinned(false); onRange(LibraryRange.ALL) })
                }
                state.groups.forEach { group ->
                    item(key = "date:${group.date}") { Text(group.label, style = MaterialTheme.typography.headlineSmall) }
                    items(group.items, key = { it.key }) { item ->
                        val display = item.presentation(context::getString)
                        MomentCard(MomentKey(when (item.type) {
                            LibraryType.VOICE -> MomentType.Transcript
                            LibraryType.ANSWERS -> MomentType.Conversation
                            else -> MomentType.Photo
                        }, item.key),
                            timestamp = Instant.ofEpochMilli(item.time).atZone(state.zone).format(DateTimeFormatter.ofPattern("HH:mm")) +
                                if (item is LibraryItem.Asset && item.fileTime) stringResource(R.string.library_file_time) else "",
                            title = display.title, excerpt = display.excerpt, storageState = display.location,
                            processingOrigin = display.processing, openDescription = stringResource(R.string.library_open, display.title),
                            onOpen = { onOpen(it.value) })
                    }
                }
            }
        }
    }
    if (dayPicker) LibraryDayPicker(state.filter.day ?: state.today, onDay = { onDay(it); dayPicker = false },
        onDismiss = { dayPicker = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryDayPicker(day: LocalDate, onDay: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    // Material date pickers encode a calendar date as midnight UTC, not a local instant.
    val picker = rememberDatePickerState(initialSelectedDateMillis = day.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli())
    DatePickerDialog(onDismissRequest = onDismiss,
        confirmButton = { TextButton(enabled = picker.selectedDateMillis != null, onClick = {
            picker.selectedDateMillis?.let { onDay(Instant.ofEpochMilli(it).atZone(java.time.ZoneOffset.UTC).toLocalDate()) }
        }) { Text(stringResource(R.string.ux_choose)) } }, dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ux_cancel)) } }) {
        DatePicker(picker)
    }
}
