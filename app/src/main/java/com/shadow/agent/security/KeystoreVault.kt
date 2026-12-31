package com.shadow.agent.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private val Context.vaultDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "nova_vault")

/**
 * Hardware-backed vault for the Gemini API key (v1.5.6).
 *
 * AndroidKeyStore AES/GCM/NoPadding 256-bit key (alias
 * [KEY_ALIAS], never leaves the Keystore), random 12-byte IV per
 * write via [VaultCrypto], ciphertext+IV Base64 persisted in
 * Jetpack DataStore preferences ("nova_vault") — replacing the
 * deprecated EncryptedSharedPreferences as the primary store.
 *
 * Sync-API bridge: ApiKeyStore's callers are synchronous, while
 * DataStore is async, so the same sealed value is mirrored into a
 * private SharedPreferences cache ("nova_vault_cache") that can be
 * read synchronously at init. DataStore stays the canonical copy;
 * the cache holds only ciphertext, never plaintext. Migration and
 * fallback rules live in ApiKeyStore: vault first, legacy
 * EncryptedSharedPreferences fallback, dual-write on save, so an
 * existing key keeps working even if the Keystore is unavailable.
 */
class KeystoreVault(context: Context) {

    private val appContext = context.applicationContext
    private val cache = appContext.getSharedPreferences(
        CACHE_PREFS, Context.MODE_PRIVATE
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Synchronous read from the ciphertext cache; null if absent. */
    fun cachedApiKey(): String? {
        val iv = cache.getString(KEY_IV, null) ?: return null
        val cipher = cache.getString(KEY_CIPHER, null) ?: return null
        val key = runCatching { vaultKey() }.getOrNull() ?: return null
        return VaultCrypto.decrypt(
            key, VaultCrypto.Sealed(iv, cipher)
        )?.takeIf { it.isNotBlank() }
    }

    /** True when the AndroidKeyStore vault can encrypt now. */
    fun isAvailable(): Boolean =
        runCatching { vaultKey() }.isSuccess

    /**
     * Synchronous encrypted save (v1.5.22): encrypts and
     * commits the ciphertext cache before returning, so the
     * caller can honestly report success/failure. DataStore
     * copy follows async. False = nothing was stored; the
     * caller must surface an error, never fall back to
     * plaintext.
     */
    fun storeApiKeySync(apiKey: String): Boolean =
        runCatching {
            val sealed = VaultCrypto.encrypt(vaultKey(), apiKey)
            val committed = cache.edit()
                .putString(KEY_IV, sealed.ivBase64)
                .putString(KEY_CIPHER, sealed.cipherBase64)
                .commit()
            if (committed) {
                scope.launch {
                    runCatching {
                        appContext.vaultDataStore.edit { prefs ->
                            prefs[DS_IV] = sealed.ivBase64
                            prefs[DS_CIPHER] = sealed.cipherBase64
                        }
                    }
                }
            }
            committed
        }.getOrDefault(false)

    /**
     * Encrypts and persists [apiKey] to DataStore (canonical) and
     * the sync cache. Async migration copy only; user saves go
     * through [storeApiKeySync] so failure is never silent.
     */
    fun storeApiKeyAsync(apiKey: String) {
        scope.launch {
            runCatching {
                val sealed = VaultCrypto.encrypt(vaultKey(), apiKey)
                cache.edit()
                    .putString(KEY_IV, sealed.ivBase64)
                    .putString(KEY_CIPHER, sealed.cipherBase64)
                    .apply()
                appContext.vaultDataStore.edit { prefs ->
                    prefs[DS_IV] = sealed.ivBase64
                    prefs[DS_CIPHER] = sealed.cipherBase64
                }
            }
        }
    }

    /** Clears cache synchronously and DataStore asynchronously. */
    fun clearApiKey() {
        cache.edit().remove(KEY_IV).remove(KEY_CIPHER).apply()
        scope.launch {
            runCatching {
                appContext.vaultDataStore.edit { prefs ->
                    prefs.remove(DS_IV)
                    prefs.remove(DS_CIPHER)
                }
            }
        }
    }

    /** Existing Keystore key, or creates the 256-bit AES/GCM key. */
    private fun vaultKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply {
            load(null)
        }
        (keyStore.getEntry(KEY_ALIAS, null)
            as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(
                    KeyProperties.ENCRYPTION_PADDING_NONE
                )
                .setKeySize(VaultCrypto.KEY_BITS)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "nova_vault_api_key"
        private const val CACHE_PREFS = "nova_vault_cache"
        private const val KEY_IV = "api_key_iv"
        private const val KEY_CIPHER = "api_key_cipher"
        private val DS_IV = stringPreferencesKey("api_key_iv")
        private val DS_CIPHER = stringPreferencesKey("api_key_cipher")
    }
}
