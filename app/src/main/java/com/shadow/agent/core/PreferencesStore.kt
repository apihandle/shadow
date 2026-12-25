package com.shadow.agent.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.shadow.agent.live.LiveProtocol
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Immutable snapshot of the user's persisted Shadow settings. */
data class ShadowPreferences(
    val cursorTheme: String,
    val safetyStrictMode: Boolean,
    val onboardingCompleted: Boolean,
    val voicePreset: String,
    val liveModel: String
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
            liveModel = OnboardingLogic.sanitizeModel(stored[KEY_LIVE_MODEL])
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

    companion object {
        const val DEFAULT_CURSOR_THEME = "MINIMAL_WHITE"

        private val KEY_CURSOR_THEME = stringPreferencesKey("cursor_theme")
        private val KEY_SAFETY_STRICT_MODE =
            booleanPreferencesKey("safety_strict_mode")
        private val KEY_ONBOARDING_COMPLETED =
            booleanPreferencesKey("onboarding_completed")
        private val KEY_VOICE_PRESET = stringPreferencesKey("voice_preset")
        private val KEY_LIVE_MODEL = stringPreferencesKey("live_model")
    }
}
