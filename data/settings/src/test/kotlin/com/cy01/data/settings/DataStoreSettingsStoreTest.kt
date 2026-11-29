package com.cy01.data.settings

import com.cy01.model.Residency
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Exercises the mapping between [androidx.datastore.preferences.core.Preferences]
 * and [Cy01Settings] against [InMemoryPreferencesDataStore].
 *
 * [DataStoreSettingsStore] takes a DataStore rather than a Context precisely so
 * this needs no Android runtime and no Robolectric.
 */
class DataStoreSettingsStoreTest {

    private lateinit var store: SettingsStore

    @Before
    fun setUp() {
        store = DataStoreSettingsStore(InMemoryPreferencesDataStore())
    }

    @Test
    fun defaultsApplyBeforeAnythingIsWritten() = runTest {
        val settings = store.settings.first()

        assertEquals(Cy01Settings.Defaults, settings)
        assertNull(settings.associatedDeviceAddress)
        assertEquals(false, settings.voiceModeEnabled)
    }

    @Test
    fun associatedDeviceAddressRoundTrips() = runTest {
        store.setAssociatedDeviceAddress("02:00:5E:10:20:30")

        assertEquals("02:00:5E:10:20:30", store.settings.first().associatedDeviceAddress)
    }

    @Test
    fun associatedDeviceAddressClears() = runTest {
        store.setAssociatedDeviceAddress("02:00:5E:10:20:30")
        store.setAssociatedDeviceAddress(null)

        assertNull(store.settings.first().associatedDeviceAddress)
    }

    @Test
    fun voiceModeRoundTrips() = runTest {
        store.setVoiceModeEnabled(true)

        assertTrue(store.settings.first().voiceModeEnabled)
    }

    @Test
    fun providerIdsRoundTrip() = runTest {
        store.setProviderIds(
            speechRecognizerProviderId = "vosk",
            textGeneratorProviderId = "claude",
            visionProviderId = "claude-vision",
        )

        val stored = store.settings.first()
        assertEquals("vosk", stored.speechRecognizerProviderId)
        assertEquals("claude", stored.textGeneratorProviderId)
        assertEquals("claude-vision", stored.visionProviderId)
    }

    @Test
    fun omittedProviderIdsAreCleared() = runTest {
        store.setProviderIds(
            speechRecognizerProviderId = "vosk",
            textGeneratorProviderId = "claude",
            visionProviderId = "claude-vision",
        )
        store.setProviderIds()

        val cleared = store.settings.first()
        assertNull(cleared.speechRecognizerProviderId)
        assertNull(cleared.textGeneratorProviderId)
        assertNull(cleared.visionProviderId)
    }

    /**
     * The transcript residency gate is the "explicit user act" the privacy policy
     * turns on, so it must default closed and must only ever govern text.
     */
    @Test
    fun transcriptResidencyDefaultsToOnDeviceAndOpensOnlyWhenAllowed() = runTest {
        assertEquals(Residency.ON_DEVICE_ONLY, Cy01Settings.Defaults.transcriptResidency)

        store.setAllowCloudForTranscripts(true)

        assertEquals(Residency.CLOUD_ALLOWED, store.settings.first().transcriptResidency)
    }
}
