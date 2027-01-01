package com.shadow.agent.security

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Sensitive-screen privacy shield (v1.5.10): route-scoped
 * FLAG_SECURE + overlay guard + Android 15 screen-recording
 * detection.
 *
 * FLAG_SECURE is applied ONLY while a sensitive screen
 * (Phone Lock & Security PIN/Pattern entry, or the Gemini
 * API key entry) is composed, and is
 * cleared on dispose — Study/Home stay screenshot-friendly so
 * notes and flashcards can still be captured. On API 31+
 * Window.setHideOverlayWindows(true) additionally blocks
 * third-party tapjacking overlays on those screens
 * (HIDE_OVERLAY_WINDOWS permission).
 *
 * On API 35+ [ScreenRecordingGuard] registers a
 * WindowManager screen-recording callback in MainActivity
 * onStart and removes it in onStop (DETECT_SCREEN_RECORDING
 * permission), inspecting the synchronous initial return value
 * so a recorder started BEFORE Nova came to the foreground is
 * caught immediately. While recording is visible,
 * [ScreenRecordingState] drives a non-blocking banner, masks
 * the API-key preview in Settings, and pauses see_screen.
 */

/** Pure branching/masking logic; no Android types, unit-tested. */
object PrivacyShieldLogic {

    /** First API level with Window.setHideOverlayWindows(). */
    const val OVERLAY_GUARD_MIN_SDK = 31

    /** First API level with screen-recording detection. */
    const val RECORDING_DETECTION_MIN_SDK = 35

    /** Non-blocking banner shown while recording is visible. */
    const val RECORDING_BANNER: String =
        "Screen recording chal rahi hai — API key chhupa di " +
            "hai aur see_screen roka hai. Recording band " +
            "karte hi sab normal ho jayega."

    /** see_screen refusal while recording is visible. */
    const val SEE_SCREEN_PAUSED_MESSAGE: String =
        "see_screen is paused: screen recording is visible " +
            "(Android 15 privacy shield). Do not retry until " +
            "the user stops recording; use " +
            "get_screen_elements meanwhile."

    /** Mask shown instead of the key preview while recording. */
    const val MASKED_KEY_PREVIEW: String =
        "•••••••• (recording ke dauran chhupa hai)"

    /**
     * Route names that hold secrets and must be FLAG_SECURE.
     * Study/Home/chat/flashcards are deliberately absent:
     * screenshots of notes must keep working.
     */
    // v1.5.25: only secret-entry screens. The Settings hub
    // itself ("settings") and backup are NOT secured.
    private val SENSITIVE_ROUTES = setOf(
        "api_key_vault", "gemini_api_voice",
        "phone_lock_security", "biometric"
    )

    /** True when [route] is a sensitive (secret-holding) route. */
    fun isSensitiveRoute(route: String?): Boolean =
        route?.trim()?.lowercase() in SENSITIVE_ROUTES

    /** FLAG_SECURE applies only on sensitive routes. */
    fun shouldSecure(route: String?): Boolean =
        isSensitiveRoute(route)

    /** Overlay guard (setHideOverlayWindows) exists on [sdkInt]. */
    fun overlayGuardSupported(sdkInt: Int): Boolean =
        sdkInt >= OVERLAY_GUARD_MIN_SDK

    /** Recording detection callback exists on [sdkInt]. */
    fun recordingDetectionSupported(sdkInt: Int): Boolean =
        sdkInt >= RECORDING_DETECTION_MIN_SDK

    /**
     * Interprets a recording state value (the synchronous
     * initial return of addScreenRecordingCallback, or a later
     * callback invocation) against the platform's VISIBLE
     * constant. Checking the initial return — not only later
     * callbacks — is what catches pre-started recorders.
     */
    fun recordingVisible(state: Int, visibleState: Int): Boolean =
        state == visibleState

    /**
     * What the Settings key preview may show: the key itself
     * normally, [MASKED_KEY_PREVIEW] while recording is
     * visible, null when no key is being shown.
     */
    fun maskKeyPreview(
        shownKey: String?,
        recordingVisible: Boolean
    ): String? = when {
        shownKey == null -> null
        recordingVisible -> MASKED_KEY_PREVIEW
        else -> shownKey
    }

    /** see_screen may capture only when no recording is visible. */
    fun seeScreenAllowed(recordingVisible: Boolean): Boolean =
        !recordingVisible
}

