package com.shadow.agent.core

/**
 * Pure permission-checklist state machine — no Android APIs, so every
 * transition is unit-testable on the JVM (see PermissionOnboardingTest).
 *
 * Minimal upfront (v1.5.26): the checklist asks for ONLY
 * Microphone, Notifications and Accessibility. Camera, Contacts,
 * Call log, Call/Answer phone, Notification access, Write
 * settings, Overlay, DND policy and every other grant are
 * strictly on-demand at feature use — they are never checklist
 * rows and never nag. Their [PermissionKind] values stay so
 * on-demand use sites can name them, but [evaluate] never
 * returns them.
 *
 * Required rows block nothing by force (Zero-Harm: the user may always
 * explicitly continue), but the checklist keeps showing on first open
 * until every required row is granted or the user continues anyway.
 */

/** One row of the permission checklist, in display order. */
enum class PermissionKind {
    MICROPHONE,
    NOTIFICATIONS,
    OVERLAY,
    ACCESSIBILITY,
    WRITE_SETTINGS,
    DND_POLICY,
    // On-demand only (v1.5.26): never checklist rows. Overlay,
    // write-settings, DND and v1.5.20 contacts/calls are asked
    // at feature use, not upfront.
    CONTACTS,
    CALL_LOG,
    CALL_PHONE,
    ANSWER_PHONE_CALLS
}

/** Live badge shown on a checklist row. */
enum class PermissionBadge { GRANTED, REQUIRED, OPTIONAL }

/** Resolved state of one checklist row. */
data class PermissionRowState(
    val kind: PermissionKind,
    /** True for rows Nova needs for its core voice/control features. */
    val required: Boolean,
    val granted: Boolean,
    /**
     * False when the permission does not exist on this Android version
     * (notifications below API 33): the row counts as granted and the
     * UI labels it "Granted · N/A on this Android version".
     */
    val applicable: Boolean = true
) {
    val badge: PermissionBadge
        get() = when {
            granted -> PermissionBadge.GRANTED
            required -> PermissionBadge.REQUIRED
            else -> PermissionBadge.OPTIONAL
        }

    /** A required row still waiting on the user. */
    val isMissingRequired: Boolean get() = required && !granted
}

/** Whole-checklist snapshot derived from the live grant map. */
data class PermissionChecklistState(
    val rows: List<PermissionRowState>
) {
    fun row(kind: PermissionKind): PermissionRowState =
        rows.first { it.kind == kind }

    val requiredRows: List<PermissionRowState>
        get() = rows.filter { it.required }

    val requiredGrantedCount: Int
        get() = requiredRows.count { it.granted }

    val requiredTotal: Int get() = requiredRows.size

    /** True when every required row is granted (optional ignored). */
    val requiredComplete: Boolean
        get() = requiredRows.all { it.granted }

    /** First required row still missing, in display order, or null. */
    val nextMissing: PermissionKind?
        get() = rows.firstOrNull { it.isMissingRequired }?.kind
}

/** What tapping a runtime-permission row should do next. */
enum class RuntimePermissionAction {
    /** Already granted: nothing to request. */
    GRANTED,

    /** Show the system runtime dialog. */
    REQUEST,

    /**
     * Permanently denied ("don't ask again" / denied twice): the
     * dialog would be auto-denied, so send the user to App Settings.
     */
    OPEN_APP_SETTINGS
}

/** Pre-flight decision before a screen-control function runs. */
enum class ScreenControlGuard {
    /** Accessibility is on: the function may proceed. */
    ALLOW,

    /** Accessibility is off: inform the user and open Settings. */
    BLOCKED_ACCESSIBILITY_OFF
}

object PermissionLogic {

    /** POST_NOTIFICATIONS is a runtime permission only on API 33+. */
    const val NOTIFICATIONS_RUNTIME_SDK = 33

    /**
     * The ONLY upfront checklist rows, in display order
     * (v1.5.26). Everything else is on-demand at feature use.
     */
    val UPFRONT_KINDS: List<PermissionKind> = listOf(
        PermissionKind.MICROPHONE,
        PermissionKind.NOTIFICATIONS,
        PermissionKind.ACCESSIBILITY
    )

    /** Rows Nova needs upfront; all three are required. */
    val REQUIRED_KINDS: Set<PermissionKind> =
        UPFRONT_KINDS.toSet()

    /** True when [kind] belongs on the upfront checklist. */
    fun isUpfront(kind: PermissionKind): Boolean =
        kind in REQUIRED_KINDS

    /**
     * Resolve the upfront rows (only [UPFRONT_KINDS]) from the
     * live grant map. Missing map entries count as not granted;
     * entries for on-demand kinds are ignored. Notifications
     * below API 33 are auto-granted (no runtime dialog exists)
     * and marked not applicable, whatever the map says.
     */
    fun evaluate(
        sdkInt: Int,
        granted: Map<PermissionKind, Boolean>
    ): PermissionChecklistState {
        val rows = UPFRONT_KINDS.map { kind ->
            val notificationsNa = kind == PermissionKind.NOTIFICATIONS &&
                sdkInt < NOTIFICATIONS_RUNTIME_SDK
            PermissionRowState(
                kind = kind,
                required = kind in REQUIRED_KINDS,
                granted = notificationsNa || granted[kind] == true,
                applicable = !notificationsNa
            )
        }
        return PermissionChecklistState(rows)
    }

    /**
     * First-open gate: after the existing onboarding/API-key flow the
     * checklist shows until every required permission is granted or
     * the user explicitly continues (acknowledged). Optional rows
     * never keep it on screen.
     */
    fun shouldShowChecklist(
        onboardingCompleted: Boolean,
        checklistAcknowledged: Boolean,
        requiredComplete: Boolean
    ): Boolean = onboardingCompleted &&
        !checklistAcknowledged &&
        !requiredComplete

    /**
     * Runtime-permission tap behaviour from the Android rationale
     * signal: rationale=true means denied once but askable again;
     * rationale=false after a request means permanently denied, so
     * the only honest path left is App Settings. Before any request
     * rationale is also false, hence [hasRequested] must be tracked.
     */
    fun runtimeAction(
        granted: Boolean,
        hasRequested: Boolean,
        shouldShowRationale: Boolean
    ): RuntimePermissionAction = when {
        granted -> RuntimePermissionAction.GRANTED
        hasRequested && !shouldShowRationale ->
            RuntimePermissionAction.OPEN_APP_SETTINGS
        else -> RuntimePermissionAction.REQUEST
    }

    /** Pre-flight guard for any screen-control entry point. */
    fun screenControlGuard(
        accessibilityEnabled: Boolean
    ): ScreenControlGuard =
        if (accessibilityEnabled) ScreenControlGuard.ALLOW
        else ScreenControlGuard.BLOCKED_ACCESSIBILITY_OFF
}
