package com.cy01.companion.library

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

@Composable
fun LibraryRoute(repository: LibraryRepository, modifier: Modifier = Modifier,
    onImportOriginal: () -> Unit = {},
    onAsk: () -> Unit = {},
    model: LibraryViewModel = viewModel(factory = LibraryViewModel.factory(repository))) {
    val state by model.state.collectAsStateWithLifecycle()
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    // Keep only an identity in saved state. Full source text and bitmaps never go into navigation state.
    val all by remember(repository) { repository.observe() }.collectAsStateWithLifecycle(LibraryRead.Loading)
    val restored by produceState<LibraryItem?>(null, selectedKey, all) {
        value = null
        val key = selectedKey ?: return@produceState
        val source = when {
            key.startsWith("utterance:") -> key.replaceFirst("utterance:", "u:")
            key.startsWith("turn:") -> key.replaceFirst("turn:", "t:")
            key.startsWith("media:") -> key.replaceFirst("media:", "m:")
            key.startsWith("vision:") -> key.replaceFirst("vision:", "v:")
            else -> return@produceState
        }
        value = repository.mutations?.detail(source)
    }
    val selected = (all as? LibraryRead.Ready)?.items?.firstOrNull { it.key == selectedKey } ?: restored
    BackHandler(selectedKey != null) { selectedKey = null }
    val cleanup by remember(repository) { repository.cleanup }.collectAsStateWithLifecycle(emptyList())
    if (selected != null) LibraryDetail(selected, state.zone, repository.previewReader, { selectedKey = null }, modifier, repository)
    else LibraryScreen(state, model::query, model::type, model::range, model::day, model::refresh,
        { selectedKey = it }, modifier, onPinned = model::pinned, cleanup = cleanup, onRetry = { id -> model.retry(id) },
        onOlderPhotos = repository::loadOlderPhotos, onImportOriginal = onImportOriginal, onAsk = onAsk)
}
