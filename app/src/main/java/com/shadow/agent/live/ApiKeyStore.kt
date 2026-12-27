package com.shadow.agent.live

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.shadow.agent.security.KeystoreVault

/**
 * Stores the user's own Gemini API key. The key is never hardcoded,
 * never logged, and never leaves the device except as the WebSocket
 * `key` query parameter to Google's endpoint.
 *
 * v1.5.6 migration (sync interface preserved for all callers):
 * primary store is the hardware-backed AndroidKeyStore AES/GCM
 * vault persisted in DataStore ([KeystoreVault], with a ciphertext
 * cache for synchronous reads). Rules:
 * - Read: vault cache first; if absent/undecryptable, fall back to
 *   the legacy EncryptedSharedPreferences value and asynchronously
 *   copy it into the vault (one-time migration, no user action).
 * - Save: legacy prefs synchronously (so the key works instantly
 *   even if the Keystore write fails) + vault asynchronously.
 * - Clear: both stores.
 * So an existing key can never be lost by the migration, and a
 * broken Keystore degrades to exactly the pre-v1.5.6 behaviour.
 */
class ApiKeyStore(context: Context) {

    private val vault = KeystoreVault(context)

    private val prefs: SharedPreferences = runCatching {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.getOrElse {
        // Keystore unavailable (rare broken OEM): fall back to private
        // prefs rather than crashing; still never plaintext-logged.
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
    }

    @Volatile
    private var cachedKey: String? = vault.cachedApiKey()

    init {
        if (cachedKey == null) {
            // Legacy key present but not yet in the vault: migrate
            // a copy asynchronously; reads keep using legacy until
            // the vault cache lands (next process start at latest).
            legacyApiKey()?.let { vault.storeApiKeyAsync(it) }
        }
    }

    private fun legacyApiKey(): String? = runCatching {
        prefs.getString(KEY_API_KEY, null)?.takeIf { it.isNotBlank() }
            // The legacy file only ever held the API key, so any
            // surviving string value is that key (robust migration
            // even if the old entry name differs).
            ?: prefs.all.values.filterIsInstance<String>()
                .firstOrNull { it.isNotBlank() }
    }.getOrNull()

    fun apiKey(): String? = cachedKey ?: legacyApiKey()

    fun hasApiKey(): Boolean = apiKey() != null

    fun saveApiKey(key: String) {
        val trimmed = key.trim()
        prefs.edit().clear().putString(KEY_API_KEY, trimmed).apply()
        cachedKey = trimmed.takeIf { it.isNotBlank() }
        if (trimmed.isNotBlank()) vault.storeApiKeyAsync(trimmed)
    }

    fun clearApiKey() {
        prefs.edit().clear().apply()
        cachedKey = null
        vault.clearApiKey()
    }

    companion object {
        private const val FILE_NAME = "shadow_secure"
        private const val KEY_API_KEY = "gemini_api_key"
    }
}
