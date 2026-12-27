package com.shadow.agent.backup

import android.content.Context
import com.shadow.agent.core.OnboardingLogic
import com.shadow.agent.core.PreferencesStore
import com.shadow.agent.core.ShadowPreferences
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.overlay.CursorTheme
import com.shadow.agent.study.FlashcardStore
import com.shadow.agent.study.StudyProfileStore
import com.shadow.agent.superassistant.RoutinesStore
import com.shadow.agent.ui.theme.ThemeLogic
import kotlinx.coroutines.flow.first

/**
 * Android side of .novabak backup/restore (v1.5.7). The SAF
 * pickers live in Settings; this class only reads/writes Nova's
 * own local stores.
 *
 * Secret exclusion: export reads ONLY the study profile,
 * flashcards, custom routines and the allowlisted safe prefs
 * below. API keys, keystore material and notification/clipboard
 * data are never read here, so they cannot leak into a backup.
 *
 * Import is validate-before-commit with atomic rollback: the
 * file is fully validated by [BackupLogic.decode] first, the
 * current state is snapshotted, and any failure while applying
 * restores the snapshot before reporting the error.
 */
class BackupManager(
    context: Context,
    private val preferencesStore: PreferencesStore
) {

    private val appContext = context.applicationContext
    private val profileStore = StudyProfileStore(appContext)
    private val flashcardStore = FlashcardStore(appContext)
    private val routinesStore = RoutinesStore(appContext)

    sealed interface ImportResult {
        data class Restored(val summary: String) : ImportResult
        data class Failed(val reason: String) : ImportResult
    }

    /** Safe-prefs snapshot from current preferences (allowlist). */
    private fun safePrefsOf(
        prefs: ShadowPreferences
    ): Map<String, String> = BackupLogic.filterSafePrefs(
        mapOf(
            "appearanceMode" to ThemeLogic.encode(
                prefs.appearanceMode
            ),
            "cursorTheme" to prefs.cursorTheme,
            "safetyStrictMode" to prefs.safetyStrictMode.toString(),
            "voicePreset" to prefs.voicePreset,
            "liveModel" to prefs.liveModel,
            "wakeWordOptIn" to prefs.wakeWordOptIn.toString()
        )
    )

    /**
     * Builds the .novabak JSON, or null when it would exceed the
     * export size guard (caller shows an error, writes nothing).
     */
    suspend fun exportJson(): String? {
        val prefs = preferencesStore.preferences.first()
        return BackupLogic.encode(
            BackupLogic.NovaBackup(
                exportedAtEpoch = System.currentTimeMillis(),
                studyProfile = profileStore.load(),
                flashcards = flashcardStore.loadAll(),
                customRoutines = routinesStore.loadCustom(),
                safePrefs = safePrefsOf(prefs)
            )
        )
    }

    /**
     * Validates [text] completely, then applies it. On any
     * apply failure the pre-import snapshot is restored, so a
     * malformed or half-applied backup never leaves Nova in a
     * mixed state.
     */
    suspend fun importJson(
        text: String,
        byteSize: Int? = null
    ): ImportResult {
        val backup = when (
            val decoded = BackupLogic.decode(text, byteSize)
        ) {
            is BackupLogic.DecodeResult.Invalid ->
                return ImportResult.Failed(decoded.reason)
            is BackupLogic.DecodeResult.Valid -> decoded.backup
        }

        // Snapshot everything the import may touch.
        val oldProfile = profileStore.load()
        val oldCards = flashcardStore.loadAll()
        val oldRoutines = routinesStore.loadCustom()
        val oldPrefs = preferencesStore.preferences.first()

        val applied = runCatching {
            if (backup.studyProfile == null) {
                profileStore.reset()
            } else {
                profileStore.save(backup.studyProfile)
            }
            flashcardStore.replaceAll(backup.flashcards)
            check(routinesStore.saveAllCustom(backup.customRoutines)) {
                "routines over size cap"
            }
            applySafePrefs(backup.safePrefs)
        }
        if (applied.isFailure) {
            // Atomic rollback to the snapshot.
            runCatching {
                if (oldProfile == null) {
                    profileStore.reset()
                } else {
                    profileStore.save(oldProfile)
                }
                flashcardStore.replaceAll(oldCards)
                routinesStore.saveAllCustom(oldRoutines)
            }
            runCatching { applySafePrefs(safePrefsOf(oldPrefs)) }
            return ImportResult.Failed(
                "Restore beech me fail ho gaya — purana data " +
                    "wapas la diya, kuch change nahi hua."
            )
        }
        return ImportResult.Restored(
            "Backup restore ho gaya: study profile, " +
                "${backup.flashcards.size} flashcards, " +
                "${backup.customRoutines.size} routines aur " +
                "safe settings."
        )
    }

    /**
     * Applies allowlisted prefs only, sanitizing every value the
     * same way normal Settings writes do. Unknown cursor themes
     * are skipped rather than persisted.
     */
    private suspend fun applySafePrefs(prefs: Map<String, String>) {
        val safe = BackupLogic.filterSafePrefs(prefs)
        safe["appearanceMode"]?.let {
            preferencesStore.setAppearanceMode(ThemeLogic.decode(it))
        }
        safe["cursorTheme"]?.let { theme ->
            if (CursorTheme.entries.any { it.name == theme }) {
                preferencesStore.setCursorTheme(theme)
            }
        }
        safe["safetyStrictMode"]?.let {
            preferencesStore.setSafetyStrictMode(it == "true")
        }
        safe["voicePreset"]?.let {
            preferencesStore.setVoicePreset(
                LiveProtocol.sanitizeVoice(it)
            )
        }
        safe["liveModel"]?.let {
            preferencesStore.setLiveModel(
                OnboardingLogic.sanitizeModel(it)
            )
        }
        safe["wakeWordOptIn"]?.let {
            preferencesStore.setWakeWordOptIn(it == "true")
        }
    }
}
