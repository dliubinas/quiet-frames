package com.cy01.companion.vision

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Switch
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.cy01.companion.shell.ContentDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cy01.companion.cloud.CloudProvider
import com.cy01.companion.cloud.CloudProviderPicker
import com.cy01.companion.ui.components.SmallPhotoBadge
import com.cy01.companion.ui.components.Disclosure
import androidx.compose.ui.res.stringResource
import com.cy01.companion.R

@Composable
fun VisionControls(settings: VisionSettings, pipeline: VisionNarrationPipeline,
    showConfiguration: Boolean = true, showPhotoControls: Boolean = true, showResultCards: Boolean = false,
    showConsentToggle: Boolean = false) {
    val enabled by settings.enabled.collectAsStateWithLifecycle()
    val state by pipeline.state.collectAsStateWithLifecycle()
    val savedAnswer by pipeline.answer.collectAsStateWithLifecycle()
    val provider by settings.provider.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 16.dp)) {
        if (showConfiguration && showConsentToggle) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Switch(checked = enabled, onCheckedChange = { allow ->
                if (allow) showSettings = true else {
                    settings.disable()
                    pipeline.cancel("Cloud scene narration disabled")
                }
            }, modifier = Modifier.semantics { contentDescription = "Allow automatic photo description" })
            Text("Allow automatic photo description")
        }
        if (showConfiguration) TextButton(onClick = { showSettings = true }) {
            Text(visionButtonLabel(enabled, provider))
        }
        if (showPhotoControls) TextButton(onClick = {
            if (pipeline.startsAllowed()) {
                settings.disable()
                pipeline.armLocalPreview()
            }
        }) {
            Text("Preview one photo locally")
        }
        if (showPhotoControls && showResultCards) {
            Text(if (enabled) "Automatic photo description is on · ${provider.displayName}"
                else "Automatic photo description is off. Previews stay local.")
            Text("Completed photo answers save to Library before speech. Local previews stay in this session.")
            SmallPhotoBadge(stringResource(R.string.ux_small_photo_size))
            val preview = state as? VisionNarrationState.LocalPreview
            val description = when (val result = state) {
                is VisionNarrationState.Narrating -> result.description
                is VisionNarrationState.Completed -> result.description
                is VisionNarrationState.Failed -> result.description
                else -> null
            }
            if (preview != null || description != null) Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (preview != null) "Local photo preview" else "Photo answer", style = MaterialTheme.typography.titleLarge)
                    SmallPhotoBadge(stringResource(R.string.ux_small_photo_size))
                    if (preview != null) {
                        LocalPhotoImage(preview)
                        Text(stringResource(R.string.ux_local_photo_no_upload))
                        TextButton(onClick = pipeline::dismissPreview) { Text("Dismiss preview") }
                    }
                    description?.let { Text(it) }
                    Text(if (preview != null) "Not saved to Library" else when (savedAnswer?.save) {
                        com.cy01.companion.assistant.AnswerSave.Saved -> "Saved to Library"
                        com.cy01.companion.assistant.AnswerSave.Saving -> "Saving to Library…"
                        else -> "Not saved"
                    })
                    if (preview == null) savedAnswer?.let { Disclosure(stringResource(R.string.technical_details)) { Text("${it.provenance.providerId} · ${it.provenance.modelId}") } }
                }
            }
        }
        if (showPhotoControls) {
            Text(when (state) {
                is VisionNarrationState.AssemblingThumbnail -> stringResource(R.string.ux_photo_receiving)
                is VisionNarrationState.Failed -> stringResource(R.string.ux_photo_failed)
                is VisionNarrationState.LocalPreview -> stringResource(R.string.ux_local_photo_no_upload)
                else -> visionStatusText(state, provider)
            }, maxLines = 5)
            if (state is VisionNarrationState.Failed) Disclosure(stringResource(R.string.technical_details)) {
                Text(visionStatusText(state, provider))
            }
        }
        if (showPhotoControls && (state is VisionNarrationState.LocalPreviewArmed || state is VisionNarrationState.AssemblingThumbnail || state is VisionNarrationState.AnalyzingScene ||
            state is VisionNarrationState.Narrating)) {
            TextButton(onClick = { pipeline.cancel() }) { Text("Cancel") }
        }
    }
    if (showSettings) {
        // Never save credentials into saved-instance state or populate the field from storage.
        var key by remember { mutableStateOf("") }
        var model by remember { mutableStateOf(provider.defaultVisionModel) }
        var error by remember { mutableStateOf<String?>(null) }
        ContentDialog(
            onDismissRequest = { key = ""; showSettings = false },
            title = { Text("Cloud scene narration") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CloudProviderPicker(selected = provider) { next ->
                        // Switching vendor withdraws consent (the settings class disables) and stops
                        // any narration in progress; the key typed so far was for the previous vendor.
                        if (next != provider) {
                            settings.selectProvider(next)
                            pipeline.cancel("Vision provider changed")
                            key = ""
                            model = next.defaultVisionModel
                            error = null
                        }
                    }
                    Text(visionDisclosure(provider))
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
                    pipeline.cancel("Vision configuration changed")
                    settings.enable(key, model).fold(
                        onSuccess = { key = ""; showSettings = false },
                        onFailure = { error = "Could not enable vision. Check the key, model and encrypted key storage." },
                    )
                }) { Text("Enable cloud narration") }
            },
            dismissButton = {
                TextButton(onClick = {
                    settings.disable()
                    pipeline.cancel("Cloud scene narration disabled")
                    key = ""
                    showSettings = false
                }) { Text("Disable") }
            },
        )
    }
}

