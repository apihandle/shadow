package com.shadow.agent.superassistant

import android.content.Context

/**
 * Persists user-defined routines as JSON in SharedPreferences.
 *
 * Built-in routines ([SuperAssistantLogic.builtInRoutines]) are never
 * written to disk; only custom routines are stored, and only when the
 * encoded JSON stays under
 * [SuperAssistantLogic.MAX_ROUTINE_JSON_BYTES] (10 KB). A save that
 * would exceed the cap is refused and leaves the previous value
 * untouched.
 */
class RoutinesStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Built-ins first, then stored custom routines. */
    fun loadAll(): List<SuperAssistantLogic.Routine> {
        val builtins = SuperAssistantLogic.builtInRoutines()
        val builtinIds = builtins.map { it.id }.toSet()
        return builtins + loadCustom()
            .filter { it.id !in builtinIds }
    }

    /** Stored custom routines only (no built-ins). */
    fun loadCustom(): List<SuperAssistantLogic.Routine> {
        val json = prefs.getString(KEY_CUSTOM_ROUTINES, null)
            ?: return emptyList()
        return SuperAssistantLogic.decodeRoutines(json)
            .filter { !it.builtin }
    }

    /** Finds a routine by id or name (case-insensitive). */
    fun find(idOrName: String): SuperAssistantLogic.Routine? {
        val needle = idOrName.trim().lowercase()
        if (needle.isEmpty()) return null
        return loadAll().firstOrNull { routine ->
            routine.id.lowercase() == needle ||
                routine.name.lowercase() == needle ||
                SuperAssistantLogic.routineIdForName(routine.name) == needle
        }
    }

    /**
     * Creates or replaces a custom routine (matched by id). Returns
     * false when [routine] is a built-in or the stored JSON would
     * exceed the 10 KB cap.
     */
    fun save(routine: SuperAssistantLogic.Routine): Boolean {
        if (routine.builtin) return false
        val updated = loadCustom()
            .filter { it.id != routine.id } + routine
        return persist(updated)
    }

    /** Replaces all custom routines; false when over the 10 KB cap. */
    fun saveAllCustom(
        routines: List<SuperAssistantLogic.Routine>
    ): Boolean = persist(routines.filter { !it.builtin })

    /**
     * Deletes a custom routine by id. Built-ins cannot be deleted.
     * Returns true when a routine was removed.
     */
    fun delete(id: String): Boolean {
        val current = loadCustom()
        val updated = current.filter { it.id != id }
        if (updated.size == current.size) return false
        return persist(updated)
    }

    private fun persist(
        routines: List<SuperAssistantLogic.Routine>
    ): Boolean {
        val json = SuperAssistantLogic.encodeRoutines(routines)
            ?: return false
        return prefs.edit()
            .putString(KEY_CUSTOM_ROUTINES, json)
            .commit()
    }

    companion object {
        private const val PREFS_NAME = "nova_routines"
        private const val KEY_CUSTOM_ROUTINES = "custom_routines_json"
    }
}
