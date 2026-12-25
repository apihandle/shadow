package com.shadow.agent.safety

import kotlinx.serialization.Serializable

/** Deterministic safety classification for one planned agent action. */
enum class RiskLevel {
    SAFE,
    CONFIRM_REQUIRED,
    BLOCKED
}

/** The SafetyGate decision for an action, with a user-readable reason. */
data class SafetyVerdict(
    val level: RiskLevel,
    val reason: String
)

/** Every action the agent can plan, matching the GBNF action grammar. */
@Serializable
enum class AgentActionType {
    TAP,
    LONG_PRESS,
    TYPE,
    SWIPE,
    SCROLL,
    OPEN_APP,
    BACK,
    HOME,
    WAIT,
    DONE
}

@Serializable
enum class ScrollDirection {
    UP,
    DOWN,
    LEFT,
    RIGHT,
    NONE
}

/** One planned step, as produced by the agent brain and checked by SafetyGate. */
data class PlannedAction(
    val type: AgentActionType,
    val targetId: Int = 0,
    val text: String = "",
    val direction: ScrollDirection = ScrollDirection.NONE,
    val thought: String = ""
) {
    /** Short human description shown on the confirmation card. */
    fun describe(targetLabel: String): String = when (type) {
        AgentActionType.TAP -> "Tap \"$targetLabel\""
        AgentActionType.LONG_PRESS -> "Long-press \"$targetLabel\""
        AgentActionType.TYPE -> "Type \"$text\" into \"$targetLabel\""
        AgentActionType.SWIPE -> "Swipe ${direction.name.lowercase()}"
        AgentActionType.SCROLL -> "Scroll ${direction.name.lowercase()}"
        AgentActionType.OPEN_APP -> "Open $text"
        AgentActionType.BACK -> "Go back"
        AgentActionType.HOME -> "Go to the home screen"
        AgentActionType.WAIT -> "Wait"
        AgentActionType.DONE -> "Finish"
    }
}