internal fun visionButtonLabel(enabled: Boolean, provider: CloudProvider): String =
    if (enabled) "Vision: cloud enabled · ${provider.displayName} · settings" else "Vision: off · ${provider.displayName} · settings"

/** The consent text shown next to the Enable button. It names the vendor the owner is consenting to. */
internal fun visionDisclosure(provider: CloudProvider): String =
    "Enabling sends button-triggered photo thumbnails to ${provider.displayName} using your ${provider.displayName} API account; charges may apply." +
        provider.forwardingNotice +
        " Permission lasts until disabled, the provider is changed, or the app process exits. Images are for scene description, not reading text or safety-critical navigation. Speech uses Android's current media output; check the glasses audio route."

internal fun visionStatusText(state: VisionNarrationState, provider: CloudProvider = CloudProvider.DEFAULT): String = when (state) {
    VisionNarrationState.LocalPreviewArmed -> "Aim at a non-sensitive scene. Within 60 seconds, quickly double-press the rear button (farther from the lenses, closer to your ear)."
    is VisionNarrationState.LocalPreview -> "Photo ${state.photoId}: local preview, no upload"
    VisionNarrationState.Idle -> "Double-press the glasses photo button for a scene description."
    is VisionNarrationState.AssemblingThumbnail -> "Receiving photo: ${state.fragmentsReceived} fragments"
    is VisionNarrationState.AnalyzingScene -> "Describing scene with ${provider.displayName}…"
    is VisionNarrationState.Narrating -> "Speaking: ${state.description}"
    is VisionNarrationState.Completed -> state.description
    is VisionNarrationState.Failed ->
        state.description?.let { "$it\nSpeech failed: ${state.reason}" } ?: state.reason
}

@Composable
fun LocalPhotoPreviewSheet(pipeline: VisionNarrationPipeline) {
    val state by pipeline.state.collectAsStateWithLifecycle()
    (state as? VisionNarrationState.LocalPreview)?.let { preview ->
        ContentDialog(
            onDismissRequest = { pipeline.dismissPreview() },
            title = { Text("Local photo preview") },
            text = {
                Column {
                    SmallPhotoBadge(stringResource(R.string.ux_small_photo_size))
                    LocalPhotoImage(preview)
                }
            },
            confirmButton = {},
        )
    }
}

@Composable
private fun LocalPhotoImage(preview: VisionNarrationState.LocalPreview) {
    val bitmap = remember(preview) { BitmapFactory.decodeByteArray(preview.jpeg, 0, preview.jpeg.size) }
    if (bitmap != null) Image(bitmap.asImageBitmap(), stringResource(R.string.ux_local_photo_preview),
        Modifier.heightIn(max = 288.dp))
    else Text(stringResource(R.string.ux_photo_unreadable))
}
