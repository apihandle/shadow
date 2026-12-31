package com.shadow.agent.focus

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * Smart Study Focus DND (v1.5.9, spec Section 17).
 *
 * Zero-Harm contract:
 * - Strictly opt-in: policy access is requested only from an
 *   explicit user tap/command, never on startup.
 * - Always INTERRUPTION_FILTER_PRIORITY, NEVER
 *   INTERRUPTION_FILTER_NONE — alarms and priority/emergency
 *   calls are never silenced. The user's NotificationPolicy
 *   (custom DND rules) is never read or overwritten.
 * - The exact prior interruption filter is snapshotted before
 *   activation (one small DataStore integer, cleared on restore)
 *   and restored when Study Mode ends, the user turns it off, or
 *   a dangling snapshot is found on app startup after a kill.
 * - Event-driven toggle only: zero polling, no background service.
 */

/** Pure DND decisions, unit-tested without Android. */
object StudyDndLogic {

    /** The only filter Nova ever sets. Mirrors the platform value. */
    const val TARGET_FILTER =
        NotificationManager.INTERRUPTION_FILTER_PRIORITY

    /** Never set by Nova; kept here so tests can assert against it. */
    const val FORBIDDEN_FILTER =
        NotificationManager.INTERRUPTION_FILTER_NONE

    /** What an enable request should do next. */
    enum class EnableAction {
        /** No policy access yet: user must grant it in Settings. */
        NEEDS_POLICY_ACCESS,

        /** Already in a Nova DND session: keep original snapshot. */
        ALREADY_ACTIVE,

        /** Snapshot prior filter, then set PRIORITY. */
        ACTIVATE
    }

    fun enableAction(
        policyAccessGranted: Boolean,
        snapshotAlreadyStored: Boolean
    ): EnableAction = when {
        !policyAccessGranted -> EnableAction.NEEDS_POLICY_ACCESS
        snapshotAlreadyStored -> EnableAction.ALREADY_ACTIVE
        else -> EnableAction.ACTIVATE
    }

    /**
     * Filter to restore on disable/recovery: the snapshotted prior
     * value, or null when no Nova session is active (nothing to do,
     * never touch the user's current filter).
     */
    fun restoreFilter(snapshot: Int?): Int? = snapshot

    /** A snapshot is only valid for known platform filter values. */
    fun isValidSnapshot(value: Int?): Boolean = value != null &&
        value in setOf(
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
            NotificationManager.INTERRUPTION_FILTER_ALL,
            NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_ALARMS
        )

    /**
     * Study-visit DND ownership (v1.5.22). A Study visit owns
     * DND only when entering Study actually turned it on
     * ([StudyDndManager.Outcome.ENABLED]); ALREADY_ON means
     * someone else (manual toggle, Pomodoro) owns it and a
     * Study exit must not restore over them.
     */
    fun visitOwnsDnd(outcome: StudyDndManager.Outcome): Boolean =
        outcome == StudyDndManager.Outcome.ENABLED

    /**
     * Whether leaving a Study visit for Home must restore the
     * prior filter: only when the visit is still active AND it
     * owns DND. Study -> Settings keeps the visit active (no
     * restore yet); Settings -> Back/Home ends it (restore).
     * A Settings visit that never went through Study never
     * touches a manually-enabled DND.
     */
    fun shouldRestoreOnStudyExit(
        studyVisitActive: Boolean,
        visitOwnsDnd: Boolean
    ): Boolean = studyVisitActive && visitOwnsDnd

    /**
     * The async enable race: Study's enable can land after the
     * user already left (prefs read was slow). If ownership is
     * reported while no Study visit is active any more, the
     * filter must be restored immediately instead of leaking.
     */
    fun shouldRestoreLateEnable(
        studyVisitActive: Boolean,
        visitOwnsDnd: Boolean
    ): Boolean = !studyVisitActive && visitOwnsDnd

    /** Hinglish result lines (honest, no fake success). */
    fun resultText(outcome: StudyDndManager.Outcome): String =
        when (outcome) {
            StudyDndManager.Outcome.ENABLED ->
                "Study Focus DND on ho gaya — sirf priority " +
                    "calls aur alarms bajenge, baaki pings band."
            StudyDndManager.Outcome.ALREADY_ON ->
                "Study Focus DND pehle se on hai."
            StudyDndManager.Outcome.RESTORED ->
                "Study Focus DND off — pehle wali notification " +
                    "setting wapas kar di."
            StudyDndManager.Outcome.NOT_ACTIVE ->
                "Study Focus DND on hi nahi tha, kuch change " +
                    "nahi kiya."
            StudyDndManager.Outcome.NEEDS_POLICY_ACCESS ->
                "DND control ke liye ek baar permission chahiye: " +
                    "Settings me Nova ko Do Not Disturb access do, " +
                    "phir dobara bolo."
            StudyDndManager.Outcome.FAILED ->
                "DND change nahi ho paya is phone par."
        }
}