/**
 * Process-wide "screen recording is visible" state (RAM only).
 * Fed by [ScreenRecordingGuard]; read by the banner, the
 * Settings key preview and ToolExecutor's see_screen check.
 *
 * The last known value deliberately survives onStop
 * unregistration: see_screen runs while the user is in OTHER
 * apps (MainActivity stopped), so resetting here would unpause
 * capture exactly when it matters. The next onStart
 * re-registration re-reads the synchronous initial state and
 * clears a stale "visible" once recording has stopped.
 */
object ScreenRecordingState {

    private val _isRecordingVisible = MutableStateFlow(false)

    /** True while a screen recording is visible (API 35+). */
    val isRecordingVisible: StateFlow<Boolean> =
        _isRecordingVisible.asStateFlow()

    fun update(visible: Boolean) {
        _isRecordingVisible.value = visible
    }
}

/**
 * Registers/unregisters the API 35+ screen-recording callback.
 * MainActivity calls [register] in onStart and [unregister] in
 * onStop: OS-pushed events only, zero polling, zero battery
 * cost while backgrounded.
 */
object ScreenRecordingGuard {

    private var callback: java.util.function.Consumer<Int>? =
        null

    /**
     * Starts detection on [activity] (no-op below API 35 or
     * when already registered). The synchronous return value of
     * addScreenRecordingCallback is inspected immediately so a
     * recording started before Nova foregrounded is caught
     * without waiting for a state change.
     */
    fun register(activity: Activity) {
        if (!PrivacyShieldLogic.recordingDetectionSupported(
                Build.VERSION.SDK_INT
            )
        ) {
            return
        }
        if (callback != null) return
        val windowManager = activity
            .getSystemService(WindowManager::class.java) ?: return
        val recordingCallback =
            java.util.function.Consumer<Int> { state ->
                ScreenRecordingState.update(
                    PrivacyShieldLogic.recordingVisible(
                        state,
                        WindowManager
                            .SCREEN_RECORDING_STATE_VISIBLE
                    )
                )
            }
        val initialState = runCatching {
            windowManager.addScreenRecordingCallback(
                activity.mainExecutor, recordingCallback
            )
        }.getOrNull() ?: return
        callback = recordingCallback
        // Synchronous initial state: catches pre-started
        // recorders right away, and clears a stale "visible"
        // left over from a previous foreground session.
        ScreenRecordingState.update(
            PrivacyShieldLogic.recordingVisible(
                initialState,
                WindowManager.SCREEN_RECORDING_STATE_VISIBLE
            )
        )
    }

    /** Stops detection; last known state is kept (see above). */
    fun unregister(activity: Activity) {
        val recordingCallback = callback ?: return
        callback = null
        if (!PrivacyShieldLogic.recordingDetectionSupported(
                Build.VERSION.SDK_INT
            )
        ) {
            return
        }
        val windowManager = activity
            .getSystemService(WindowManager::class.java) ?: return
        runCatching {
            windowManager.removeScreenRecordingCallback(
                recordingCallback
            )
        }
    }
}

/** Unwraps a Compose [Context] to its host [Activity], if any. */
private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

/**
 * Route-scoped FLAG_SECURE for sensitive Compose screens.
 * While [enabled] and composed, the host window gets
 * FLAG_SECURE (no screenshots/recording of secrets) and, on
 * API 31+, hide-overlay-windows (no tapjacking overlays).
 * Both are cleared in onDispose, so returning to Study/Home
 * restores normal screenshots. Apply at most once per window
 * (screen level) — nested instances would clear each other.
 */
@Composable
fun SecureScreenEffect(enabled: Boolean = true) {
    val context = LocalContext.current
    DisposableEffect(enabled, context) {
        val window = if (enabled) {
            context.findActivity()?.window
        } else {
            null
        }
        if (window != null) {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SECURE
            )
            if (PrivacyShieldLogic.overlayGuardSupported(
                    Build.VERSION.SDK_INT
                )
            ) {
                runCatching { window.setHideOverlayWindows(true) }
            }
        }
        onDispose {
            if (window != null) {
                window.clearFlags(
                    WindowManager.LayoutParams.FLAG_SECURE
                )
                if (PrivacyShieldLogic.overlayGuardSupported(
                        Build.VERSION.SDK_INT
                    )
                ) {
                    runCatching {
                        window.setHideOverlayWindows(false)
                    }
                }
            }
        }
    }
}
