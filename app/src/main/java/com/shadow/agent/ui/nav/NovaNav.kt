package com.shadow.agent.ui.nav

/**
 * Bottom-navigation state (v1.5.21 UI cleanup): exactly four
 * tabs — Home / Camera / Brain / Chat. History lives inside
 * Brain, Settings is a top-bar icon (not a tab), and there is
 * no Tools screen or Home text input any more (the tool
 * registry itself is untouched; tools run by voice/chat).
 * Pure logic, JVM unit-testable.
 */
enum class NovaTab(val label: String) {
    HOME("Home"),
    CAMERA("Camera"),
    BRAIN("Brain"),
    CHAT("Chat");

    companion object {
        /** Unknown/legacy names (HISTORY/TOOLS/SETTINGS) -> HOME. */
        fun fromName(name: String?): NovaTab =
            entries.firstOrNull {
                it.name.equals(name?.trim(), ignoreCase = true)
            } ?: HOME
    }
}

object NovaNavLogic {
    val tabs: List<NovaTab> = NovaTab.entries

    /**
     * Raised centre mic FAB: shown on Home/Camera/Brain, hidden
     * on Chat, where the dock is a flat 4-tab bar and the
     * composer has no mic icon either.
     */
    fun micVisible(tab: NovaTab): Boolean = tab != NovaTab.CHAT

    fun isSelected(current: NovaTab, candidate: NovaTab): Boolean =
        current == candidate

    /**
     * Back press (v1.5.22): from Camera/Brain/Chat back goes to
     * the Home tab first, never straight out of the app. Null on
     * Home means "no tab to return to" — the system back (exit)
     * is allowed to proceed.
     */
    fun backTarget(current: NovaTab): NovaTab? =
        if (current == NovaTab.HOME) null else NovaTab.HOME

    /** A foreground "Hey Nova" wake always lands on Home. */
    fun wakeTarget(): NovaTab = NovaTab.HOME

    /**
     * Home top-bar status pill label: exactly one of
     * "Live Ready" / "Listening" / "Sleeping". Standby
     * ("Nova, so jao") wins over listening signals.
     */
    fun homeStatusLabel(
        standby: Boolean,
        micActive: Boolean,
        wakeRunning: Boolean
    ): String = when {
        standby -> "Sleeping"
        micActive || wakeRunning -> "Listening"
        else -> "Live Ready"
    }

    /**
     * The tiny Home accessibility warning pill shows only while
     * accessibility is OFF and the user has not dismissed it.
     */
    fun showAccessibilityWarning(
        accessibilityHealthy: Boolean,
        dismissed: Boolean
    ): Boolean = !accessibilityHealthy && !dismissed
}
