package com.cy01.data.settings

/**
 * Storage for cloud provider credentials.
 *
 * Separate from [SettingsStore] on purpose. DataStore preferences are plaintext
 * on disk, so keys must not live there — and they must never be committed to
 * `gradle.properties` either, which is the other place they habitually leak.
 * Implementations back onto the Android Keystore.
 */
interface ApiKeyStore {
    fun get(provider: String): String?

    fun put(provider: String, key: String)

    fun remove(provider: String)
}
