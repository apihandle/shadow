package com.shadow.agent.ui.settings

/**
 * Categorized Settings hub (v1.5.19, Persona v1.5.23):
 * eight sub-screens, no
 * single dump page. Every existing settings section is mapped
 * to exactly one category (see [SettingsCategory.sections]);
 * a section with no mapping must not be rendered as a dead row.
 * Pure logic, JVM unit-testable.
 */
enum class SettingsCategory(
    val title: String,
    val subtitle: String,
    val sections: List<String>
) {
    GEMINI_VOICE(
        "Gemini API & Voice",
        "API key, Live model, voice preset, language, " +
            "camera frame rate",
        listOf(
            "Gemini API Key", "Live Model", "Voice Preset",
            "Language & Voice", "Live Vision Frame Rate"
        )
    ),
    WAKE_AUDIO(
        "Wake Word & Audio",
        "\"Hey Nova\", sensitivity, echo/noise cancellation",
        listOf("Voice & Launch")
    ),
    LOCK_SECURITY(
        "Phone Lock & Security",
        "PIN/pattern lock, biometric lock, SafetyGate",
        listOf("Phone Lock", "Privacy & Security", "SafetyGate")
    ),
    ACCESSIBILITY_HEALTH(
        "Accessibility & System Health",
        "Permissions, focus insights, DND, diagnostics",
        listOf(
            "System Health", "Permissions", "Focus Insights",
            "Study Focus DND", "Diagnostics"
        )
    ),
    BRAIN_MEMORY(
        "Nova Brain & Memory",
        "Memories, study profile, backup/restore",
        listOf("Nova Brain", "Study Profile", "Data & Backup")
    ),
    APPEARANCE_CONTROLS(
        "Appearance & Controls",
        "Light/dark, dynamic colour, haptics, cursor",
        listOf("Appearance & Accessibility", "Cursor Style")
    ),
    PERSONA_GF(
        "Persona & GF Mode",
        "Normal / GF mode, GF name, voice, character image, memory",
        listOf("Persona & GF Mode")
    ),
    ADMIN_UPDATES_ABOUT(
        "Admin Sync, Updates & About",
        "Signed config sync, app updates, version",
        listOf("Admin Sync", "App Updates", "About")
    );

    companion object {
        fun fromName(name: String?): SettingsCategory? =
            entries.firstOrNull {
                it.name.equals(name?.trim(), ignoreCase = true)
            }

        /** Category owning [section], or null if unmapped. */
        fun ownerOf(section: String): SettingsCategory? =
            entries.firstOrNull { section in it.sections }
    }
}

/** Pure validation for the Phone Lock UI (core store is elsewhere). */
object LockUiLogic {
    const val MIN_PIN_LENGTH = 4
    const val MAX_PIN_LENGTH = 8
    const val MIN_PATTERN_POINTS = 4
    const val PATTERN_GRID_SIZE = 9

    fun pinError(pin: String, confirm: String): String? = when {
        pin.length < MIN_PIN_LENGTH ->
            "PIN kam se kam $MIN_PIN_LENGTH digit ka rakho."
        pin.length > MAX_PIN_LENGTH ->
            "PIN zyada se zyada $MAX_PIN_LENGTH digit ka rakho."
        !pin.all { it.isDigit() } -> "PIN me sirf digits rakho."
        pin != confirm -> "Dono PIN match nahi ho rahe."
        else -> null
    }

    fun patternError(points: List<Int>): String? = when {
        points.size < MIN_PATTERN_POINTS ->
            "Pattern me kam se kam $MIN_PATTERN_POINTS points jodo."
        points.any { it !in 0 until PATTERN_GRID_SIZE } ->
            "Pattern point galat hai."
        points.distinct().size != points.size ->
            "Ek point dobara nahi aa sakta."
        else -> null
    }

    /** Tapping an already-chosen point is ignored, never duplicated. */
    fun patternAfterTap(points: List<Int>, tapped: Int): List<Int> =
        if (tapped in points || tapped !in 0 until PATTERN_GRID_SIZE) {
            points
        } else {
            points + tapped
        }
}
