package com.cy01.companion.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.cy01.companion.R
import com.cy01.companion.ui.components.PrimaryAction

@Composable
fun AppSettingsScreen(enabled: Boolean, onDeveloperTools: () -> Unit, onLab: () -> Unit, onBack: () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.back_glasses)) }
        Text(stringResource(R.string.app_settings), style = MaterialTheme.typography.headlineLarge)
        TextButton(onClick = onDeveloperTools) { Text(stringResource(R.string.developer_tools)) }
        if (enabled) TextButton(onClick = onLab) { Text(stringResource(R.string.open_lab)) }
    }
}

@Composable
fun DeveloperToolsScreen(enabled: Boolean, onEnabled: (Boolean) -> Unit, onBack: () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.back_settings)) }
        Text(stringResource(R.string.developer_tools), style = MaterialTheme.typography.headlineLarge)
        Text(stringResource(R.string.developer_explanation))
        PrimaryAction(stringResource(if (enabled) R.string.disable_developer else R.string.enable_developer),
            { onEnabled(!enabled) }, Modifier.fillMaxWidth())
    }
}
