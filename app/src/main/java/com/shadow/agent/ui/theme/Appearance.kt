package com.shadow.agent.ui.theme

/**
 * User-selectable app appearance (v1.4.0). [LIGHT] is the default for
 * fresh installs and for any missing/unknown persisted value.
 */
enum class AppearanceMode { LIGHT, DARK }

/**
 * Pure encode/decode for the persisted `appearance_mode` preference.
 * Kept free of Android/Compose types so it is unit-testable on the JVM
 * (see ThemeLogicTest).
 */
object ThemeLogic {

    /** Default appearance when nothing valid is stored. */
    val DEFAULT: AppearanceMode = AppearanceMode.LIGHT

    /** Stable persisted form, e.g. "LIGHT" / "DARK". */
    fun encode(mode: AppearanceMode): String = mode.name

    /**
     * Parses a persisted value. Null, blank or unknown values fall back
     * to [DEFAULT] (light); matching is case/whitespace tolerant so a
     * hand-edited or future value never crashes startup.
     */
    fun decode(raw: String?): AppearanceMode =
        when (raw?.trim()?.uppercase()) {
            AppearanceMode.DARK.name -> AppearanceMode.DARK
            AppearanceMode.LIGHT.name -> AppearanceMode.LIGHT
            else -> DEFAULT
        }

    fun isDark(mode: AppearanceMode): Boolean =
        mode == AppearanceMode.DARK
}
