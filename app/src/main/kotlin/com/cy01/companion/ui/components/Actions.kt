package com.cy01.companion.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.cy01.companion.theme.GlassesTheme
import com.cy01.companion.theme.PillShape

/** Ink-filled action; navigation and links continue to use Material primary (amber). */
@Composable
fun PrimaryAction(
    label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, description: String = label,
) {
    val colors = GlassesTheme.colors
    Button(
        onClick = onClick, enabled = enabled,
        modifier = modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .semantics { contentDescription = description },
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.actionContainer, contentColor = colors.onAction,
        ),
    ) { Text(label, style = MaterialTheme.typography.labelLarge) }
}

/** Host places this outside its scrolling content. All operation wording is supplied. */
@Composable
fun StopFooter(
    summary: String, stopLabel: String, stoppingLabel: String,
    stopEnabled: Boolean, stopping: Boolean, onStop: () -> Unit,
    modifier: Modifier = Modifier, actionLabel: String? = null,
    actionEnabled: Boolean = true, onAction: () -> Unit = {},
    compact: Boolean = false,
) {
    val colors = GlassesTheme.colors
    val stopAction: @Composable () -> Unit = {
        Button(
            onClick = onStop, enabled = stopEnabled && !stopping, shape = PillShape,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics {
                contentDescription = if (stopping) stoppingLabel else stopLabel
                stateDescription = summary
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.captureContainer, contentColor = colors.capture,
                disabledContainerColor = colors.captureContainer, disabledContentColor = colors.capture,
            ),
        ) { Text(if (stopping) stoppingLabel else stopLabel) }
    }
    Surface(modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(if (compact) 8.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (compact) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(summary, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                    stopAction()
                }
                if (actionLabel != null) PrimaryAction(actionLabel, onAction, enabled = actionEnabled && !stopping)
            } else {
                Text(summary, style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    stopAction()
                    if (actionLabel != null) PrimaryAction(actionLabel, onAction, enabled = actionEnabled && !stopping)
                }
            }
        }
    }
}

/** Stable caller-owned values; the component keeps no selected state. */
data class SegmentOption(val key: String, val label: String, val enabled: Boolean = true)

@Composable
fun SegmentedControl(
    options: List<SegmentOption>, selectedKey: String?, onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            SelectionButton(
                option.label, option.key == selectedKey, option.enabled,
                { onSelect(option.key) }, pill = false,
            )
        }
    }
}

@Composable
fun TypeChip(
    label: String, selected: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true,
) = SelectionButton(label, selected, enabled, onClick, modifier, pill = true)

@Composable
private fun SelectionButton(
    label: String, isSelected: Boolean, enabled: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier, pill: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick, enabled = enabled,
        modifier = modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics {
            contentDescription = label
            selected = isSelected
            role = if (pill) Role.Checkbox else Role.RadioButton
        },
        shape = if (pill) PillShape else MaterialTheme.shapes.small,
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (isSelected) colors.primaryContainer else colors.surface,
            contentColor = if (isSelected) colors.onPrimaryContainer else colors.onSurface,
        ),
    ) { Text(label, style = MaterialTheme.typography.labelLarge) }
}
