package com.shadow.agent.live

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import com.shadow.agent.accessibility.ExecutionResult
import com.shadow.agent.accessibility.ScreenSnapshot
import com.shadow.agent.accessibility.ShadowAccessibilityService
import com.shadow.agent.accessibility.AgentLogic
import com.shadow.agent.accessibility.AppLauncherResolver
import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.accessibility.ScreenLogic
import com.shadow.agent.accessibility.ScrollLogic
import com.shadow.agent.accessibility.StepBudget
import com.shadow.agent.accessibility.StuckLoopDetector
import android.app.SearchManager
import android.net.Uri
import com.shadow.agent.accessibility.UiElement
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.study.StudyProfileStore
import kotlinx.coroutines.delay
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
    private val onConfirmationNeeded: (String) -> Unit,
    /** Streams a see_screen JPEG into the Live session. */
    private val onScreenImage: (ByteArray) -> Unit = {}
) {

    /** Last snapshot sent to the model (delta snapshots). */
    @Volatile
    private var lastSentPackage: String = ""
    @Volatile
    private var lastSentElements: List<com.shadow.agent.accessibility.RawNode> =
        emptyList()

    /** Package Nova expects to be in (ad-jump recovery). */
    @Volatile
    private var expectedPackage: String? = null

    /** v1.5.0 guards: 12-step budget + stuck-loop detector. */
    private val stepBudget = StepBudget()
    private val stuckDetector = StuckLoopDetector()

    @Volatile
    private var emergencyStoppedAtMs = 0L

    /**
     * Emergency stop (double Volume-Down / voice barge-in): the
     * next tool call is refused and guards reset. In-flight work
     * is cancelled by the Live client cancelling its tool jobs.
     */
    fun emergencyStop() {
        emergencyStoppedAtMs = System.currentTimeMillis()
        stepBudget.reset()
        stuckDetector.reset()
    }

    /** Fresh user request: reset budget/loop guards. */
    fun resetGuards() {
        emergencyStoppedAtMs = 0L
        stepBudget.reset()
        stuckDetector.reset()
    }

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

    suspend fun execute(call: ToolCall): ToolOutcome {
        // Refuse tool calls still queued from the stopped turn
        // (5 s window); a later fresh request runs normally.
        if (emergencyStoppedAtMs != 0L &&
            System.currentTimeMillis() - emergencyStoppedAtMs < 5_000L
        ) {
            emergencyStoppedAtMs = 0L
            return logged(
                call,
                ToolOutcome(
                    ToolDecision.EXECUTE,
                    "Stopped by the user (emergency stop). " +
                        "Do not continue the previous task."
                )
            )
        }
        val guarded = call.name !in UNGUARDED_TOOLS
        if (guarded &&
            !stepBudget.tryStep(System.currentTimeMillis())
        ) {
            return logged(
                call,
                ToolOutcome(
                    ToolDecision.EXECUTE,
                    "Step budget reached (max " +
                        "${AgentLogic.MAX_STEPS_PER_REQUEST} tool " +
                        "steps for this request). Stop here, tell " +
                        "the user what was done and what remains, " +
                        "and wait for their next instruction."
                )
            )
        }
        val outcome = executeInternal(call)
        val withHint = if (guarded && call.name in SCREEN_TOOLS) {
            val service = ShadowAccessibilityService.instance
            val hash = service?.captureSnapshot()?.let { snap ->
                ScrollLogic.contentHash(
                    snap.packageName,
                    snap.elements.map { it.toRawNode() }
                )
            }
            if (hash != null && stuckDetector.record(hash)) {
                outcome.copy(
                    result = outcome.result +
                        StuckLoopDetector.STUCK_HINT
                )
            } else {
                outcome
            }
        } else {
            outcome
        }
        return logged(call, withHint)
    }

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
        // Native shortcuts: no accessibility needed for flashlight,
        // volume, alarm, timer, URL (global actions check inside).
        // Still SafetyGate-validated before anything runs.
        if (call.name in NATIVE_TOOLS) {
            val service0 = ShadowAccessibilityService.instance
            val snap0 = service0?.captureSnapshot()
            val verdict0 = safetyGate.evaluate(
                action = planned,
                target = null,
                packageName = snap0?.packageName.orEmpty(),
                screenText = snap0?.compactPromptText.orEmpty(),
                strictMode = strictMode()
            )
            val decision0 = LiveProtocol.decideTool(
                call, verdict0, accessibilityAvailable = true
            )
            if (decision0.decision == ToolDecision.BLOCKED ||
                decision0.decision ==
                ToolDecision.NEEDS_CONFIRMATION
            ) {
                if (decision0.decision ==
                    ToolDecision.NEEDS_CONFIRMATION
                ) {
                    onConfirmationNeeded(verdict0.reason)
                }
                return decision0
            }
        }
        when (call.name) {
            "system_action" -> return systemAction(call)
            "set_alarm" -> return setAlarm(call)
            "set_timer" -> return setTimer(call)
            "open_url" -> return openUrl(call)
            "youtube_search" -> return youtubeSearch(call)
            "maps_navigate" -> return mapsNavigate(call)
            "prepare_call" -> return prepareDraft(call)
            "prepare_sms" -> return prepareDraft(call)
            "prepare_whatsapp" -> return prepareDraft(call)
            "open_system_panel" -> return openSystemPanel(call)
            "toggle_mobile_data" -> return toggleConnectivity(
                call, kind = "mobile_data"
            )
            "toggle_hotspot" -> return toggleConnectivity(
                call, kind = "hotspot"
            )
        }

        val service = ShadowAccessibilityService.instance
        if (service == null) {
            onAccessibilityNeeded()
            return LiveProtocol.decideTool(call, null, false)
        }

        if (call.name == "get_screen_elements") {
            val snap = service.captureSnapshot()
            service.rememberSnapshot(snap)
            expectedPackage = snap.packageName
            val rawNodes = snap.elements.map { it.toRawNode() }
            val body = if (snap.packageName == lastSentPackage &&
                lastSentElements.isNotEmpty()
            ) {
                ReliabilityLogic.deltaJson(
                    snap.packageName, lastSentElements, rawNodes,
                    snap.keyboardOpen, snap.keyboardTopNorm
                )
            } else {
                ScreenLogic.snapshotJson(
                    snap.packageName, rawNodes,
                    snap.keyboardOpen, snap.keyboardTopNorm,
                    snap.isDismissiblePopup
                )
            }
            lastSentPackage = snap.packageName
            lastSentElements = rawNodes
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "Screen elements (tap by index; " +
                    "occludedByKeyboard elements are behind the " +
                    "keyboard, never tap them): " + body
            )
        }
        if (call.name == "see_screen") {
            return seeScreen(service)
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

        if (call.name == "open_app") {
            return openApp(call, service)
        }
        if (call.name == "tap_coordinates") {
            val x = AgentLogic.parseNorm(call.args["x_norm"])
            val y = AgentLogic.parseNorm(call.args["y_norm"])
            if (x == null || y == null) {
                return ToolOutcome(
                    ToolDecision.EXECUTE,
                    "tap_coordinates needs x_norm and y_norm " +
                        "in 0..1000."
                )
            }
            val done = service.actionExecutor.tapCoordinates(x, y)
            return ToolOutcome(
                ToolDecision.EXECUTE,
                (if (done) "Done: tapped ($x, $y)"
                else "Failed: tap ($x, $y)") + screenSuffix(service)
            )
        }
        if (call.name == "swipe_gesture") {
            val x1 = AgentLogic.parseNorm(call.args["x1"])
            val y1 = AgentLogic.parseNorm(call.args["y1"])
            val x2 = AgentLogic.parseNorm(call.args["x2"])
            val y2 = AgentLogic.parseNorm(call.args["y2"])
            if (x1 == null || y1 == null || x2 == null || y2 == null) {
                return ToolOutcome(
                    ToolDecision.EXECUTE,
                    "swipe_gesture needs x1,y1,x2,y2 in 0..1000."
                )
            }
            val duration = call.args["durationMs"]
                ?.toDoubleOrNull()?.toLong() ?: 350L
            val done = service.actionExecutor.swipeGesture(
                x1, y1, x2, y2, duration
            )
            return ToolOutcome(
                ToolDecision.EXECUTE,
                (if (done) "Done: swiped" else "Failed: swipe") +
                    screenSuffix(service)
            )
        }

        // Autonomous paths with reliable tap/type/submit pipelines.
        when (call.name) {
            "tap_element", "long_press" -> {
                val result = service.actionExecutor.tapIndexed(
                    index = AgentLogic.parseIndex(call.args["index"]),
                    query = call.args["text_or_id"]
                        ?: call.args["query"],
                    longPress = call.name == "long_press"
                )
                return ToolOutcome(
                    ToolDecision.EXECUTE,
                    when {
                        result.succeeded ->
                            "Done: ${describe(call)} " +
                                "(verified: ${result.status})"
                        result.status ==
                            ReliabilityLogic.NO_EFFECT ->
                            result.detail
                        else ->
                            "Failed: ${describe(call)} " +
                                "status=${result.status} " +
                                result.detail
                    } + screenSuffix(service)
                )
            }
            "type_text" -> {
                val sendIntent = ScrollLogic.boolArg(
                    call.args["send"]
                )
                val result = service.actionExecutor
                    .typeTextAdvanced(
                        text = call.args["text"].orEmpty(),
                        targetHint = call.args["target"],
                        submit = LiveProtocol.submitArg(call),
                        index = AgentLogic.parseIndex(
                            call.args["index"]
                        ),
                        sendIntent = sendIntent
                    )
                return ToolOutcome(
                    ToolDecision.EXECUTE,
                    when {
                        result.typed && result.submitted ->
                            "Done: ${describe(call)} " +
                                "(${result.detail})"
                        result.typed ->
                            "Typed, but not submitted/sent: " +
                                result.detail
                        else -> "Failed: ${describe(call)} " +
                            result.detail
                    } + screenSuffix(service)
                )
            }
            "press_enter" -> {
                val done = service.actionExecutor.pressEnterOrSend(
                    sendIntent = ScrollLogic.boolArg(
                        call.args["send"]
                    )
                )
                return ToolOutcome(
                    ToolDecision.EXECUTE,
                    (if (done) {
                        "Done: ${describe(call)}"
                    } else {
                        "Failed: ${describe(call)}. If a Send/Post " +
                            "icon is visible, see_screen() then " +
                            "tap_coordinates on it. Do not claim " +
                            "it was sent."
                    }) + screenSuffix(service)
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
        AgentActionType.TAP, AgentActionType.LONG_PRESS -> {
            when (call.name) {
                "press_enter" -> planned to
                    snapshot.elements.firstOrNull {
                        it.isEditable && it.isFocused
                    }
                "tap_coordinates" -> planned to null
                else -> {
                    val service = ShadowAccessibilityService.instance
                    val raw = snapshot.elements.map { it.toRawNode() }
                    val indexed = service?.let {
                        AgentLogic.resolveIndexedOrQuery(
                            it.indexedCache, raw,
                            AgentLogic.parseIndex(call.args["index"]),
                            call.args["text_or_id"]
                                ?: call.args["query"]
                        )
                    }
                    // SafetyGate needs the real element when it is
                    // on the fresh screen (password check etc.).
                    val element = indexed?.let {
                        snapshot.elementById(it.index)
                    }
                    if (indexed == null) {
                        null
                    } else {
                        planned.copy(
                            targetId = indexed.index
                        ) to element
                    }
                }
            }
        }
        AgentActionType.TYPE -> {
            val raw = snapshot.elements.map { it.toRawNode() }
            val index = AgentLogic.parseIndex(call.args["index"])
            val indexedEditable = index?.let { idx ->
                snapshot.elementById(idx)?.takeIf { it.isEditable }
            }
            val match = ScreenLogic.matchEditable(
                raw, call.args["target"]
            )
            val cachedEditable = index?.let { idx ->
                ShadowAccessibilityService.instance?.indexedCache
                    ?.resolve(idx)?.takeIf { it.isEditable }
            }?.let { cached ->
                UiElement(
                    id = cached.index, className = "EditText",
                    text = "", contentDesc = cached.label,
                    bounds = android.graphics.Rect(
                        cached.boundsLeft, cached.boundsTop,
                        cached.boundsRight, cached.boundsBottom
                    ),
                    centerX = cached.centerX,
                    centerY = cached.centerY,
                    isClickable = cached.isClickable,
                    isEditable = true, isScrollable = false,
                    isCheckable = false,
                    isPassword = cached.isPassword
                )
            }
            val editable = indexedEditable ?: cachedEditable
                ?: match?.let { snapshot.elementById(it.id) }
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

    /**
     * Compact post-action snapshot: delta-only when the package is
     * unchanged (token saving), full otherwise. Unexpected ad
     * jumps get one go_back() recovery.
     */
    private suspend fun screenSuffix(
        service: ShadowAccessibilityService
    ): String {
        val snap = runCatching { service.actionExecutor.waitForSettle() }
            .getOrElse {
                runCatching { service.actionExecutor.waitForSettle() }
                    .getOrNull()
            } ?: return ""
        var current = snap
        var recoveryNote = ""
        val rawNow = current.elements.map { it.toRawNode() }
        if (ReliabilityLogic.isAdJump(
                expectedPackage, current.packageName, rawNow
            )
        ) {
            val backed = service.performGlobalAction(
                android.accessibilityservice.AccessibilityService
                    .GLOBAL_ACTION_BACK
            )
            if (backed) {
                delay(600L)
                current = runCatching {
                    service.actionExecutor.waitForSettle()
                }.getOrDefault(current)
                recoveryNote = " | Recovered from an unexpected " +
                    "ad jump with go_back()."
            }
        }
        if (current.packageName.isNotBlank() &&
            !ReliabilityLogic.isAdJump(
                expectedPackage, current.packageName,
                current.elements.map { it.toRawNode() }
            )
        ) {
            expectedPackage = current.packageName
        }
        service.rememberSnapshot(current)
        val rawNodes = current.elements.map { it.toRawNode() }
        val body = if (current.packageName == lastSentPackage &&
            lastSentElements.isNotEmpty()
        ) {
            ReliabilityLogic.deltaJson(
                current.packageName, lastSentElements, rawNodes,
                current.keyboardOpen, current.keyboardTopNorm
            )
        } else {
            ScreenLogic.snapshotJson(
                current.packageName, rawNodes,
                current.keyboardOpen, current.keyboardTopNorm,
                current.isDismissiblePopup
            )
        }
        lastSentPackage = current.packageName
        lastSentElements = rawNodes
        return recoveryNote + " | Screen now (tap by index): " + body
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


    /** see_screen: privacy guard, screenshot, stream to Live. */
    private suspend fun seeScreen(
        service: ShadowAccessibilityService
    ): ToolOutcome {
        if (Build.VERSION.SDK_INT < 30) {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "see_screen needs Android 11 or newer; this phone " +
                    "is older. Use get_screen_elements instead."
            )
        }
        val snap = service.captureSnapshot()
        val raw = snap.elements.map { it.toRawNode() }
        val gateVerdict = safetyGate.evaluate(
            action = PlannedAction(
                AgentActionType.WAIT, text = "see screen"
            ),
            target = snap.elements.firstOrNull {
                it.isEditable && it.isFocused
            },
            packageName = snap.packageName,
            screenText = snap.compactPromptText,
            strictMode = strictMode()
        )
        if (gateVerdict.level == RiskLevel.BLOCKED ||
            AgentLogic.screenshotBlocked(snap.packageName, raw)
        ) {
            return ToolOutcome(
                ToolDecision.BLOCKED,
                AgentLogic.SCREENSHOT_BLOCKED_MESSAGE +
                    ": password/OTP field or banking/UPI/payment " +
                    "app is on screen. Do not retry see_screen here."
            )
        }
        val jpeg = service.takeScreenshotJpeg()
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "Screenshot failed. Use get_screen_elements, or " +
                    "scroll and try see_screen again."
            )
        onScreenImage(jpeg)
        return ToolOutcome(
            ToolDecision.EXECUTE,
            "Screenshot sent (${jpeg.size} bytes JPEG). Read it " +
                "visually, then act with tap_element index if an " +
                "element matches, else tap_coordinates (0..1000)."
        )
    }

    /** Fuzzy open_app with candidate names on close ties. */
    private suspend fun openApp(
        call: ToolCall,
        service: ShadowAccessibilityService
    ): ToolOutcome {
        val name = call.args["app_name"].orEmpty()
        val resolver = AppLauncherResolver(appContext)
        val candidates = resolver.candidates(name)
        return when {
            candidates.isEmpty() -> ToolOutcome(
                ToolDecision.EXECUTE,
                "No installed app matches \"$name\". " +
                    "Ask the user for the exact app name."
            )
            candidates.size > 1 -> ToolOutcome(
                ToolDecision.EXECUTE,
                "Multiple close matches for \"$name\": " +
                    candidates.joinToString(", ") { it.label } +
                    ". Pick the right one with open_app again " +
                    "using its exact name, or ask the user."
            )
            resolver.launch(candidates.first()) -> ToolOutcome(
                ToolDecision.EXECUTE,
                "Done: opened ${candidates.first().label}" +
                    screenSuffix(service)
            )
            else -> ToolOutcome(
                ToolDecision.EXECUTE,
                "Failed: could not open ${candidates.first().label}"
            )
        }
    }

    /** Native system shortcuts (flashlight/volume/global). */
    private fun systemAction(call: ToolCall): ToolOutcome {
        val action = AgentLogic.parseSystemAction(call.args["action"])
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "Unknown system_action. Use: " +
                    AgentLogic.SYSTEM_ACTIONS.joinToString(", ")
            )
        val done = when (action) {
            "flashlight_on", "flashlight_off" -> setTorch(
                action == "flashlight_on"
            )
            "volume_up", "volume_down", "mute" -> adjustVolume(action)
            else -> ShadowAccessibilityService.instance
                ?.actionExecutor?.globalSystemAction(action)
                ?: run {
                    onAccessibilityNeeded()
                    false
                }
        }
        return ToolOutcome(
            ToolDecision.EXECUTE,
            if (done) {
                "Done: $action"
            } else if (action == "lock_screen" &&
                Build.VERSION.SDK_INT < 28
            ) {
                "lock_screen needs Android 9 or newer."
            } else {
                "Failed: $action (accessibility may be off, or " +
                    "the device refused)"
            }
        )
    }

    private fun setTorch(on: Boolean): Boolean = runCatching {
        val manager = appContext.getSystemService(
            Context.CAMERA_SERVICE
        ) as CameraManager
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(
                android.hardware.camera2.CameraCharacteristics
                    .FLASH_INFO_AVAILABLE
            ) == true
        } ?: return false
        manager.setTorchMode(cameraId, on)
        true
    }.getOrDefault(false)

    private fun adjustVolume(action: String): Boolean = runCatching {
        val audio = appContext.getSystemService(
            Context.AUDIO_SERVICE
        ) as AudioManager
        when (action) {
            "volume_up" -> audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_RAISE,
                AudioManager.FLAG_SHOW_UI
            )
            "volume_down" -> audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI
            )
            else -> audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_MUTE,
                AudioManager.FLAG_SHOW_UI
            )
        }
        true
    }.getOrDefault(false)

    private fun setAlarm(call: ToolCall): ToolOutcome {
        val time = AgentLogic.validAlarm(
            call.args["hour"], call.args["minute"]
        ) ?: return ToolOutcome(
            ToolDecision.EXECUTE,
            "set_alarm needs hour 0..23 and minute 0..59."
        )
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, time.first)
            .putExtra(AlarmClock.EXTRA_MINUTES, time.second)
            .putExtra(
                AlarmClock.EXTRA_MESSAGE,
                call.args["label"].orEmpty()
            )
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            appContext.startActivity(intent)
            ToolOutcome(
                ToolDecision.EXECUTE,
                "Done: alarm set for " +
                    "%02d:%02d".format(time.first, time.second) +
                    " (clock app opened to confirm)"
            )
        }.getOrElse {
            ToolOutcome(
                ToolDecision.EXECUTE, "No clock app found for alarm."
            )
        }
    }

    private fun setTimer(call: ToolCall): ToolOutcome {
        val seconds = AgentLogic.validTimerSeconds(
            call.args["seconds"]
        ) ?: return ToolOutcome(
            ToolDecision.EXECUTE,
            "set_timer needs seconds between 1 and 86400."
        )
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(
                AlarmClock.EXTRA_MESSAGE,
                call.args["label"].orEmpty()
            )
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            appContext.startActivity(intent)
            ToolOutcome(
                ToolDecision.EXECUTE,
                "Done: timer set for $seconds seconds " +
                    "(clock app opened to confirm)"
            )
        }.getOrElse {
            ToolOutcome(
                ToolDecision.EXECUTE, "No clock app found for timer."
            )
        }
    }

    private fun openUrl(call: ToolCall): ToolOutcome {
        val url = AgentLogic.validHttpUrl(call.args["url"])
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "open_url only opens verified http/https URLs."
            )
        return runCatching {
            appContext.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            ToolOutcome(ToolDecision.EXECUTE, "Done: opened $url")
        }.getOrElse {
            ToolOutcome(
                ToolDecision.EXECUTE, "Could not open $url"
            )
        }
    }

    /** Launches a pure IntentSpec; false when no handler. */
    private fun launchSpec(
        spec: ReliabilityLogic.IntentSpec
    ): Boolean = runCatching {
        val intent = Intent(spec.action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        spec.uri?.let { intent.data = Uri.parse(it) }
        spec.packageName?.let { intent.setPackage(it) }
        if (spec.componentPackage != null &&
            spec.componentClass != null
        ) {
            intent.component = ComponentName(
                spec.componentPackage, spec.componentClass
            )
        }
        spec.extras.forEach { (key, value) ->
            intent.putExtra(key, value)
        }
        appContext.startActivity(intent)
        true
    }.getOrDefault(false)

    private suspend fun youtubeSearch(call: ToolCall): ToolOutcome {
        val query = call.args["query"].orEmpty()
        val spec = ReliabilityLogic.youtubeSearch(query)
            ?: return ToolOutcome(
                ToolDecision.EXECUTE, "youtube_search needs a query."
            )
        expectedPackage = "com.google.android.youtube"
        val opened = launchSpec(spec) || launchSpec(
            spec.copy(packageName = null)
        )
        val service = ShadowAccessibilityService.instance
        return ToolOutcome(
            ToolDecision.EXECUTE,
            if (opened) {
                "Done: YouTube search for \"$query\"" +
                    (service?.let { screenSuffix(it) } ?: "")
            } else {
                "Failed: could not open YouTube search."
            }
        )
    }

    private suspend fun mapsNavigate(call: ToolCall): ToolOutcome {
        val destination = call.args["destination"].orEmpty()
        val spec = ReliabilityLogic.mapsNavigate(destination)
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "maps_navigate needs a destination."
            )
        expectedPackage = "com.google.android.apps.maps"
        val opened = launchSpec(spec) || launchSpec(
            ReliabilityLogic.mapsNavigateFallback(destination)
        )
        return ToolOutcome(
            ToolDecision.EXECUTE,
            if (opened) {
                "Done: navigation to \"$destination\" started " +
                    "in Maps (user may need to tap Start)."
            } else {
                "Failed: could not open Maps navigation."
            }
        )
    }

    /** Draft-only call/SMS/WhatsApp: never calls or sends. */
    private fun prepareDraft(call: ToolCall): ToolOutcome {
        val number = call.args["number"]
        val message = call.args["message"].orEmpty()
        val spec = when (call.name) {
            "prepare_call" -> ReliabilityLogic.prepareCall(number)
            "prepare_sms" ->
                ReliabilityLogic.prepareSms(number, message)
            else -> ReliabilityLogic.prepareWhatsapp(number, message)
        } ?: return ToolOutcome(
            ToolDecision.EXECUTE,
            "${call.name} needs a valid phone number."
        )
        val opened = launchSpec(spec) ||
            (spec.packageName != null &&
                launchSpec(spec.copy(packageName = null)))
        return ToolOutcome(
            ToolDecision.EXECUTE,
            if (opened) {
                "Done: draft prepared in the app. It has NOT " +
                    "been sent/called — the user taps " +
                    "send/call themselves."
            } else {
                "Failed: could not open the draft app."
            }
        )
    }

    private fun openSystemPanel(call: ToolCall): ToolOutcome {
        val panel = call.args["panel"].orEmpty()
        val spec = ReliabilityLogic.systemPanel(
            panel, Build.VERSION.SDK_INT
        ) ?: return ToolOutcome(
            ToolDecision.EXECUTE,
            "open_system_panel: use wifi, internet, volume, " +
                "bluetooth, or battery."
        )
        return ToolOutcome(
            ToolDecision.EXECUTE,
            if (launchSpec(spec)) {
                "Done: opened $panel panel."
            } else {
                "Failed: could not open $panel panel."
            }
        )
    }

    /**
     * Mobile data / hotspot (Android 10+ no silent toggle):
     * Quick Settings tile -> inspect isChecked/stateDescription ->
     * tap only when state != enable -> verify. Fallbacks:
     * Internet connectivity panel (API 29+), TetherSettings /
     * wireless settings with indexed switch tap + verify.
     * Never claims success without a verified state.
     */
    private suspend fun toggleConnectivity(
        call: ToolCall,
        kind: String
    ): ToolOutcome {
        val enable = ScrollLogic.boolArg(call.args["enable"])
        val label = if (kind == "hotspot") "Hotspot" else "Mobile data"
        val service = ShadowAccessibilityService.instance
        if (service == null) {
            onAccessibilityNeeded()
            val fallback = if (kind == "hotspot") {
                ReliabilityLogic.hotspotFallbacks()
                    .any { launchSpec(it) }
            } else {
                launchSpec(
                    ReliabilityLogic.mobileDataFallback(
                        Build.VERSION.SDK_INT
                    )
                )
            }
            return ToolOutcome(
                ToolDecision.EXECUTE,
                if (fallback) {
                    "Opened $label settings. Accessibility is " +
                        "off, so the user must tap the $label " +
                        "switch themselves."
                } else {
                    "Accessibility is off and $label settings " +
                        "could not be opened."
                }
            )
        }
        // 1) Quick Settings.
        service.actionExecutor.globalSystemAction("quick_settings")
        delay(700L)
        var snap = service.actionExecutor.waitForSettle()
        var raw = snap.elements.map { it.toRawNode() }
        var tile = ReliabilityLogic.findTile(raw, kind)
        when (ReliabilityLogic.toggleStep(tile, enable)) {
            "ALREADY" -> {
                closeQuickSettings(service)
                return ToolOutcome(
                    ToolDecision.EXECUTE,
                    "Done: $label is already " +
                        (if (enable) "ON" else "OFF") +
                        " (verified tile state)."
                )
            }
            "TAP", "TAP_UNKNOWN_STATE" -> {
                if (tile != null) {
                    tapTile(service, snap, tile)
                    delay(600L)
                    snap = service.actionExecutor.waitForSettle()
                    raw = snap.elements.map { it.toRawNode() }
                    // Internet tile may open a panel with the
                    // real Mobile data switch inside.
                    tile = ReliabilityLogic.findTile(raw, kind)
                    if (tile != null &&
                        ReliabilityLogic.tileState(tile) != enable &&
                        ReliabilityLogic.toggleStep(tile, enable) !=
                        "ALREADY"
                    ) {
                        tapTile(service, snap, tile)
                        delay(600L)
                        snap = service.actionExecutor.waitForSettle()
                        raw = snap.elements.map { it.toRawNode() }
                        tile = ReliabilityLogic.findTile(raw, kind)
                    }
                    if (tile != null &&
                        ReliabilityLogic.tileState(tile) == enable
                    ) {
                        closeQuickSettings(service)
                        return ToolOutcome(
                            ToolDecision.EXECUTE,
                            "Done: $label turned " +
                                (if (enable) "ON" else "OFF") +
                                " (verified tile state)."
                        )
                    }
                }
            }
        }
        // 2) Fallback settings/panel + indexed switch.
        val opened = if (kind == "hotspot") {
            ReliabilityLogic.hotspotFallbacks()
                .any { launchSpec(it) }
        } else {
            launchSpec(
                ReliabilityLogic.mobileDataFallback(
                    Build.VERSION.SDK_INT
                )
            )
        }
        if (!opened) {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "Failed: $label tile not found and settings " +
                    "fallback could not open. Do not claim " +
                    "$label changed."
            )
        }
        delay(900L)
        snap = service.actionExecutor.waitForSettle()
        raw = snap.elements.map { it.toRawNode() }
        tile = ReliabilityLogic.findTile(raw, kind)
        if (tile != null &&
            ReliabilityLogic.toggleStep(tile, enable) == "ALREADY"
        ) {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "Done: $label is already " +
                    (if (enable) "ON" else "OFF") +
                    " (verified switch state)."
            )
        }
        if (tile != null) {
            tapTile(service, snap, tile)
            delay(600L)
            snap = service.actionExecutor.waitForSettle()
            raw = snap.elements.map { it.toRawNode() }
            val after = ReliabilityLogic.findTile(raw, kind)
            if (after != null &&
                ReliabilityLogic.tileState(after) == enable
            ) {
                return ToolOutcome(
                    ToolDecision.EXECUTE,
                    "Done: $label turned " +
                        (if (enable) "ON" else "OFF") +
                        " (verified switch state)." +
                        screenSuffix(service)
                )
            }
        }
        return ToolOutcome(
            ToolDecision.EXECUTE,
            "Opened $label settings but could not verify the " +
                "switch state. Do NOT claim $label is " +
                (if (enable) "ON" else "OFF") +
                "; ask the user to check/tap the $label switch." +
                screenSuffix(service)
        )
    }

    private suspend fun tapTile(
        service: ShadowAccessibilityService,
        snap: ScreenSnapshot,
        tile: com.shadow.agent.accessibility.RawNode
    ) {
        val raw = snap.elements.map { it.toRawNode() }
        val element = snap.elementById(tile.id)
        if (element != null) {
            service.actionExecutor.tapElement(element, raw)
        }
    }

    private fun closeQuickSettings(
        service: ShadowAccessibilityService
    ) {
        service.performGlobalAction(
            android.accessibilityservice.AccessibilityService
                .GLOBAL_ACTION_BACK
        )
    }

    private fun describe(call: ToolCall): String = when (call.name) {
        "open_app" -> "opened ${call.args["app_name"].orEmpty()}"
        "go_home" -> "went to the home screen"
        "go_back" -> "went back"
        "scroll" -> "scrolled ${call.args["direction"].orEmpty()}"
        "tap_element" -> "tapped " + (
            call.args["text_or_id"] ?: call.args["query"]
                ?: ("[" + call.args["index"].orEmpty() + "]")
            )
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
        "see_screen" -> "looked at the screen"
        "tap_coordinates" -> "tapped coordinates"
        "long_press" -> "long-pressed the element"
        "swipe_gesture" -> "swiped"
        "system_action" -> "did ${call.args["action"].orEmpty()}"
        "set_alarm" -> "set the alarm"
        "set_timer" -> "set the timer"
        "open_url" -> "opened the URL"
        "toggle_mobile_data" -> "toggled mobile data"
        "toggle_hotspot" -> "toggled hotspot"
        "youtube_search" -> "searched YouTube"
        "maps_navigate" -> "started Maps navigation"
        "prepare_call" -> "prepared call draft"
        "prepare_sms" -> "prepared SMS draft"
        "prepare_whatsapp" -> "prepared WhatsApp draft"
        "open_system_panel" -> "opened system panel"
        else -> call.name
    }
}


private val SNAPSHOT_TOOLS = setOf("open_app", "scroll", "go_home", "go_back")

/** Not counted against the step budget (read-only / local). */
private val NATIVE_TOOLS = setOf(
    "system_action", "set_alarm", "set_timer", "open_url",
    "youtube_search", "maps_navigate", "prepare_call",
    "prepare_sms", "prepare_whatsapp", "open_system_panel",
    "toggle_mobile_data", "toggle_hotspot"
)

private val UNGUARDED_TOOLS = setOf(
    "get_screen_elements", "save_study_profile"
)

/** Screen-changing tools watched by the stuck-loop detector. */
private val SCREEN_TOOLS = setOf(
    "open_app", "go_home", "go_back", "scroll", "tap_element",
    "type_text", "press_enter", "scroll_and_find", "web_search",
    "tap_coordinates", "long_press", "swipe_gesture", "open_url",
    "toggle_mobile_data", "toggle_hotspot", "youtube_search",
    "maps_navigate", "open_system_panel"
)
