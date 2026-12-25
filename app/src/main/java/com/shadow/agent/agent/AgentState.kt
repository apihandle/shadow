package com.shadow.agent.agent

import com.shadow.agent.safety.PlannedAction

/** Live state of the agent, observed by the UI and the voice service. */
sealed interface AgentState {

    data object Idle : AgentState

    data class Listening(val partialText: String) : AgentState

    data class Thinking(
        val stepIndex: Int,
        val goal: String
    ) : AgentState

    data class Acting(
        val stepIndex: Int,
        val actionDescription: String
    ) : AgentState

    data class AwaitingConfirmation(
        val action: PlannedAction,
        val reason: String
    ) : AgentState

    data class Completed(
        val summary: String,
        val stepsTaken: Int
    ) : AgentState

    data class Error(val message: String) : AgentState
}
