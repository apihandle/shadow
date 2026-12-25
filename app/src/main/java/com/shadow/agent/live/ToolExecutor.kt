package com.shadow.agent.live

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.shadow.agent.accessibility.ExecutionResult
import com.shadow.agent.accessibility.ScreenSnapshot
import com.shadow.agent.accessibility.ShadowAccessibilityService
import com.shadow.agent.accessibility.UiElement
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.SafetyGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Executes model tool calls on the device.
 *
 * Every call is mapped to a [PlannedAction] and evaluated by
 * [SafetyGate] against the live screen snapshot first:
 * BLOCKED never runs, CONFIRM_REQUIRED is returned to the model asking
 * for the user's confirmation (never auto-executed), and SAFE runs via
 * the accessibility service's ActionExecutor. With accessibility off,
 * the model gets a structured error and the UI shows a banner.
 */
class ToolExecutor(
    private val appContext: Context,
    private val safetyGate: SafetyGate,
    private val strictMode: () -> Boolean,
    private val onAccessibilityNeeded: () -> Unit,
    private val onConfirmationNeeded: (String) -> Unit
) {

    /** Recent real SafetyGate decisions, newest first (Settings log). */
    private val _safetyLog = MutableStateFlow<List<String>>(emptyList())
    val safetyLog: StateFlow<List<String>> = _safetyLog.asStateFlow()

    private fun logDecision(call: ToolCall, outcome: ToolOutcome) {
        val entry = "${call.name} -> ${outcome.decision}: ${outcome.result}"
        _safetyLog.update { (listOf(entry) + it).take(30) }
    }

    private fun logged(call: ToolCall, outcome: ToolOutcome): ToolOutcome {
        logDecision(call, outcome)
        return outcome
    }

    suspend fun execute(call: ToolCall): ToolOutcome =
        logged(call, executeInternal(call))

    private suspend fun executeInternal(call: ToolCall): ToolOutcome {
        val planned = LiveProtocol.plannedActionFor(call)
            ?: return LiveProtocol.decideTool(call, null, false)

        if (call.name == "open_settings") {
            return openSettings(call.args["setting"].orEmpty())
        }

        val service = ShadowAccessibilityService.instance
        if (service == null) {
            onAccessibilityNeeded()
            return LiveProtocol.decideTool(call, null, false)
        }

        val snapshot = service.captureSnapshot()
        val resolved = resolveTarget(planned, call, snapshot)
        if (resolved == null) {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "Could not find \"${call.args.values.firstOrNull().orEmpty()}\" " +
                    "on the current screen."
            )
        }
        val (action, target) = resolved
        val verdict = safetyGate.evaluate(
            action = action,
            target = target,
            packageName = snapshot.packageName,
            screenText = snapshot.compactPromptText,
            strictMode = strictMode()
        )
        val decision = LiveProtocol.decideTool(call, verdict, true)
        when (decision.decision) {
            ToolDecision.BLOCKED -> return decision
            ToolDecision.NEEDS_CONFIRMATION -> {
                onConfirmationNeeded(
                    "${action.describe(target?.text.orEmpty())} — ${verdict.reason}"
                )
                return decision
            }
            else -> Unit
        }

        return when (val result = service.actionExecutor.execute(
            action = action,
            snapshot = snapshot,
            strictMode = strictMode(),
            safetyPreApproved = true
        )) {
            ExecutionResult.Success -> ToolOutcome(
                ToolDecision.EXECUTE, "Done: ${describe(call)}"
            )
            is ExecutionResult.Blocked -> ToolOutcome(
                ToolDecision.BLOCKED, result.reason
            )
            is ExecutionResult.Rejected -> ToolOutcome(
                ToolDecision.NEEDS_CONFIRMATION, result.reason
            )
            is ExecutionResult.Failed -> ToolOutcome(
                ToolDecision.EXECUTE, "Failed: ${result.message}"
            )
        }
    }

    /** Resolves tap/type targets from the snapshot; null = not found. */
    private fun resolveTarget(
        planned: PlannedAction,
        call: ToolCall,
        snapshot: ScreenSnapshot
    ): Pair<PlannedAction, UiElement?>? = when (planned.type) {
        AgentActionType.TAP -> {
            val query = call.args["text_or_id"].orEmpty().trim()
            val byId = query.toIntOrNull()?.let { snapshot.elementById(it) }
            val element = byId ?: snapshot.elements.firstOrNull { element ->
                element.text.equals(query, ignoreCase = true) ||
                    element.contentDesc.equals(query, ignoreCase = true)
            } ?: snapshot.elements.firstOrNull { element ->
                element.text.contains(query, ignoreCase = true) ||
                    element.contentDesc.contains(query, ignoreCase = true)
            }
            element?.let { planned.copy(targetId = it.id) to it }
        }
        AgentActionType.TYPE -> {
            val editable = snapshot.elements.firstOrNull {
                it.isEditable && !it.isPassword
            } ?: snapshot.elements.firstOrNull { it.isEditable }
            editable?.let { planned.copy(targetId = it.id) to it }
        }
        else -> planned to null
    }

    private fun openSettings(section: String): ToolOutcome {
        val action = when (section.lowercase().trim()) {
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return runCatching {
            appContext.startActivity(
                Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            ToolOutcome(ToolDecision.EXECUTE, "Opened Settings ($section).")
        }.getOrElse {
            ToolOutcome(ToolDecision.EXECUTE, "Could not open Settings.")
        }
    }

    private fun describe(call: ToolCall): String = when (call.name) {
        "open_app" -> "opened ${call.args["app_name"].orEmpty()}"
        "go_home" -> "went to the home screen"
        "go_back" -> "went back"
        "scroll" -> "scrolled ${call.args["direction"].orEmpty()}"
        "tap_element" -> "tapped ${call.args["text_or_id"].orEmpty()}"
        "type_text" -> "typed the text"
        else -> call.name
    }
}
