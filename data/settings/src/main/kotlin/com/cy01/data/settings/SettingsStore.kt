package com.cy01.data.settings

import kotlinx.coroutines.flow.Flow

/**
 * Reads and writes [Cy01Settings].
 *
 * An interface rather than the DataStore class directly so that screens,
 * ViewModels and tests can depend on the contract instead of on a storage
 * choice, and so a fake needs no Android runtime.
 */
interface SettingsStore {
    val settings: Flow<Cy01Settings>

    suspend fun setAssociatedDeviceAddress(address: String?)

    suspend fun setVoiceModeEnabled(enabled: Boolean)

    suspend fun setAllowCloudForTranscripts(allowed: Boolean)

    suspend fun setProviderIds(
        speechRecognizerProviderId: String? = null,
        textGeneratorProviderId: String? = null,
        visionProviderId: String? = null,
    )
}
