package com.shadow.agent.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure external-overlay-sheet decision (v1.5.18).
 *
 * The confirmation sheet (and any external overlay sheet) is
 * shown only when MainActivity is NOT in the foreground —
 * inside the app the in-app UI owns the interaction, and an
 * external sheet over Nova herself caused stacking/loops —
 * and only when no sheet is already visible (single instance,
 * never stacked). Pure and unit-tested.
 */
object OverlaySheetLogic {
    enum class Decision {
        SHOW,
        BLOCKED_MAIN_FOREGROUND,
        BLOCKED_ALREADY_VISIBLE
    }

    fun decide(
        mainActivityForeground: Boolean,
        sheetAlreadyVisible: Boolean
    ): Decision = when {
        mainActivityForeground ->
            Decision.BLOCKED_MAIN_FOREGROUND
        sheetAlreadyVisible ->
            Decision.BLOCKED_ALREADY_VISIBLE
        else -> Decision.SHOW
    }
}

/**
 * Process-wide overlay visibility + MainActivity foreground
 * registry (v1.5.18).
 *
 * - [mainActivityForeground] is set by MainActivity
 *   onResume/onPause and gates the external confirmation
 *   sheet via [OverlaySheetLogic].
 * - [visible] is true while any external overlay window
 *   (confirmation sheet, cursor, Stop pill) is on screen;
 *   the wake-word service hard-pauses listening while it is.
 * - [acquire]/[release] are the single-instance lock: each
 *   token can be held once, so overlays can never stack or
 *   re-show in a loop. Transient tap pulses are deliberately
 *   not registered (250-450 ms; pausing wake for them would
 *   churn the mic on every agent tap).
 */
object OverlayVisibility {
    const val TOKEN_CONFIRMATION = "confirmation_sheet"
    const val TOKEN_CURSOR = "cursor"
    const val TOKEN_STOP_PILL = "stop_pill"

    private val _mainActivityForeground =
        MutableStateFlow(false)
    val mainActivityForeground: StateFlow<Boolean> =
        _mainActivityForeground.asStateFlow()

    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    private val held = mutableSetOf<String>()

    fun setMainActivityForeground(foreground: Boolean) {
        _mainActivityForeground.value = foreground
    }

    /**
     * Take the single-instance lock for [token]. Returns false
     * (and changes nothing) when it is already held.
     */
    @Synchronized
    fun acquire(token: String): Boolean {
        if (!held.add(token)) return false
        _visible.value = true
        return true
    }

    @Synchronized
    fun release(token: String) {
        held.remove(token)
        _visible.value = held.isNotEmpty()
    }

    @Synchronized
    fun isHeld(token: String): Boolean = token in held
}