/**
 * Snapshot storage abstraction (DataStore in production, fake in
 * tests). Holds at most one integer: the prior filter.
 */
interface DndSnapshotStore {
    suspend fun read(): Int?
    suspend fun write(filter: Int)
    suspend fun clear()
}

/**
 * Wraps NotificationManager. The platform calls are injectable so
 * snapshot/restore behaviour is unit-testable; production defaults
 * hit the real service.
 */
class StudyDndManager(
    private val snapshotStore: DndSnapshotStore,
    private val policyAccessGranted: () -> Boolean,
    private val currentFilter: () -> Int,
    private val setFilter: (Int) -> Unit
) {
    enum class Outcome {
        ENABLED, ALREADY_ON, RESTORED, NOT_ACTIVE,
        NEEDS_POLICY_ACCESS, FAILED
    }

    /**
     * Turns Study Focus DND on. Snapshots the prior filter ONLY
     * when no Nova session is already active, so a second enable
     * never overwrites the user's true prior state with PRIORITY.
     */
    suspend fun enable(): Outcome {
        val existing = snapshotStore.read()
        return when (
            StudyDndLogic.enableAction(
                policyAccessGranted = runCatching {
                    policyAccessGranted()
                }.getOrDefault(false),
                snapshotAlreadyStored =
                    StudyDndLogic.isValidSnapshot(existing)
            )
        ) {
            StudyDndLogic.EnableAction.NEEDS_POLICY_ACCESS ->
                Outcome.NEEDS_POLICY_ACCESS
            StudyDndLogic.EnableAction.ALREADY_ACTIVE ->
                Outcome.ALREADY_ON
            StudyDndLogic.EnableAction.ACTIVATE -> {
                val previous = runCatching { currentFilter() }
                    .getOrNull() ?: return Outcome.FAILED
                // Persist BEFORE changing anything: if the process
                // dies right after, startup recovery can restore.
                runCatching { snapshotStore.write(previous) }
                    .getOrElse { return Outcome.FAILED }
                val ok = runCatching {
                    setFilter(StudyDndLogic.TARGET_FILTER)
                }.isSuccess
                if (!ok) {
                    runCatching { snapshotStore.clear() }
                    return Outcome.FAILED
                }
                Outcome.ENABLED
            }
        }
    }

    /**
     * Turns Study Focus DND off, restoring the exact prior filter.
     * No snapshot -> NOT_ACTIVE and the user's filter is untouched.
     * The snapshot is cleared only after a successful restore, so
     * a failure can be retried / recovered on next startup.
     */
    suspend fun disable(): Outcome {
        val snapshot = snapshotStore.read()
        val restore = StudyDndLogic.restoreFilter(
            snapshot?.takeIf { StudyDndLogic.isValidSnapshot(it) }
        ) ?: run {
            // Corrupt/absent snapshot: clear junk, touch nothing.
            if (snapshot != null) {
                runCatching { snapshotStore.clear() }
            }
            return Outcome.NOT_ACTIVE
        }
        if (!runCatching { policyAccessGranted() }
                .getOrDefault(false)
        ) {
            return Outcome.NEEDS_POLICY_ACCESS
        }
        val ok = runCatching { setFilter(restore) }.isSuccess
        if (!ok) return Outcome.FAILED
        runCatching { snapshotStore.clear() }
        return Outcome.RESTORED
    }

    /**
     * Startup recovery: a dangling snapshot means the process died
     * (or the user left) mid-session — restore the prior filter.
     * Same path as [disable]; safe no-op when nothing is stored.
     */
    suspend fun recoverOnStartup(): Outcome = disable()

    /** True while a Nova DND session snapshot is stored. */
    suspend fun isActive(): Boolean =
        StudyDndLogic.isValidSnapshot(snapshotStore.read())

    companion object {
        /** Production manager bound to the real NotificationManager. */
        fun create(
            context: Context,
            snapshotStore: DndSnapshotStore
        ): StudyDndManager {
            val manager = context.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as NotificationManager
            return StudyDndManager(
                snapshotStore = snapshotStore,
                policyAccessGranted = {
                    manager.isNotificationPolicyAccessGranted
                },
                currentFilter = { manager.currentInterruptionFilter },
                setFilter = { filter ->
                    manager.setInterruptionFilter(filter)
                }
            )
        }

        /** True when the user already granted DND policy access. */
        fun hasPolicyAccess(context: Context): Boolean =
            runCatching {
                (context.getSystemService(
                    Context.NOTIFICATION_SERVICE
                ) as NotificationManager)
                    .isNotificationPolicyAccessGranted
            }.getOrDefault(false)

        /**
         * Opens the system DND-access screen. Call ONLY from an
         * explicit user tap/command — never on startup.
         */
        fun openPolicyAccessSettings(context: Context): Boolean =
            runCatching {
                context.startActivity(
                    Intent(
                        Settings
                            .ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            }.getOrDefault(false)
    }
}
