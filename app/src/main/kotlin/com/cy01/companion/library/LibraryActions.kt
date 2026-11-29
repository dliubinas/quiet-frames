package com.cy01.companion.library

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cy01.companion.shell.ContentDialog
import kotlinx.coroutines.launch

@Composable
fun LibraryActions(item: LibraryItem, repository: LibraryRepository) {
    val mutations = repository.mutations ?: return
    val scope = rememberCoroutineScope()
    var editor by remember(item.key) { mutableStateOf<String?>(null) }
    var text by remember(item.key) { mutableStateOf("") }
    var preview by remember(item.key) { mutableStateOf<DeletePreview?>(null) }
    var busy by remember(item.key) { mutableStateOf(false) }
    var message by remember(item.key) { mutableStateOf<String?>(null) }
    val reason = mutations.unavailableReason()
    val key = item.sourceKey
    val writable = reason == null && key != null && !busy
    fun work(success: String = "Saved on this phone", action: suspend () -> Unit) {
        busy = true
        scope.launch {
            try { action(); repository.refresh(); message = success }
            catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                message = "Change refused or storage unavailable. Refresh and try again."
            } finally { busy = false }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        reason?.let { Text(it) }
        if (key == null) Text("This file has no saved source record; record changes are disabled.")
        if (item is LibraryItem.Asset && mutations.assets.relative(item.records.singleOrNull()?.localUri.orEmpty()) == null)
            Text("Deleting a saved record keeps its file.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = writable, onClick = { text = item.metadata?.title.orEmpty(); editor = "title" }) { Text("Edit title") }
            TextButton(enabled = writable, onClick = { work { mutations.pin(key!!, item.metadata?.pinned != true) } }) {
                Text(if (item.metadata?.pinned == true) "Unpin" else "Pin")
            }
            if (item is LibraryItem.Voice) TextButton(enabled = writable,
                onClick = { text = item.excerpt; editor = "words" }) { Text("Correct words") }
            TextButton(enabled = writable, onClick = {
                busy = true
                scope.launch {
                    try { preview = mutations.preview(key!!) }
                    catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        message = "Delete preview unavailable. No changes made."
                    } finally { busy = false }
                }
            }) { Text("Delete from phone") }
        }
        message?.let { Text(it) }
        if (item is LibraryItem.Asset) OriginalDeletionAction(item, repository)
    }
    if (editor != null) ContentDialog(onDismissRequest = { if (!busy) editor = null }, title = {
        Text(if (editor == "title") "Edit title" else "Correct words")
    }, confirmButton = {
        TextButton(enabled = !busy, onClick = { editor = null }) { Text("Cancel") }
        TextButton(enabled = writable && (editor == "title" || text.isNotBlank()), onClick = {
            val mode = editor
            work {
                if (mode == "title") mutations.title(key!!, text) else mutations.correct((item as LibraryItem.Voice).row.id, text)
                editor = null
            }
        }) { Text("Save") }
    }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            OutlinedTextField(text, { text = it }, maxLines = 5, label = { Text(if (editor == "title") "Owner title (up to 100 characters)" else "Corrected words") })
            Text(if (editor == "title") "Clearing the title restores the default. Source words and answers stay unchanged."
                else "Every edit is kept with the original recognition. Previously sent prompts stay unchanged.")
        }
    })
    preview?.let { selected ->
        ContentDialog(onDismissRequest = { if (!busy) preview = null }, title = { Text("Delete this item from phone?") }, confirmButton = {
            TextButton(enabled = !busy, onClick = { preview = null }) { Text("Cancel") }
            TextButton(enabled = writable, onClick = { work("Removed from Library") { mutations.delete(selected); preview = null } }) { Text("Delete permanently") }
        }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("This item only. Delete is final: no trash or undo. Linked items and full-resolution originals stay.")
                if (item is LibraryItem.Voice) Text("The raw recognition and all its corrections will be removed. Retained answers may still contain these words in their prompts.")
                Text("${selected.retainedLinks} linked answers retained.")
                Text(if (selected.file == null) "The file stays on this phone." else if (selected.shared)
                    "The shared small-photo file stays until its last saved reference is deleted." else
                    "Its small-photo file will be removed after the database commits. Cleanup may remain pending.")
                Text("This cannot recall cloud uploads or touch the glasses.")
            }
        })
    }
}

@Composable
private fun OriginalDeletionAction(item: LibraryItem.Asset, repository: LibraryRepository) {
    val deletions = repository.originalDeletions ?: return
    val selection = deletions.selection(item) ?: return
    val scope = rememberCoroutineScope()
    var reason by remember(selection) { mutableStateOf<String?>("Checking original deletion availability…") }
    var preview by remember(selection) { mutableStateOf<OriginalDeletePreview?>(null) }
    var busy by remember(selection) { mutableStateOf(false) }
    var message by remember(selection) { mutableStateOf<String?>(null) }
    LaunchedEffect(selection, item, deletions) {
        deletions.availabilityChanges.collect { reason = deletions.unavailableReason(selection) }
    }
    fun refused(failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        message = (failure as? OriginalDeletionRefused)?.message ?: "Local storage unavailable; original deletion was refused."
    }
    reason?.let { Text(it) }
    TextButton(enabled = reason == null && !busy, onClick = {
        busy = true
        scope.launch {
            try { preview = deletions.preview(selection); message = null }
            catch (failure: Exception) { refused(failure) }
            finally { busy = false }
        }
    }) { Text("Delete original from phone…") }
    message?.let { Text(it) }
    preview?.let { selected ->
        ContentDialog(onDismissRequest = { if (!busy) preview = null }, title = { Text("Delete original from phone?") }, confirmButton = {
            TextButton(enabled = !busy, onClick = { preview = null }) { Text("Cancel") }
            TextButton(enabled = !busy && reason == null, onClick = {
                busy = true
                scope.launch {
                    try {
                        val complete = deletions.delete(selected)
                        preview = null
                        repository.refresh()
                        message = if (complete) "Original deleted from this phone." else "Removal pending; cleanup remains tracked in Library."
                    } catch (failure: Exception) { refused(failure); preview = null; repository.refresh() }
                    finally { busy = false }
                }
            }) { Text("Delete original permanently") }
        }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${selected.name} · ${selected.identity.size} bytes")
                Text("This permanently deletes this phone's copy. It can't be undone: no trash or undo. The glasses may no longer have this photo.")
                Text("Linked answers and their small photos stay. ${selected.retainedAnswers.size} directly linked answers retained.")
                Text("No command is sent to the glasses. This cannot recall cloud uploads.")
                reason?.let { Text(it) }
            }
        })
    }
}
