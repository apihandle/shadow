package com.shadow.agent.llm

import com.shadow.agent.accessibility.ScreenSnapshot
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.ScrollDirection
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One action object exactly as the GBNF grammar forces the model to emit
 * it. Field names match the grammar, including snake_case `target_id`.
 */
@Serializable
data class AgentAction(
    val thought: String,
    val action: AgentActionType,
    val target_id: Int = 0,
    val text: String = "",
    val direction: ScrollDirection = ScrollDirection.NONE
) {
    fun toPlannedAction(): PlannedAction = PlannedAction(
        type = action,
        targetId = target_id,
        text = text,
        direction = direction,
        thought = thought
    )
}

/**
 * Strict parser for model output. The grammar already guarantees the JSON
 * shape, so this layer validates meaning: targeted actions must point at
 * an element that exists in the current snapshot, OPEN_APP must name an
 * app, and scrolls must carry a direction. Invalid output is a failure
 * the orchestrator can repair-retry, never something executed blindly.
 */
class ActionParser {

    private val json = Json {
        ignoreUnknownKeys = false
        isLenient = false
    }

    fun parse(rawOutput: String, snapshot: ScreenSnapshot): Result<AgentAction> {
        val jsonText = extractJsonObject(rawOutput)
            ?: return Result.failure(
                IllegalArgumentException("Model output contains no JSON object")
            )
        val action = try {
            json.decodeFromString<AgentAction>(jsonText)
        } catch (error: Exception) {
            return Result.failure(
                IllegalArgumentException(
                    "Model output is not valid action JSON: ${error.message}"
                )
            )
        }
        return validate(action, snapshot)
    }

    private fun validate(
        action: AgentAction,
        snapshot: ScreenSnapshot
    ): Result<AgentAction> {
        when (action.action) {
            AgentActionType.TAP,
            AgentActionType.LONG_PRESS,
            AgentActionType.TYPE -> {
                if (snapshot.elementById(action.target_id) == null) {
                    return Result.failure(
                        IllegalArgumentException(
                            "target_id ${action.target_id} does not exist " +
                                "on the current screen"
                        )
                    )
                }
            }
            AgentActionType.OPEN_APP -> {
                if (action.text.isBlank()) {
                    return Result.failure(
                        IllegalArgumentException("OPEN_APP requires an app name")
                    )
                }
            }
            AgentActionType.SWIPE,
            AgentActionType.SCROLL -> {
                if (action.direction == ScrollDirection.NONE) {
                    return Result.failure(
                        IllegalArgumentException(
                            "${action.action} requires a direction"
                        )
                    )
                }
            }
            AgentActionType.BACK,
            AgentActionType.HOME,
            AgentActionType.WAIT,
            AgentActionType.DONE -> Unit
        }
        if (action.action == AgentActionType.TYPE && action.text.isEmpty()) {
            return Result.failure(
                IllegalArgumentException("TYPE requires text to type")
            )
        }
        return Result.success(action)
    }

    /** Locates the outermost `{...}` if stray whitespace surrounds it. */
    private fun extractJsonObject(rawOutput: String): String? {
        val start = rawOutput.indexOf('{')
        val end = rawOutput.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return rawOutput.substring(start, end + 1).trim()
    }
}
