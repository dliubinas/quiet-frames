package com.cy01.companion.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cy01.companion.theme.CardTitle
import com.cy01.companion.theme.GlassesTheme

/** Storage location and processing origin are separate facts, displayed verbatim. */
@Composable
fun ProvenanceBadge(storageLocation: String, processingOrigin: String, modifier: Modifier = Modifier) {
    Surface(
        modifier, shape = MaterialTheme.shapes.extraSmall,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(storageLocation, style = MaterialTheme.typography.labelMedium)
            Text(processingOrigin, style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** Accessible source-size text. Preview size never determines this label. */
@Composable
fun SmallPhotoBadge(label: String, modifier: Modifier = Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.extraSmall, color = GlassesTheme.colors.photo,
        contentColor = MaterialTheme.colorScheme.onSurface) {
        Text(label, modifier = Modifier.padding(8.dp), style = MaterialTheme.typography.labelMedium)
    }
}

enum class NoticeKind { Info, Warning, Error }

@Composable
fun Notice(
    kind: NoticeKind, title: String, body: String, modifier: Modifier = Modifier,
    actionLabel: String? = null, actionEnabled: Boolean = true, onAction: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val semantic = GlassesTheme.colors
    val (background, foreground) = when (kind) {
        NoticeKind.Info -> colors.surfaceContainerLow to colors.onSurface
        NoticeKind.Warning -> semantic.uploadContainer to semantic.upload
        NoticeKind.Error -> colors.errorContainer to colors.onErrorContainer
    }
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = background, contentColor = foreground) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = CardTitle)
            Text(body, style = MaterialTheme.typography.bodyMedium)
            if (actionLabel != null) PrimaryAction(actionLabel, onAction, enabled = actionEnabled)
        }
    }
}
