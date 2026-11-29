package com.cy01.data.db

import android.content.Context
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom

/**
 * Generates and stores the random passphrase [Cy01DatabaseFactory] hands to
 * SQLCipher.
 *
 * The passphrase is never a password the user types or anything derived from
 * one -- it is 256 bits of [SecureRandom] the user never sees, generated once
 * and reused. Protecting *it* at rest reuses the same Keystore-backed
 * `EncryptedSharedPreferences` mechanism `:data:settings` uses for API keys
 * (`ApiKeyStore`), rather than depending on that module: the two are
 * independent secrets with independent lifecycles (losing the API key store
 * costs a re-login; losing this one costs the whole transcript history), and
 * `:data:persistence` should be able to open its own database without a
 * cross-module dependency for something this fundamental to it being able to
 * start at all.
 */
class DatabasePassphraseStore(context: Context) {
    private val prefs = run {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    /** Returns the existing passphrase, or generates, persists and returns a new one. */
    fun getOrCreate(): ByteArray {
        val encoded = prefs.getString(KEY_PASSPHRASE, null)
        if (encoded != null) {
            return Base64.decode(encoded, Base64.NO_WRAP).also {
                check(it.size == PASSPHRASE_LENGTH_BYTES) { "Stored database passphrase is invalid" }
            }
        }
        val generated = ByteArray(PASSPHRASE_LENGTH_BYTES).also { SecureRandom().nextBytes(it) }
        check(prefs.edit().putString(KEY_PASSPHRASE, Base64.encodeToString(generated, Base64.NO_WRAP)).commit()) {
            "Could not persist encrypted database passphrase"
        }
        return generated
    }

    private companion object {
        const val PREFS_FILE_NAME = "cy01_db_passphrase"
        const val KEY_PASSPHRASE = "passphrase"
        const val PASSPHRASE_LENGTH_BYTES = 32
    }
}
