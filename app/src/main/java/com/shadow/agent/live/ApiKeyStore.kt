package com.shadow.agent.live

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Stores the user's own Gemini API key in EncryptedSharedPreferences
 * (AES-256, Android Keystore master key). The key is never hardcoded,
 * never logged, and never leaves the device except as the WebSocket
 * `key` query parameter to Google's endpoint.
 */
class ApiKeyStore(context: Context) {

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

    fun apiKey(): String? =
        prefs.getString(KEY_API_KEY, null)?.takeIf { it.isNotBlank() }

    fun hasApiKey(): Boolean = apiKey() != null

    fun saveApiKey(key: String) {
        prefs.edit().putString(KEY_API_KEY, key.trim()).apply()
    }

    fun clearApiKey() {
        prefs.edit().remove(KEY_API_KEY).apply()
    }

    companion object {
        private const val FILE_NAME = "shadow_secure"
        private const val KEY_API_KEY = "gemini_api_key"
    }
}
