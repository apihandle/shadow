package com.shadow.agent.agent

import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.SafetyVerdict

/** One executed (or refused) step of an agent goal. */
data class StepRecord(
    val stepIndex: Int,
    val timestamp: Long,
    val screenHash: String,
    val action: PlannedAction,
    val verdict: SafetyVerdict,
    val succeeded: Boolean,
    val note: String
) {
    fun summary(): String =
        "Step $stepIndex: ${action.type} " +
            "target=${action.targetId} text=\"${action.text}\" " +
            "-> ${if (succeeded) "ok" else "failed"} ($note)"
}

/**
 * Chronological record of one goal's steps, with the loop guard the
 * orchestrator relies on: three consecutive steps on the exact same
 * screen hash means the agent is stuck.
 */
class StepHistory {

    private val records = ArrayList<StepRecord>()

    val size: Int
        get() = records.size

    fun add(record: StepRecord) {
        records.add(record)
    }

    fun clear() {
        records.clear()
    }

    fun all(): List<StepRecord> = records.toList()

    /** Summaries of the most recent steps, oldest first, for the prompt. */
    fun recentSummaries(count: Int = 3): List<String> =
        records.takeLast(count).map { it.summary() }

    /**
     * True when the last three consecutive records share the exact same
     * screen hash: the agent acted three times and the screen never
     * changed.
     */
    fun isStuckInLoop(): Boolean {
        if (records.size < LOOP_WINDOW) return false
        val lastThree = records.takeLast(LOOP_WINDOW)
        val hash = lastThree.first().screenHash
        return hash.isNotBlank() && lastThree.all { it.screenHash == hash }
    }

    companion object {
        private const val LOOP_WINDOW = 3
    }
}
