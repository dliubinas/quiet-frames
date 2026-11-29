package com.cy01.companion.assistant

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Switch
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.cy01.companion.shell.ContentDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.cy01.companion.cloud.CloudProvider
import com.cy01.companion.cloud.CloudProviderPicker

@Composable
fun AssistantControls(settings: AssistantSettings, showConsentToggle: Boolean = false) {
    val enabled by settings.enabled.collectAsStateWithLifecycle()
    val provider by settings.provider.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }
    if (showConsentToggle) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Switch(checked = enabled, onCheckedChange = { allow ->
            if (allow) showSettings = true else settings.disable()
        }, modifier = Modifier.semantics { contentDescription = "Allow text asks" })
        Text("Allow text asks")
    }
    TextButton(onClick = { showSettings = true }) {
        Text(assistantButtonLabel(enabled, provider))
    }
    if (showSettings) {
        // Do not read credentials back into UI state or save them across recreation.
        var key by remember { mutableStateOf("") }
        var model by remember { mutableStateOf(provider.defaultAssistantModel) }
        var error by remember { mutableStateOf<String?>(null) }
        ContentDialog(
            onDismissRequest = { key = ""; showSettings = false },
            title = { Text("Cloud assistant") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CloudProviderPicker(selected = provider) { next ->
                        // Switching vendor withdraws consent (the settings class disables), and the
                        // key typed so far was for the previous vendor.
                        if (next != provider) {
                            settings.selectProvider(next)
                            key = ""
                            model = next.defaultAssistantModel
                            error = null
                        }
                    }
                    Text(assistantDisclosure(provider))
                    OutlinedTextField(value = key, onValueChange = { key = it },
                        label = { Text("${provider.displayName} API key (blank keeps saved key)") },
                        visualTransformation = PasswordVisualTransformation(), singleLine = true)
                    com.cy01.companion.ui.components.Disclosure(androidx.compose.ui.res.stringResource(com.cy01.companion.R.string.technical_details)) {
                    OutlinedTextField(value = model, onValueChange = { model = it },
                        label = { Text("${provider.displayName} model ID") }, singleLine = true)
                    }
                    error?.let { Text(it) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    settings.enable(key, model).fold(
                        onSuccess = { key = ""; error = null; showSettings = false },
                        onFailure = { error = "Could not enable assistant. Check the key, model and encrypted key storage." },
                    )
                }) { Text("Enable assistant") }
            },
            dismissButton = {
                TextButton(onClick = { settings.disable(); key = ""; showSettings = false }) {
                    Text("Disable")
                }
            },
        )
    }
}

internal fun assistantButtonLabel(enabled: Boolean, provider: CloudProvider): String =
    if (enabled) "Assistant: enabled · ${provider.displayName} · settings" else "Assistant: off · ${provider.displayName} · settings"

/** The consent text shown next to the Enable button. It names the vendor the owner is consenting to. */
internal fun assistantDisclosure(provider: CloudProvider): String =
    "When you tap Ask, transcripts are sent to ${provider.displayName} using your ${provider.displayName} API account; charges may apply." +
        provider.forwardingNotice +
        " Consent lasts until disabled, the provider is changed, or this app process exits. Replies are spoken through Android's current media output."
