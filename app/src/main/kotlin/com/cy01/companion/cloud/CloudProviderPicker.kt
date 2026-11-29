package com.cy01.companion.cloud

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role

/** One radio row per [CloudProvider]. Selecting a different one is a consent change; see the settings classes. */
@Composable
fun CloudProviderPicker(selected: CloudProvider, onSelect: (CloudProvider) -> Unit) {
    Column(Modifier.selectableGroup()) {
        CloudProvider.entries.forEach { provider ->
            Row(
                Modifier.selectable(
                    selected = provider == selected,
                    onClick = { onSelect(provider) },
                    role = Role.RadioButton,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = provider == selected, onClick = null)
                Text(provider.displayName)
            }
        }
    }
}
