package com.shadow.agent.ui.theme

/**
 * Pure adaptive-layout + Material You branching logic (v1.5.12).
 *
 * Width/height thresholds mirror the Material 3 window size classes
 * (compact < 600dp, medium 600-839dp, expanded >= 840dp width;
 * compact height < 480dp) but are computed from Compose
 * BoxWithConstraints dp values, so no extra window-size-class
 * dependency (and no new native code) is needed. Everything here is
 * plain Int/Boolean math so it is unit-testable on the JVM.
 */
object AdaptiveLogic {

    enum class WidthClass { COMPACT, MEDIUM, EXPANDED }

    enum class HeightClass { COMPACT, MEDIUM, EXPANDED }

    /** Material 3 width breakpoints, in dp. */
    const val MEDIUM_WIDTH_DP = 600
    const val EXPANDED_WIDTH_DP = 840

    /** Material 3 height breakpoints, in dp. */
    const val MEDIUM_HEIGHT_DP = 480
    const val EXPANDED_HEIGHT_DP = 900

    fun widthClass(widthDp: Int): WidthClass = when {
        widthDp < MEDIUM_WIDTH_DP -> WidthClass.COMPACT
        widthDp < EXPANDED_WIDTH_DP -> WidthClass.MEDIUM
        else -> WidthClass.EXPANDED
    }

    fun heightClass(heightDp: Int): HeightClass = when {
        heightDp < MEDIUM_HEIGHT_DP -> HeightClass.COMPACT
        heightDp < EXPANDED_HEIGHT_DP -> HeightClass.MEDIUM
        else -> HeightClass.EXPANDED
    }

    /**
     * Medium/expanded widths (tablets, unfolded foldables, landscape
     * split-screen panes) get a left NavigationRail instead of
     * relying on in-screen navigation affordances alone.
     */
    fun useNavigationRail(widthDp: Int): Boolean =
        widthClass(widthDp) != WidthClass.COMPACT

    /**
     * Expanded width can afford a two-pane Study layout
     * (Study/chat beside Flashcards/PDF/Notes).
     */
    fun useTwoPane(widthDp: Int): Boolean =
        widthClass(widthDp) == WidthClass.EXPANDED

    /**
     * Compact height = Android split-screen top/bottom pane (or a
     * short landscape window): collapse non-essential chrome
     * (banners/headers) and keep Mic Orb + chat input / Study PDF
     * canvas prioritised.
     */
    fun isCompactSplitScreen(heightDp: Int): Boolean =
        heightClass(heightDp) == HeightClass.COMPACT

    /**
     * Material You dynamic color is opt-in (default OFF preserves
     * the Dark Shadow brand palette) and only exists on API 31+
     * (Android 12, Build.VERSION_CODES.S). Below that the fixed
     * Nova palette is always used, whatever the toggle says.
     */
    fun dynamicColorAllowed(sdkInt: Int, optIn: Boolean): Boolean =
        optIn && sdkInt >= 31

    /** Settings shows the dynamic-color toggle only on API 31+. */
    fun dynamicColorToggleVisible(sdkInt: Int): Boolean =
        sdkInt >= 31
}
