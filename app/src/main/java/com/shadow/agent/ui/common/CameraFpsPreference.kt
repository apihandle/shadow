package com.shadow.agent.ui.common

import android.content.Context

/**
 * Live Vision frame-rate choice (v1.5.21): the FPS selector
 * moved off the Camera screen into Settings -> Gemini API &
 * Voice. Stored in a tiny UI-only SharedPreferences file so
 * Camera and Settings share one value without touching the
 * main PreferencesStore. Values snap to [OPTIONS]
 * (0.5 / 0.75 / 1.0 FPS, matching CameraFrameLogic).
 */
object CameraFpsPreference {

    val OPTIONS: List<Float> = listOf(0.5f, 0.75f, 1.0f)
    const val DEFAULT_FPS: Float = 1.0f

    private const val PREFS_NAME = "nova_ui_prefs"
    private const val KEY_CAMERA_FPS = "camera_fps"

    /** Nearest supported option; NaN/garbage -> [DEFAULT_FPS]. */
    fun normalize(fps: Float): Float {
        if (fps.isNaN()) return DEFAULT_FPS
        return OPTIONS.minByOrNull { kotlin.math.abs(it - fps) }
            ?: DEFAULT_FPS
    }

    fun load(context: Context): Float = normalize(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_CAMERA_FPS, DEFAULT_FPS)
    )

    fun save(context: Context, fps: Float) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_CAMERA_FPS, normalize(fps))
            .apply()
    }
}
