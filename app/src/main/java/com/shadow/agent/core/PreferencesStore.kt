package com.shadow.agent.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Immutable snapshot of the user's persisted Shadow settings. */
data class ShadowPreferences(
    val hardwareProfile: HardwareProfile?,
    val activeLlmId: String?,
    val activeVoicePackId: String?,
    val wakeWord: String,
    val cursorTheme: String,
    val safetyStrictMode: Boolean,
    val onboardingCompleted: Boolean,
    val localProcessing: Boolean = true,
    val modelPreloading: Boolean = false
)

/**
 * Jetpack DataStore wrapper for Shadow's settings. A null
 * [ShadowPreferences.hardwareProfile] means "detect from the device"; a
 * stored value is the user's manual override.
 */
class PreferencesStore(
    private val dataStore: DataStore<Preferences>
) {

    val preferences: Flow<ShadowPreferences> = dataStore.data.map { stored ->
        ShadowPreferences(
            hardwareProfile = stored[KEY_HARDWARE_PROFILE]?.let { name ->
                HardwareProfile.entries.firstOrNull { it.name == name }
            },
            activeLlmId = stored[KEY_ACTIVE_LLM_ID],
            activeVoicePackId = stored[KEY_ACTIVE_VOICE_PACK_ID],
            wakeWord = stored[KEY_WAKE_WORD] ?: DEFAULT_WAKE_WORD,
            cursorTheme = stored[KEY_CURSOR_THEME] ?: DEFAULT_CURSOR_THEME,
            safetyStrictMode = stored[KEY_SAFETY_STRICT_MODE] ?: true,
            onboardingCompleted = stored[KEY_ONBOARDING_COMPLETED] ?: false,
            localProcessing = stored[KEY_LOCAL_PROCESSING] ?: true,
            modelPreloading = stored[KEY_MODEL_PRELOADING] ?: false
        )
    }

    suspend fun setHardwareProfile(profile: HardwareProfile?) {
        dataStore.edit { stored ->
            if (profile == null) {
                stored.remove(KEY_HARDWARE_PROFILE)
            } else {
                stored[KEY_HARDWARE_PROFILE] = profile.name
            }
        }
    }

    suspend fun setActiveLlmId(modelId: String?) {
        dataStore.edit { stored ->
            if (modelId == null) {
                stored.remove(KEY_ACTIVE_LLM_ID)
            } else {
                stored[KEY_ACTIVE_LLM_ID] = modelId
            }
        }
    }

    suspend fun setActiveVoicePackId(packId: String?) {
        dataStore.edit { stored ->
            if (packId == null) {
                stored.remove(KEY_ACTIVE_VOICE_PACK_ID)
            } else {
                stored[KEY_ACTIVE_VOICE_PACK_ID] = packId
            }
        }
    }

    suspend fun setWakeWord(wakeWord: String) {
        require(wakeWord.isNotBlank()) { "Wake word must not be blank" }
        dataStore.edit { stored ->
            stored[KEY_WAKE_WORD] = wakeWord.trim().lowercase()
        }
    }

    suspend fun setCursorTheme(cursorTheme: String) {
        require(cursorTheme.isNotBlank()) { "Cursor theme must not be blank" }
        dataStore.edit { stored ->
            stored[KEY_CURSOR_THEME] = cursorTheme
        }
    }

    suspend fun setSafetyStrictMode(enabled: Boolean) {
        dataStore.edit { stored ->
            stored[KEY_SAFETY_STRICT_MODE] = enabled
        }
    }

    suspend fun setLocalProcessing(enabled: Boolean) {
        dataStore.edit { stored ->
            stored[KEY_LOCAL_PROCESSING] = enabled
        }
    }

    suspend fun setModelPreloading(enabled: Boolean) {
        dataStore.edit { stored ->
            stored[KEY_MODEL_PRELOADING] = enabled
        }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        dataStore.edit { stored ->
            stored[KEY_ONBOARDING_COMPLETED] = completed
        }
    }

    companion object {
        const val DEFAULT_WAKE_WORD = "hey shadow"
        const val DEFAULT_CURSOR_THEME = "MINIMAL_WHITE"

        private val KEY_HARDWARE_PROFILE = stringPreferencesKey("hardware_profile")
        private val KEY_ACTIVE_LLM_ID = stringPreferencesKey("active_llm_id")
        private val KEY_ACTIVE_VOICE_PACK_ID = stringPreferencesKey("active_voice_pack_id")
        private val KEY_WAKE_WORD = stringPreferencesKey("wake_word")
        private val KEY_CURSOR_THEME = stringPreferencesKey("cursor_theme")
        private val KEY_SAFETY_STRICT_MODE = booleanPreferencesKey("safety_strict_mode")
        private val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        private val KEY_LOCAL_PROCESSING = booleanPreferencesKey("local_processing")
        private val KEY_MODEL_PRELOADING = booleanPreferencesKey("model_preloading")
    }
}
