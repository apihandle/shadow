package com.shadow.agent.core

import android.annotation.SuppressLint
import android.view.HapticFeedbackConstants
import android.view.View
import java.lang.ref.WeakReference

/**
 * Permission-free semantic haptics (v1.5.12).
 *
 * Uses [View.performHapticFeedback] with semantic
 * [HapticFeedbackConstants] only:
 * - ZERO VIBRATE permission (the constants route through the
 *   system's touch-feedback path, not the Vibrator service).
 * - NEVER passes FLAG_IGNORE_GLOBAL_SETTING, so the user's system
 *   Touch Feedback setting is always honoured.
 * - Single-shot OS primitives on user interaction only; no
 *   background work, no polling, no storage.
 *
 * [enabled] mirrors the Settings toggle (default ON) from
 * DataStore via AppContainer; when OFF every cue is suppressed.
 */
object HapticLogic {

    enum class Cue { CONFIRM, REJECT, TOGGLE_ON, TOGGLE_OFF }

    /**
     * Semantic constant for [cue] on [sdkInt]:
     * - CONFIRM / REJECT exist on API 30+; API 26-29 fall back to
     *   CLOCK_TICK / LONG_PRESS.
     * - TOGGLE_ON / TOGGLE_OFF exist on API 34+; below that both
     *   fall back to CLOCK_TICK.
     * The constants are compile-time inlined ints, so referencing
     * newer ones is safe on older runtimes behind this branch.
     */
    @SuppressLint("NewApi")
    fun constantFor(cue: Cue, sdkInt: Int): Int = when (cue) {
        Cue.CONFIRM ->
            if (sdkInt >= 30) HapticFeedbackConstants.CONFIRM
            else HapticFeedbackConstants.CLOCK_TICK
        Cue.REJECT ->
            if (sdkInt >= 30) HapticFeedbackConstants.REJECT
            else HapticFeedbackConstants.LONG_PRESS
        Cue.TOGGLE_ON ->
            if (sdkInt >= 34) HapticFeedbackConstants.TOGGLE_ON
            else HapticFeedbackConstants.CLOCK_TICK
        Cue.TOGGLE_OFF ->
            if (sdkInt >= 34) HapticFeedbackConstants.TOGGLE_OFF
            else HapticFeedbackConstants.CLOCK_TICK
    }

    /** Toggle-off suppression: no cue fires when disabled. */
    fun shouldFire(enabled: Boolean): Boolean = enabled

    /**
     * SM-2 flashcard grade cue: Easy/Good (quality >= 3 in the
     * 0-5 grade row, Hard=3 in the audio quiz mapping is still a
     * pass) confirm; a failed recall (0-2) rejects. Audio-quiz
     * Hard is mapped by label at the call site instead.
     */
    fun cueForFlashcardGrade(grade: Int): Cue =
        if (grade >= 3) Cue.CONFIRM else Cue.REJECT
}

object NovaHapticsController {

    /** Settings toggle mirror (default ON, v1.5.12). */
    @Volatile
    var enabled: Boolean = true

    /**
     * Foreground activity decor view, registered by MainActivity
     * onResume/cleared onPause, so view-less events (Emergency
     * Stop via double Volume-Down) can still fire a cue while
     * Nova is on screen. Weak: never leaks the activity. When
     * Nova is backgrounded there is no view and the cue is a
     * silent no-op (honest: no VIBRATE permission fallback).
     */
    @Volatile
    private var foregroundView: WeakReference<View>? = null

    fun registerForegroundView(view: View) {
        foregroundView = WeakReference(view)
    }

    fun clearForegroundView(view: View) {
        if (foregroundView?.get() === view) {
            foregroundView = null
        }
    }

    private fun fire(view: View?, cue: HapticLogic.Cue) {
        if (!HapticLogic.shouldFire(enabled)) return
        val target = view ?: foregroundView?.get() ?: return
        // Single-arg overload: respects the system Touch Feedback
        // setting (never FLAG_IGNORE_GLOBAL_SETTING).
        runCatching {
            target.performHapticFeedback(
                HapticLogic.constantFor(
                    cue, android.os.Build.VERSION.SDK_INT
                )
            )
        }
    }

    /** Success: voice command done, Pomodoro start, mic start. */
    fun confirm(view: View? = null) =
        fire(view, HapticLogic.Cue.CONFIRM)

    /** SafetyGate block / failed recall. */
    fun reject(view: View? = null) =
        fire(view, HapticLogic.Cue.REJECT)

    /** Settings / DND switch flips. */
    fun toggle(view: View? = null, on: Boolean) = fire(
        view,
        if (on) HapticLogic.Cue.TOGGLE_ON
        else HapticLogic.Cue.TOGGLE_OFF
    )

    /** Mic Orb start (eyes-free "Nova sun raha hai"). */
    fun micStart(view: View? = null) = confirm(view)

    /**
     * Tier-2 SafetyGate confirmation prompt appearing: strong cue
     * so the user looks at the phone before approving.
     */
    fun tier2Prompt(view: View? = null) = reject(view)

    /** Emergency Stop (double Volume-Down kill switch). */
    fun emergencyStop() = reject(null)

    /** SM-2 grade row tap (0-5). */
    fun flashcardGrade(view: View?, grade: Int) =
        fire(view, HapticLogic.cueForFlashcardGrade(grade))
}
