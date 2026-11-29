package com.cy01.companion.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.cy01.companion.theme.CardTitle

/** Each fact is independently observed and formatted by the caller. */
data class StatusFacts(
    val controls: String, val input: String, val output: String,
    val battery: String, val batteryFreshness: String,
    val textCloud: String, val imageCloud: String,
)

@Composable
fun StatusCard(
    facts: StatusFacts, expandDescription: String, onExpand: () -> Unit,
    modifier: Modifier = Modifier, compact: Boolean = false, enabled: Boolean = true,
) {
    Surface(
        onClick = onExpand, enabled = enabled,
        modifier = modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)
            .semantics { contentDescription = expandDescription },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        val values = listOf(
            facts.controls, facts.input, facts.output, facts.battery,
            facts.batteryFreshness, facts.textCloud, facts.imageCloud,
        ).filter { it.isNotBlank() }
        if (compact) {
            FlowRow(
                Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) { values.forEach { Text(it, style = MaterialTheme.typography.labelMedium) } }
        } else {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                values.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

enum class MomentType { Transcript, Conversation, Photo }
data class MomentKey(val type: MomentType, val value: String)

/** Read-only open callback with the caller's stable typed identity. No implicit save. */
@Composable
fun MomentCard(
    key: MomentKey, timestamp: String, title: String, excerpt: String,
    storageState: String, processingOrigin: String,
    openDescription: String, onOpen: (MomentKey) -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true,
    image: (@Composable () -> Unit)? = null,
) {
    Surface(
        onClick = { onOpen(key) }, enabled = enabled,
        modifier = modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)
            .semantics { contentDescription = openDescription },
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(timestamp, style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(title, style = CardTitle)
            if (image != null) image()
            Text(excerpt, style = MaterialTheme.typography.bodyLarge)
            Text(storageState, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(processingOrigin, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.material3.HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

enum class TurnSpeaker { Owner, Answer }

/** Checked/original words and provider/payload disclosures remain caller-supplied. */
@Composable
fun ConversationTurn(
    speaker: TurnSpeaker, speakerLabel: String, text: String, metadata: String,
    modifier: Modifier = Modifier, originalText: String? = null,
    disclosure: String? = null, actionLabel: String? = null,
    actionEnabled: Boolean = true, onAction: () -> Unit = {},
) {
    val owner = speaker == TurnSpeaker.Owner
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(
            topStart = 18.dp, topEnd = 18.dp,
            bottomEnd = if (owner) 5.dp else 18.dp,
            bottomStart = if (owner) 18.dp else 5.dp,
        ),
        color = if (owner) colors.primaryContainer else colors.surface,
        contentColor = colors.onSurface,
        border = if (owner) null else BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(speakerLabel, style = CardTitle)
            Text(text, style = MaterialTheme.typography.bodyLarge)
            if (originalText != null) Disclosure(androidx.compose.ui.res.stringResource(com.cy01.companion.R.string.original_words)) {
                Text(originalText, style = MaterialTheme.typography.bodyMedium)
            }
            Text(metadata, style = MaterialTheme.typography.labelMedium)
            if (disclosure != null) Text(disclosure, style = MaterialTheme.typography.bodyMedium)
            if (actionLabel != null) PrimaryAction(actionLabel, onAction, enabled = actionEnabled)
        }
    }
}

/** Plain display values only: never pass stored credentials as a field value. */
@Composable
fun SettingsRow(
    title: String, value: String, supportingText: String,
    actionDescription: String, onClick: () -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true,
) {
    Surface(
        onClick = onClick, enabled = enabled,
        modifier = modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)
            .semantics { contentDescription = actionDescription },
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = CardTitle)
            Text(value, style = MaterialTheme.typography.bodyLarge)
            Text(supportingText, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
