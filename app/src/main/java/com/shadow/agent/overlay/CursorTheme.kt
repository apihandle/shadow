package com.shadow.agent.overlay

/**
 * Refined micro-pointer styles in Shadow's matte monochrome design system.
 *
 * Every theme is a small, crisp pointer with a hairline outline and a
 * soft layered shadow. There are no glowing effects, cartoon arrows or
 * decorative rings: the cursor should read as a precise instrument that
 * belongs on a carbon-black interface.
 */
enum class CursorTheme(
    val displayName: String,
    val fillColor: Int,
    val strokeColor: Int,
    val shadowColor: Int,
    val ringColor: Int
) {
    MINIMAL_WHITE(
        displayName = "Minimal White",
        fillColor = 0xFFFAFAFA.toInt(),
        strokeColor = 0xFF09090B.toInt(),
        shadowColor = 0x55000000,
        ringColor = 0xFFFAFAFA.toInt()
    ),
    FROSTED_GLASS(
        displayName = "Frosted Glass",
        fillColor = 0xB3FFFFFF.toInt(),
        strokeColor = 0xE6FFFFFF.toInt(),
        shadowColor = 0x40000000,
        ringColor = 0xCCFFFFFF.toInt()
    ),
    OBSIDIAN_CHROME(
        displayName = "Obsidian Chrome",
        fillColor = 0xFF141416.toInt(),
        strokeColor = 0xFFFAFAFA.toInt(),
        shadowColor = 0x66000000,
        ringColor = 0xFF8E8E93.toInt()
    ),
    PRECISION_RETICLE(
        displayName = "Precision Reticle",
        fillColor = 0xFFFAFAFA.toInt(),
        strokeColor = 0xFF09090B.toInt(),
        shadowColor = 0x55000000,
        ringColor = 0xFFFAFAFA.toInt()
    );

    companion object {
        fun fromName(name: String?): CursorTheme =
            entries.firstOrNull { it.name == name } ?: MINIMAL_WHITE
    }
}
