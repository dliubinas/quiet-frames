package com.cy01.data.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * [ApiKeyStore] backed by EncryptedSharedPreferences, keyed by the Android
 * Keystore.
 *
 * This class is intentionally thin. It cannot be exercised in a host-JVM unit
 * test — the Keystore is hardware- or TEE-backed and Robolectric does not
 * emulate it — so behaviour worth testing lives behind [ApiKeyStore] and is
 * covered against a fake instead. Keeping the untestable surface this small is
 * the point.
 */
class EncryptedApiKeyStore(context: Context) : ApiKeyStore {

    private val preferences: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    override fun get(provider: String): String? = preferences.getString(provider, null)

    override fun put(provider: String, key: String) {
        preferences.edit().putString(provider, key).apply()
    }

    override fun remove(provider: String) {
        preferences.edit().remove(provider).apply()
    }

    private companion object {
        const val FILE_NAME = "cy01_api_keys"
    }
}
