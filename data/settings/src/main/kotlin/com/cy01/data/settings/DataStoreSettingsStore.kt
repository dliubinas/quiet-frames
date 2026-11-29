package com.cy01.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * [SettingsStore] backed by Preferences DataStore.
 *
 * Takes the `DataStore` rather than a `Context` so the same class can be driven
 * from a host-JVM test with a temporary file, with no Android runtime and no
 * Robolectric.
 *
 * API keys are deliberately *not* stored here — DataStore preferences are
 * plaintext on disk. See [ApiKeyStore].
 */
class DataStoreSettingsStore(
    private val dataStore: DataStore<Preferences>,
) : SettingsStore {

    override val settings: Flow<Cy01Settings> = dataStore.data.map { it.toSettings() }

    override suspend fun setAssociatedDeviceAddress(address: String?) {
        dataStore.edit { preferences ->
            if (address == null) {
                preferences.remove(Keys.ASSOCIATED_DEVICE_ADDRESS)
            } else {
                preferences[Keys.ASSOCIATED_DEVICE_ADDRESS] = address
            }
        }
    }

    override suspend fun setVoiceModeEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.VOICE_MODE_ENABLED] = enabled }
    }

    override suspend fun setAllowCloudForTranscripts(allowed: Boolean) {
        dataStore.edit { it[Keys.ALLOW_CLOUD_FOR_TRANSCRIPTS] = allowed }
    }

    override suspend fun setProviderIds(
        speechRecognizerProviderId: String?,
        textGeneratorProviderId: String?,
        visionProviderId: String?,
    ) {
        dataStore.edit { preferences ->
            preferences.put(Keys.ASR_PROVIDER_ID, speechRecognizerProviderId)
            preferences.put(Keys.LLM_PROVIDER_ID, textGeneratorProviderId)
            preferences.put(Keys.VISION_PROVIDER_ID, visionProviderId)
        }
    }

    private fun Preferences.toSettings() = Cy01Settings(
        associatedDeviceAddress = this[Keys.ASSOCIATED_DEVICE_ADDRESS],
        voiceModeEnabled = this[Keys.VOICE_MODE_ENABLED] ?: Cy01Settings.Defaults.voiceModeEnabled,
        allowCloudForTranscripts = this[Keys.ALLOW_CLOUD_FOR_TRANSCRIPTS]
            ?: Cy01Settings.Defaults.allowCloudForTranscripts,
        speechRecognizerProviderId = this[Keys.ASR_PROVIDER_ID],
        textGeneratorProviderId = this[Keys.LLM_PROVIDER_ID],
        visionProviderId = this[Keys.VISION_PROVIDER_ID],
    )

    /** Null clears the key rather than storing an empty string. */
    private fun androidx.datastore.preferences.core.MutablePreferences.put(
        key: Preferences.Key<String>,
        value: String?,
    ) {
        if (value == null) remove(key) else set(key, value)
    }

    private object Keys {
        val ASSOCIATED_DEVICE_ADDRESS = stringPreferencesKey("associated_device_address")
        val VOICE_MODE_ENABLED = booleanPreferencesKey("voice_mode_enabled")
        val ALLOW_CLOUD_FOR_TRANSCRIPTS = booleanPreferencesKey("allow_cloud_for_transcripts")
        val ASR_PROVIDER_ID = stringPreferencesKey("asr_provider_id")
        val LLM_PROVIDER_ID = stringPreferencesKey("llm_provider_id")
        val VISION_PROVIDER_ID = stringPreferencesKey("vision_provider_id")
    }
}
