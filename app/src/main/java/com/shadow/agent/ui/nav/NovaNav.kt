package com.shadow.agent.ui.nav

/**
 * Bottom-navigation state (v1.5.19): exactly four tabs —
 * Home / Camera / Brain / Chat. History lives inside Brain,
 * Tools stays reachable from Home, Settings is a top-bar icon
 * (not a tab). Pure logic, JVM unit-testable.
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

    /** The quick text input belongs to Home only; Chat has its own. */
    fun showHomeInput(tab: NovaTab, toolsOpen: Boolean): Boolean =
        tab == NovaTab.HOME && !toolsOpen

    /** Raised centre mic is a Home voice action, kept on every tab. */
    fun micVisible(tab: NovaTab): Boolean = true

    fun isSelected(current: NovaTab, candidate: NovaTab): Boolean =
        current == candidate

    /** Selecting a tab always closes the Home Tools overlay. */
    fun toolsOpenAfterSelect(tab: NovaTab): Boolean = false
}
