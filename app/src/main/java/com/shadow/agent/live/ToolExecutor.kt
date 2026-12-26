package com.shadow.agent.live

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.shadow.agent.accessibility.ExecutionResult
import com.shadow.agent.accessibility.ScreenSnapshot
import com.shadow.agent.accessibility.ShadowAccessibilityService
import com.shadow.agent.accessibility.ScreenLogic
import com.shadow.agent.accessibility.ScrollLogic
import android.app.SearchManager
import android.net.Uri
import com.shadow.agent.accessibility.UiElement
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.study.StudyProfileStore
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

    /** Nova Study Mode profile store (save_study_profile tool). */
    private val studyProfileStore: StudyProfileStore by lazy {
        StudyProfileStore(appContext)
    }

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
        if (call.name == "web_search") {
            return webSearch(call.args["query"].orEmpty())
        }
        // Local-only save: runs before the accessibility check so
        // Study Mode works voice-only with the service off.
        if (call.name == "save_study_profile") {
            return saveStudyProfile(call)
        }

        val service = ShadowAccessibilityService.instance
        if (service == null) {
            onAccessibilityNeeded()
            return LiveProtocol.decideTool(call, null, false)
        }

        if (call.name == "get_screen_elements") {
            val snap = service.captureSnapshot()
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "Screen elements: " + ScreenLogic.snapshotJson(
                    snap.packageName,
                    snap.elements.map { it.toRawNode() }
                )
            )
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

        if (call.name == "scroll") {
            val outcome = service.actionExecutor.scrollReliable(
                direction = call.args["direction"].orEmpty(),
                amount = ScrollLogic.parseAmount(call.args["amount"])
            )
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "Done: scrolled ${call.args["direction"].orEmpty()} " +
                    "via ${outcome.method}, contentChanged=" +
                    "${outcome.contentChanged}" +
                    if (!outcome.contentChanged) {
                        " (page end reached or nothing to scroll)"
                    } else {
                        ""
                    } + screenSuffix(service)
            )
        }
        if (call.name == "scroll_and_find") {
            val query = call.args["query"].orEmpty()
            val tapWanted = ScrollLogic.boolArg(call.args["tap"])
            val (found, tapped, scrolls) =
                service.actionExecutor.scrollAndFind(
                    query = query,
                    direction = call.args["direction"] ?: "down",
                    maxScrolls = ScrollLogic.clampMaxScrolls(
                        call.args["maxScrolls"]
                    ),
                    tap = tapWanted
                )
            return ToolOutcome(
                ToolDecision.EXECUTE,
                when {
                    found && tapWanted ->
                        "Done: found \"$query\" after $scrolls " +
                            "scroll(s), tapped=$tapped"
                    found ->
                        "Done: found \"$query\" after $scrolls scroll(s)"
                    else ->
                        "Not found: \"$query\" after $scrolls " +
                            "scroll(s) (end of page or max reached)"
                } + screenSuffix(service)
            )
        }

        // Autonomous paths with reliable tap/type/submit pipelines.
        val special: Boolean? = when (call.name) {
            "tap_element" -> target?.let {
                service.actionExecutor.tapElement(
                    it, snapshot.elements.map { e -> e.toRawNode() }
                )
            }
            "type_text" -> service.actionExecutor.typeTextAdvanced(
                text = call.args["text"].orEmpty(),
                targetHint = call.args["target"],
                submit = LiveProtocol.submitArg(call)
            )
            "press_enter" -> service.actionExecutor.pressEnter()
            else -> null
        }
        if (special != null) {
            return if (special) {
                ToolOutcome(
                    ToolDecision.EXECUTE,
                    "Done: ${describe(call)}" + screenSuffix(service)
                )
            } else {
                ToolOutcome(
                    ToolDecision.EXECUTE,
                    "Failed: ${describe(call)}" + screenSuffix(service)
                )
            }
        }

        return when (val result = service.actionExecutor.execute(
            action = action,
            snapshot = snapshot,
            strictMode = strictMode(),
            safetyPreApproved = true
        )) {
            ExecutionResult.Success -> ToolOutcome(
                ToolDecision.EXECUTE,
                "Done: ${describe(call)}" +
                    if (call.name in SNAPSHOT_TOOLS) {
                        screenSuffix(service)
                    } else {
                        ""
                    }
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
            if (call.name == "press_enter") {
                planned to snapshot.elements.firstOrNull {
                    it.isEditable && it.isFocused
                }
            } else {
                val query = call.args["text_or_id"].orEmpty().trim()
                val raw = snapshot.elements.map { it.toRawNode() }
                val match = ScreenLogic.matchTapTarget(raw, query)
                val element = match?.let { snapshot.elementById(it.id) }
                element?.let { planned.copy(targetId = it.id) to it }
            }
        }
        AgentActionType.TYPE -> {
            val raw = snapshot.elements.map { it.toRawNode() }
            val match = ScreenLogic.matchEditable(
                raw, call.args["target"]
            )
            val editable = match?.let { snapshot.elementById(it.id) }
            editable?.let { planned.copy(targetId = it.id) to it }
        }
        else -> planned to null
    }

    /**
     * save_study_profile: persists the profile via StudyProfileStore
     * and returns a saved summary the model can confirm to the user.
     * Incomplete profiles say what is still missing so the model
     * asks for it instead of starting the lesson.
     */
    private fun saveStudyProfile(call: ToolCall): ToolOutcome {
        val saved = studyProfileStore.save(
            StudyProfile.fromToolArgs(call.args)
        )
        return ToolOutcome(
            ToolDecision.EXECUTE,
            if (saved.isComplete) {
                "Saved study profile: ${saved.summary()}. " +
                    "Confirm briefly, then continue teaching."
            } else {
                "Saved partial study profile: ${saved.summary()}. " +
                    "Still missing: " +
                    missingProfileFields(saved) +
                    ". Ask the user for that, then call " +
                    "save_study_profile again with all values."
            }
        )
    }

    private fun missingProfileFields(profile: StudyProfile): String {
        val missing = mutableListOf<String>()
        if (profile.classOrLevel.isBlank()) {
            missing += "class/course/exam"
        }
        if (profile.subjects.isEmpty() &&
            profile.currentTopic.isBlank()
        ) {
            missing += "subject/topic"
        }
        if (profile.language.isBlank()) {
            missing += "language (Hindi, Hinglish, or English)"
        }
        return missing.joinToString(", ")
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

    /** Compact post-action screen snapshot for the model. */
    private suspend fun screenSuffix(
        service: ShadowAccessibilityService
    ): String {
        // Adaptive settle (v1.3.2): snapshot only after the screen
        // stabilizes; one structured retry on transient failure.
        val snap = runCatching { service.actionExecutor.waitForSettle() }
            .getOrElse {
                runCatching { service.actionExecutor.waitForSettle() }
                    .getOrNull()
            } ?: return ""
        return " | Screen now: " + ScreenLogic.snapshotJson(
            snap.packageName, snap.elements.map { it.toRawNode() }
        )
    }

    /** Global web search: ACTION_WEB_SEARCH, browser URL fallback. */
    private fun webSearch(query: String): ToolOutcome {
        val q = query.trim()
        if (q.isEmpty()) {
            return ToolOutcome(
                ToolDecision.EXECUTE, "web_search needs a query."
            )
        }
        val webIntent = Intent(Intent.ACTION_WEB_SEARCH)
            .putExtra(SearchManager.QUERY, q)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = runCatching {
            appContext.startActivity(webIntent); true
        }.getOrDefault(false)
        if (opened) {
            return ToolOutcome(
                ToolDecision.EXECUTE, "Done: web search for \"$q\""
            )
        }
        val url = "https://www.google.com/search?q=" + Uri.encode(q)
        return runCatching {
            appContext.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            ToolOutcome(
                ToolDecision.EXECUTE,
                "Done: opened browser search for \"$q\""
            )
        }.getOrElse {
            ToolOutcome(
                ToolDecision.EXECUTE, "Could not open web search."
            )
        }
    }

    private fun describe(call: ToolCall): String = when (call.name) {
        "open_app" -> "opened ${call.args["app_name"].orEmpty()}"
        "go_home" -> "went to the home screen"
        "go_back" -> "went back"
        "scroll" -> "scrolled ${call.args["direction"].orEmpty()}"
        "tap_element" -> "tapped ${call.args["text_or_id"].orEmpty()}"
        "type_text" -> if (LiveProtocol.submitArg(call)) {
            "typed and submitted: ${call.args["text"].orEmpty()}"
        } else {
            "typed the text"
        }
        "press_enter" -> "pressed Enter/Search"
        "scroll_and_find" ->
            "searched screen for ${call.args["query"].orEmpty()}"
        "web_search" -> "web searched ${call.args["query"].orEmpty()}"
        "get_screen_elements" -> "inspected the screen"
        "save_study_profile" -> "saved the study profile"
        else -> call.name
    }
}


private val SNAPSHOT_TOOLS = setOf("open_app", "scroll", "go_home", "go_back")
