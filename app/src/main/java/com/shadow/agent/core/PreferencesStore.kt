package com.shadow.agent.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.shadow.agent.language.NovaLanguage
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.ui.theme.AppearanceMode
import com.shadow.agent.ui.theme.ThemeLogic
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Immutable snapshot of the user's persisted Shadow settings. */
data class ShadowPreferences(
    val cursorTheme: String,
    val safetyStrictMode: Boolean,
    val onboardingCompleted: Boolean,
    val voicePreset: String,
    val liveModel: String,
    val lastUpdateCheckAtMs: Long = 0L,
    val dismissedUpdateVersion: String? = null,
    /** Light (default) or Dark appearance, persisted as appearance_mode. */
    val appearanceMode: AppearanceMode = ThemeLogic.DEFAULT,
    /** Wake-word opt-in (v1.5.3). OFF by default; no model bundled yet. */
    val wakeWordOptIn: Boolean = false,
    /**
     * Biometric lock opt-in (v1.5.6): gates API-key view and Tier-2
     * confirmed actions. OFF by default; can only turn on when
     * BiometricManager reports success for the prompt flags.
     */
    val biometricLockEnabled: Boolean = false,
    /** Per-app language (v1.5.8): hinglish | hi | en. */
    val novaLanguage: NovaLanguage = NovaLanguage.DEFAULT
)

/** Jetpack DataStore wrapper for Shadow's non-secret settings. */
class PreferencesStore(
    private val dataStore: DataStore<Preferences>
) {

    val preferences: Flow<ShadowPreferences> = dataStore.data.map { stored ->
        ShadowPreferences(
            cursorTheme = stored[KEY_CURSOR_THEME] ?: DEFAULT_CURSOR_THEME,
            safetyStrictMode = stored[KEY_SAFETY_STRICT_MODE] ?: true,
            onboardingCompleted = stored[KEY_ONBOARDING_COMPLETED] ?: false,
            voicePreset = LiveProtocol.sanitizeVoice(
                stored[KEY_VOICE_PRESET]
            ),
            liveModel = OnboardingLogic.sanitizeModel(stored[KEY_LIVE_MODEL]),
            lastUpdateCheckAtMs = stored[KEY_LAST_UPDATE_CHECK] ?: 0L,
            dismissedUpdateVersion = stored[KEY_DISMISSED_UPDATE],
            appearanceMode = ThemeLogic.decode(
                stored[KEY_APPEARANCE_MODE]
            ),
            wakeWordOptIn = stored[KEY_WAKE_WORD_OPT_IN] ?: false,
            biometricLockEnabled =
                stored[KEY_BIOMETRIC_LOCK] ?: false,
            novaLanguage = NovaLanguage.decode(
                stored[KEY_NOVA_LANGUAGE]
            )
        )
    }

    suspend fun setCursorTheme(cursorTheme: String) {
        require(cursorTheme.isNotBlank()) { "Cursor theme must not be blank" }
        dataStore.edit { it[KEY_CURSOR_THEME] = cursorTheme }
    }

    suspend fun setSafetyStrictMode(enabled: Boolean) {
        dataStore.edit { it[KEY_SAFETY_STRICT_MODE] = enabled }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        dataStore.edit { it[KEY_ONBOARDING_COMPLETED] = completed }
    }

    suspend fun setVoicePreset(voicePreset: String) {
        require(voicePreset.isNotBlank()) { "Voice preset must not be blank" }
        dataStore.edit { it[KEY_VOICE_PRESET] = voicePreset }
    }

    suspend fun setLiveModel(liveModel: String) {
        require(liveModel.isNotBlank()) { "Model must not be blank" }
        dataStore.edit { it[KEY_LIVE_MODEL] = liveModel }
    }

    suspend fun setLastUpdateCheckAtMs(atMs: Long) {
        dataStore.edit { it[KEY_LAST_UPDATE_CHECK] = atMs }
    }

    suspend fun setDismissedUpdateVersion(version: String?) {
        dataStore.edit {
            if (version.isNullOrBlank()) it.remove(KEY_DISMISSED_UPDATE)
            else it[KEY_DISMISSED_UPDATE] = version
        }
    }

    suspend fun setWakeWordOptIn(enabled: Boolean) {
        dataStore.edit { it[KEY_WAKE_WORD_OPT_IN] = enabled }
    }

    suspend fun setBiometricLockEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_BIOMETRIC_LOCK] = enabled }
    }

    suspend fun setNovaLanguage(language: NovaLanguage) {
        dataStore.edit { it[KEY_NOVA_LANGUAGE] = language.mode }
    }

    suspend fun setAppearanceMode(mode: AppearanceMode) {
        dataStore.edit {
            it[KEY_APPEARANCE_MODE] = ThemeLogic.encode(mode)
        }
    }

    companion object {
        const val DEFAULT_CURSOR_THEME = "MINIMAL_WHITE"

        private val KEY_CURSOR_THEME = stringPreferencesKey("cursor_theme")
        private val KEY_SAFETY_STRICT_MODE =
            booleanPreferencesKey("safety_strict_mode")
        private val KEY_ONBOARDING_COMPLETED =
            booleanPreferencesKey("onboarding_completed")
        private val KEY_VOICE_PRESET = stringPreferencesKey("voice_preset")
        private val KEY_LIVE_MODEL = stringPreferencesKey("live_model")
        private val KEY_LAST_UPDATE_CHECK =
            longPreferencesKey("last_update_check_at_ms")
        private val KEY_DISMISSED_UPDATE =
            stringPreferencesKey("dismissed_update_version")
        private val KEY_APPEARANCE_MODE =
            stringPreferencesKey("appearance_mode")
        private val KEY_WAKE_WORD_OPT_IN =
            booleanPreferencesKey("wake_word_opt_in")
        private val KEY_BIOMETRIC_LOCK =
            booleanPreferencesKey("biometric_lock_enabled")
        private val KEY_NOVA_LANGUAGE =
            stringPreferencesKey("nova_language")
    }
}
