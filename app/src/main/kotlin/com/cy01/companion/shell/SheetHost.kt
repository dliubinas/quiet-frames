package com.cy01.companion.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private data class SheetEntry(
    val key: Any, val close: () -> Unit, val content: @Composable () -> Unit,
)

class SheetHostState {
    private val entries = mutableStateListOf<SheetEntry>()
    internal val hasSheet: Boolean get() = entries.isNotEmpty()
    internal fun add(key: Any, close: () -> Unit, content: @Composable () -> Unit) {
        entries.add(SheetEntry(key, close, content))
    }
    internal fun remove(key: Any) { entries.removeAll { it.key === key } }
    internal fun closeTop() { entries.lastOrNull()?.close?.invoke() }
    @Composable internal fun Render() { entries.lastOrNull()?.content?.invoke() }
}

private val LocalSheetHost = staticCompositionLocalOf<SheetHostState?> { null }

/** Bounded to the NavHost viewport. Chrome never belongs to the modal layer. */
@Composable
fun SheetHost(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val host = remember { SheetHostState() }
    val contentFocus = remember { FocusRequester() }
    var wasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(host.hasSheet) {
        if (wasOpen && !host.hasSheet) contentFocus.requestFocus()
        wasOpen = host.hasSheet
    }
    CompositionLocalProvider(LocalSheetHost provides host) {
        Box(modifier) {
            Box(Modifier.fillMaxSize().focusRequester(contentFocus).focusRestorer().focusGroup()
                .focusProperties { canFocus = !host.hasSheet }
                .then(if (host.hasSheet) Modifier.clearAndSetSemantics { } else Modifier)) {
                content()
            }
            if (host.hasSheet) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = .3f))
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent(PointerEventPass.Final).changes.forEach { it.consume() }
                            }
                        }
                    })
                host.Render()
            }
        }
    }
    // Register after the NavHost's handlers: modal Back must win over route Back.
    BackHandler(host.hasSheet) { host.closeTop() }
}

/** Adapts existing dialog content without changing provider/key or payload behavior. */
@Composable
fun ContentDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
) {
    val host = LocalSheetHost.current
    val key = remember { Any() }
    val close by rememberUpdatedState(onDismissRequest)
    val dialog by rememberUpdatedState<@Composable () -> Unit> {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        Surface(Modifier.fillMaxSize().focusProperties { onExit = { focus.requestFocus(); cancelFocusChange() } }.focusGroup().testTag("contentSheet")
            .semantics { paneTitle = "App dialog" }, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Box(Modifier.weight(1f)) { title() }
                    TextButton(onClick = close, modifier = Modifier.focusRequester(focus)) { Text("Close") }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) { text() }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    dismissButton?.invoke()
                    confirmButton()
                }
            }
        }
    }
    if (host == null) {
        // Standalone previews/tests can render the content without opening an OS window.
        dialog()
    } else {
        DisposableEffect(host, key) {
            host.add(key, { close() }, { dialog() })
            onDispose { host.remove(key) }
        }
    }
}
