package com.cy01.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * An in-memory [DataStore] of [Preferences] for tests.
 *
 * Used instead of a real file-backed DataStore for two reasons. The first is
 * scope: what is worth testing in [DataStoreSettingsStore] is the mapping
 * between [Preferences] keys and [Cy01Settings], not whether DataStore can
 * write a file. The second is that the file-backed store cannot actually be
 * exercised here — DataStore writes a temporary file and renames it over the
 * target, and on Windows the second consecutive write fails because the handle
 * from the first is still held. That is an environment limitation rather than a
 * defect in this module, but it makes real-file round trips unusable as tests.
 *
 * The `edit {}` extension is defined over any `DataStore<Preferences>`, so this
 * exercises the production code path unchanged.
 */
class InMemoryPreferencesDataStore : DataStore<Preferences> {

    private val state = MutableStateFlow(emptyPreferences())
    private val writeLock = Mutex()

    override val data: Flow<Preferences> = state

    override suspend fun updateData(
        transform: suspend (t: Preferences) -> Preferences,
    ): Preferences = writeLock.withLock {
        val updated = transform(state.value)
        state.value = updated
        updated
    }
}
