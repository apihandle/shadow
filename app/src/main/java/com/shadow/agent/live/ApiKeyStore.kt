package com.shadow.agent.live

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.shadow.agent.safety.ApiKeyStorageLogic
import com.shadow.agent.security.KeystoreVault

/**
 * Stores the user's own Gemini API key, encrypted only.
 * The key is never hardcoded, never logged, and never
 * leaves the device except as the WebSocket `key` query
 * parameter to Google's endpoint.
 *
 * v1.5.22 (audit fix): there is NO plaintext fallback. The
 * old code silently fell back to plain SharedPreferences
 * when EncryptedSharedPreferences creation failed, while
 * Settings claimed the key was encrypted. Now:
 * - Primary: hardware-backed AndroidKeyStore vault
 *   ([KeystoreVault], synchronous encrypted save).
 * - Legacy EncryptedSharedPreferences is read for migration
 *   and written only when it really is encrypted.
 * - If neither encrypted store is available, [saveApiKey]
 *   returns false and [storageError] carries the honest
 *   message for the UI; nothing is written anywhere.
 */
class ApiKeyStore(context: Context) {

    private val vault = KeystoreVault(context)

    /** Null when encrypted prefs could not be created. */
    private val prefs: SharedPreferences? = runCatching {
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
    }.getOrNull()

    /**
     * Honest storage error for Settings, or null when an
     * encrypted store is available. Set at init and after a
     * failed save; cleared by a successful save/clear.
     */
    @Volatile
    var storageError: String? = null
        private set

    @Volatile
    private var cachedKey: String? = vault.cachedApiKey()

    init {
        if (cachedKey == null) {
            // Legacy encrypted key not yet in the vault:
            // migrate synchronously-encrypted; reads keep
            // using the legacy encrypted value until then.
            legacyApiKey()?.let { vault.storeApiKeySync(it) }
        }
        refreshStorageError()
    }

    private fun decision(): ApiKeyStorageLogic.Decision =
        ApiKeyStorageLogic.decide(
            vaultAvailable = vault.isAvailable(),
            encryptedPrefsAvailable = prefs != null
        )

    private fun refreshStorageError() {
        storageError = if (
            decision() ==
            ApiKeyStorageLogic.Decision.UNAVAILABLE
        ) {
            ApiKeyStorageLogic.UNAVAILABLE_MESSAGE
        } else {
            null
        }
    }

    private fun legacyApiKey(): String? {
        // Only ever the ENCRYPTED prefs; a plaintext file with
        // the same name is never read.
        val encrypted = prefs ?: return null
        return runCatching {
            encrypted.getString(KEY_API_KEY, null)
                ?.takeIf { it.isNotBlank() }
                ?: encrypted.all.values
                    .filterIsInstance<String>()
                    .firstOrNull { it.isNotBlank() }
        }.getOrNull()
    }

    fun apiKey(): String? = cachedKey ?: legacyApiKey()

    fun hasApiKey(): Boolean = apiKey() != null

    /**
     * Saves encrypted, or not at all. Returns true only when
     * an encrypted store really persisted the key.
     */
    fun saveApiKey(key: String): Boolean {
        val trimmed = key.trim()
        if (trimmed.isBlank()) {
            clearApiKey()
            return true
        }
        val vaultSaved = vault.storeApiKeySync(trimmed)
        val prefsSaved = prefs?.let { encrypted ->
            runCatching {
                encrypted.edit().clear()
                    .putString(KEY_API_KEY, trimmed)
                    .commit()
            }.getOrDefault(false)
        } ?: false
        return if (vaultSaved || prefsSaved) {
            cachedKey = trimmed
            storageError = null
            true
        } else {
            // Honest failure: no plaintext copy anywhere.
            cachedKey = null
            storageError =
                ApiKeyStorageLogic.UNAVAILABLE_MESSAGE
            false
        }
    }

    fun clearApiKey() {
        runCatching { prefs?.edit()?.clear()?.apply() }
        cachedKey = null
        vault.clearApiKey()
        refreshStorageError()
    }

    companion object {
        private const val FILE_NAME = "shadow_secure"
        prefs.getString(KEY_API_KEY, null)?.takeIf { it.isNotBlank() }
    }
}
