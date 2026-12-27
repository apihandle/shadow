package com.shadow.agent.widget

/**
 * Pure routing logic for the v1.5.5 Glance widget + launcher
 * shortcuts. Every entry point (widget button, dynamic shortcut,
 * pinned routine) launches NovaAssistActivity with the same two
 * string extras, so routing is defined and unit-tested in one
 * place. No Android types here.
 */
object NovaWidgetLogic {

    /** Intent extra / ActionParameters key carrying the action id. */
    const val EXTRA_ACTION = "nova_action"

    /** Intent extra carrying the routine name for [Action.ROUTINE]. */
    const val EXTRA_ROUTINE = "nova_routine"

    enum class Action(val id: String, val label: String) {
        TALK("talk", "Talk to Nova"),
        STUDY("study", "Study Tutor"),
        ROUTINE("routine", "Routine"),
        QUICK_ASK("quick_ask", "Quick Ask");

        companion object {
            /** Unknown/missing ids fall back to plain Talk. */
            fun fromId(id: String?): Action =
                entries.firstOrNull { it.id == id } ?: TALK
        }
    }

    /** Widget sizes: responsive 2x1 (compact) and 4x1 (full). */
    const val COMPACT_WIDTH_DP = 160
    const val FULL_WIDTH_DP = 320
    const val WIDGET_HEIGHT_DP = 56

    /** At/above this width the Routine button is shown too. */
    fun showsRoutine(widthDp: Int): Boolean =
        widthDp >= FULL_WIDTH_DP - 40

    /** Top routine shown on the widget when none is customised. */
    const val DEFAULT_TOP_ROUTINE = "Morning Brief"

    /**
     * Picks the widget's routine button label: first custom routine
     * if the user made one, else the Morning Brief built-in.
     */
    fun topRoutineName(customRoutineNames: List<String>): String =
        customRoutineNames.firstOrNull { it.isNotBlank() }
            ?: DEFAULT_TOP_ROUTINE
}
