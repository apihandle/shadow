package com.shadow.agent.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.shadow.agent.language.NovaLanguage
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.ui.chat.ChatLogic
import com.shadow.agent.ui.theme.AppearanceMode
import com.shadow.agent.ui.theme.ThemeLogic
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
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
    /** Wake sensitivity: 0.35-0.90, default 0.58 (v1.5.21).
     * A stored old default (0.80 / 0.72) migrates to 0.58
     * unless the user explicitly set it after v1.5.21; any
     * other stored choice is preserved, clamped to the new
     * slider range — see
     * [PreferencesStore.sanitizeWakeThreshold]. */
    val wakeThreshold: Float = 0.55f,
    /**
     * Biometric lock opt-in (v1.5.6): gates API-key view and Tier-2
     * confirmed actions. OFF by default; can only turn on when
     * BiometricManager reports success for the prompt flags.
     */
    val biometricLockEnabled: Boolean = false,
    /** Per-app language (v1.5.8): hinglish | hi | en. */
    val novaLanguage: NovaLanguage = NovaLanguage.DEFAULT,
    /**
     * Hardware echo/noise cancellation (v1.5.9). Default ON;
     * attaches only when the OEM HAL actually offers AEC/NS.
     */
    val audioPreProcessingEnabled: Boolean = true,
    /**
     * Study Focus DND opt-in (v1.5.9): when ON, entering Study
     * Mode sets INTERRUPTION_FILTER_PRIORITY and exiting restores
     * the exact prior filter. OFF by default.
     */
    val studyDndOptIn: Boolean = false,
    /**
     * Material You dynamic color opt-in (v1.5.12). OFF by default
     * (Dark Shadow brand palette); only honoured on API 31+.
     */
    val dynamicColorEnabled: Boolean = false,
    /**
     * Semantic haptic feedback (v1.5.12). Default ON; permission-
     * free performHapticFeedback cues, system setting honoured.
     */
    val hapticsEnabled: Boolean = true,
    /**
     * Permission checklist acknowledgement: set when the user
     * explicitly continues past the first-launch checklist, so it
     * stops showing on open. Reopening it from Home/Settings does
     * not depend on this flag.
     */
    val permissionChecklistAcknowledged: Boolean = false,
    /**
     * Soft Voice Boost preset (v1.5.19): OFF | SOFT (default)
     * | EXTRA_SOFT. Lowers the wake energy-gate floor and
     * raises the noise-floor-clamped AGC cap so soft/far
     * "Hey Nova" still triggers. Settings UI owns the picker;
     * this is the persisted core.
     */
    val softVoiceBoost:
        com.shadow.agent.invocation.SoftVoiceBoost =
        com.shadow.agent.invocation.SoftVoiceBoost.DEFAULT,
    /**
     * Anonymous telemetry opt-in (v1.5.19): heartbeat +
     * sanitized crash reports to Admin backend. OFF by
     * default; zero PII when ON.
     */
    val telemetryOptIn: Boolean = false,
    /**
     * Chat-tab text/multimodal model (v1.5.21): defaults to
     * [ChatLogic.CHAT_MODEL]; a deprecated saved id auto-
     * migrates to it on every read (see PreferencesStore).
     */
    val chatModel: String = ChatLogic.CHAT_MODEL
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
            wakeThreshold = sanitizeWakeThreshold(
                stored[KEY_WAKE_THRESHOLD],
                userSet = stored[KEY_WAKE_THRESHOLD_USER_SET]
                    ?: false
            ),
            biometricLockEnabled =
                stored[KEY_BIOMETRIC_LOCK] ?: false,
            novaLanguage = NovaLanguage.decode(
                stored[KEY_NOVA_LANGUAGE]
            ),
            audioPreProcessingEnabled =
                stored[KEY_AUDIO_PREPROCESSING] ?: true,
            studyDndOptIn = stored[KEY_STUDY_DND_OPT_IN] ?: false,
            dynamicColorEnabled =
                stored[KEY_DYNAMIC_COLOR] ?: false,
            hapticsEnabled = stored[KEY_HAPTICS] ?: true,
            permissionChecklistAcknowledged =
                stored[KEY_PERMISSION_CHECKLIST_ACK] ?: false,
            softVoiceBoost = com.shadow.agent.invocation
                .SoftVoiceBoost.decode(stored[KEY_SOFT_VOICE_BOOST]),
            telemetryOptIn = stored[KEY_TELEMETRY_OPT_IN] ?: false,
            // Auto-migrate on read: a deprecated/unknown saved
            // Chat model is exposed as the new default, never
            // as the stale id.
            chatModel = ChatLogic.migrateChatModel(
                stored[KEY_CHAT_MODEL]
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

    /**
     * Persists the Chat model, sanitized through the same
     * migration as reads, so a deprecated id can never be
     * (re-)saved.
     */
    suspend fun setChatModel(chatModel: String) {
        dataStore.edit {
            it[KEY_CHAT_MODEL] =
                ChatLogic.migrateChatModel(chatModel)
        }
    }

    /**
     * One-shot launch migration: rewrites a deprecated/unknown
     * saved Chat model in DataStore to the new default. Reads
     * already migrate (see [preferences]); this also cleans the
     * persisted value. Safe to call on every launch.
     */
    suspend fun migrateDeprecatedChatModel() {
        dataStore.edit { stored ->
            val saved = stored[KEY_CHAT_MODEL]
            if (saved != null &&
                ChatLogic.migrateChatModel(saved) != saved
            ) {
                stored[KEY_CHAT_MODEL] = ChatLogic.CHAT_MODEL
            }
        }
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

    suspend fun setWakeThreshold(threshold: Float) {
        dataStore.edit {
            it[KEY_WAKE_THRESHOLD] =
                threshold.coerceIn(
                    MIN_WAKE_THRESHOLD, MAX_WAKE_THRESHOLD
                )
            // Mark explicit (v1.5.21) so a deliberate 0.80 is
            // preserved instead of migrating as an old default.
            it[KEY_WAKE_THRESHOLD_USER_SET] = true
        }
    }

    suspend fun setBiometricLockEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_BIOMETRIC_LOCK] = enabled }
    }

    suspend fun setNovaLanguage(language: NovaLanguage) {
        dataStore.edit { it[KEY_NOVA_LANGUAGE] = language.mode }
    }

    suspend fun setAudioPreProcessingEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_AUDIO_PREPROCESSING] = enabled }
    }

    suspend fun setStudyDndOptIn(enabled: Boolean) {
        dataStore.edit { it[KEY_STUDY_DND_OPT_IN] = enabled }
    }

    suspend fun setDynamicColorEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_DYNAMIC_COLOR] = enabled }
    }

    suspend fun setHapticsEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_HAPTICS] = enabled }
    }

    suspend fun setSoftVoiceBoost(
        preset: com.shadow.agent.invocation.SoftVoiceBoost
    ) {
        dataStore.edit {
            it[KEY_SOFT_VOICE_BOOST] =
                com.shadow.agent.invocation.SoftVoiceBoost
                    .encode(preset)
        }
    }

    suspend fun setPermissionChecklistAcknowledged(
        acknowledged: Boolean
    ) {
        dataStore.edit {
            it[KEY_PERMISSION_CHECKLIST_ACK] = acknowledged
        }
    }

    // ---- Study DND snapshot (v1.5.9) ------------------------------
    // One integer: the interruption filter from before Nova set
    // PRIORITY. Cleared immediately after restore.

    suspend fun readPriorDndFilter(): Int? =
        dataStore.data.first()[KEY_PRIOR_DND_FILTER]

    suspend fun writePriorDndFilter(filter: Int) {
        dataStore.edit { it[KEY_PRIOR_DND_FILTER] = filter }
    }

    suspend fun clearPriorDndFilter() {
        dataStore.edit { it.remove(KEY_PRIOR_DND_FILTER) }
    }

    /** DndSnapshotStore view over this DataStore. */
    val dndSnapshotStore: com.shadow.agent.focus.DndSnapshotStore
        get() = object : com.shadow.agent.focus.DndSnapshotStore {
            override suspend fun read(): Int? = readPriorDndFilter()
            override suspend fun write(filter: Int) =
                writePriorDndFilter(filter)
            override suspend fun clear() = clearPriorDndFilter()
        }

    suspend fun setTelemetryOptIn(enabled: Boolean) {
        dataStore.edit { it[KEY_TELEMETRY_OPT_IN] = enabled }
    }

    suspend fun setAppearanceMode(mode: AppearanceMode) {
        dataStore.edit {
            it[KEY_APPEARANCE_MODE] = ThemeLogic.encode(mode)
        }
    }

    companion object {
        const val DEFAULT_CURSOR_THEME = "MINIMAL_WHITE"

        /** Wake slider range + default (v1.5.21). Keep in sync
         * with WakeWordConstants MIN/MAX/THRESHOLD. */
        const val MIN_WAKE_THRESHOLD = 0.30f
        const val MAX_WAKE_THRESHOLD = 0.90f
        const val DEFAULT_WAKE_THRESHOLD = 0.55f
        /** v1.5.18 default; a stored copy migrates to 0.58. */
        const val LEGACY_WAKE_THRESHOLD = 0.80f
        /** v1.5.21 default; migrates to 0.55 if not user-set. */
        const val LEGACY_WAKE_THRESHOLD_V1521 = 0.58f
        /** Pre-v1.5.18 default; also migrates to 0.58. */
        const val LEGACY_WAKE_THRESHOLD_OLD = 0.72f

        /**
         * Pure wake-threshold sanitizer (v1.5.21): unset ->
         * 0.58; a stored old default (0.80 or 0.72) -> 0.58 so
         * the more sensitive trigger reaches existing installs;
         * any other stored choice is preserved, clamped to
         * 0.35-0.90. [userSet] (written by setWakeThreshold
         * since v1.5.21) makes an explicit choice
         * distinguishable: an explicit 0.80 is then preserved.
         * A pre-v1.5.21 explicit 0.80 is indistinguishable
         * from the old default and migrates — the slider can
         * set it again, after which it sticks.
         */
        fun sanitizeWakeThreshold(
            stored: Float?,
            userSet: Boolean = false
        ): Float = when {
            stored == null -> DEFAULT_WAKE_THRESHOLD
            !userSet && (stored == LEGACY_WAKE_THRESHOLD ||
                stored == LEGACY_WAKE_THRESHOLD_OLD ||
                stored == LEGACY_WAKE_THRESHOLD_V1521) ->
                DEFAULT_WAKE_THRESHOLD
            else -> stored.coerceIn(
                MIN_WAKE_THRESHOLD, MAX_WAKE_THRESHOLD
            )
        }

        private val KEY_CURSOR_THEME = stringPreferencesKey("cursor_theme")
        private val KEY_SAFETY_STRICT_MODE =
            booleanPreferencesKey("safety_strict_mode")
        private val KEY_ONBOARDING_COMPLETED =
            booleanPreferencesKey("onboarding_completed")
        private val KEY_VOICE_PRESET = stringPreferencesKey("voice_preset")
        private val KEY_LIVE_MODEL = stringPreferencesKey("live_model")
        private val KEY_CHAT_MODEL = stringPreferencesKey("chat_model")
        private val KEY_LAST_UPDATE_CHECK =
            longPreferencesKey("last_update_check_at_ms")
        private val KEY_DISMISSED_UPDATE =
            stringPreferencesKey("dismissed_update_version")
        private val KEY_APPEARANCE_MODE =
            stringPreferencesKey("appearance_mode")
        private val KEY_WAKE_WORD_OPT_IN =
            booleanPreferencesKey("wake_word_opt_in")
        private val KEY_WAKE_THRESHOLD =
            floatPreferencesKey("wake_threshold")
        private val KEY_WAKE_THRESHOLD_USER_SET =
            booleanPreferencesKey("wake_threshold_user_set")
        private val KEY_BIOMETRIC_LOCK =
            booleanPreferencesKey("biometric_lock_enabled")
        private val KEY_NOVA_LANGUAGE =
            stringPreferencesKey("nova_language")
        private val KEY_AUDIO_PREPROCESSING =
            booleanPreferencesKey("audio_preprocessing_enabled")
        private val KEY_STUDY_DND_OPT_IN =
            booleanPreferencesKey("study_dnd_opt_in")
        private val KEY_PRIOR_DND_FILTER =
            intPreferencesKey("nova_prior_dnd_filter")
        private val KEY_DYNAMIC_COLOR =
            booleanPreferencesKey("nova_dynamic_color")
        private val KEY_HAPTICS =
            booleanPreferencesKey("nova_haptics_enabled")
        private val KEY_PERMISSION_CHECKLIST_ACK =
            booleanPreferencesKey("permission_checklist_acknowledged")
        private val KEY_SOFT_VOICE_BOOST =
            stringPreferencesKey("soft_voice_boost")
        private val KEY_TELEMETRY_OPT_IN =
            booleanPreferencesKey("telemetry_opt_in")
    }
}
