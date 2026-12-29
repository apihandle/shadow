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
import com.shadow.agent.accessibility.UiSnapshotText
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.study.FlashcardStore
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.study.StudyProfileStore
import com.shadow.agent.superassistant.ClipboardReader
import com.shadow.agent.superassistant.DeviceContextReader
import com.shadow.agent.superassistant.MediaControllerHelper
import com.shadow.agent.superassistant.NovaNotificationService
import com.shadow.agent.superassistant.SuperAssistantLogic.Routine
import com.shadow.agent.superassistant.SuperAssistantLogic.RoutineStep
import com.shadow.agent.superassistant.RoutinesStore
import com.shadow.agent.superassistant.SuperAssistantLogic
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.shadow.agent.focus.FocusLogic
import com.shadow.agent.focus.FocusStatsReader
import com.shadow.agent.ocr.NovaOcrEngine
import com.shadow.agent.ocr.OcrFrameHolder
import com.shadow.agent.ocr.OcrLogic
import java.io.ByteArrayOutputStream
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
    private val onScreenImage: (ByteArray) -> Unit = {},
    /** Opt-in biometric lock state (v1.5.6, Settings toggle). */
    private val biometricLockEnabled: () -> Boolean = { false },
    /**
     * BiometricPrompt on the foreground activity; true only on
     * success. Gates Tier-2 confirmed actions when the lock is on.
     */
    private val biometricGate: suspend (String) -> Boolean =
        { false },
    /**
     * Persists + applies a language switch (v1.5.8): DataStore,
     * AppCompat per-app locale, Live instruction reconnect.
     */
    private val onLanguageChanged:
        suspend (com.shadow.agent.language.NovaLanguage) -> Unit =
        {},
    /**
     * Study Focus DND toggle (v1.5.9): returns the Hinglish
     * result line. Wired by the container to StudyDndManager.
     */
    private val onStudyDnd: suspend (Boolean) -> String =
        { "Study Focus DND abhi available nahi hai." },
    /**
     * Study Pomodoro (v1.5.12): action start|stop|status with
     * optional custom focus/break minutes. Wired by the
     * container to NovaPomodoroController (+ DND/TTS hooks).
     */
    private val onPomodoro:
        (String, Int?, Int?) -> String =
        { _, _, _ -> "Pomodoro abhi available nahi hai." },
    /**
     * Thermal policy (v1.5.11): screenshot cooldown doubles
     * under moderate+ heat; vision cap is applied in the
     * accessibility service / camera sheet.
     */
    private val thermalPolicy:
        () -> com.shadow.agent.core.ThermalPolicy = {
            com.shadow.agent.core.ThermalLogic.policyFor(
                com.shadow.agent.core.ThermalTier.NORMAL
            )
        }
) {

    /** Last successful see_screen capture (cooldown guard). */
    @Volatile
    private var lastScreenshotAtMs = 0L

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

    /** SM-2 flashcard store (v1.5.6 tools). */
    private val flashcardStore: FlashcardStore by lazy {
        FlashcardStore(appContext)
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
        val stepCost = when (call.name) {
            "scroll" -> ScrollLogic.clampScrollTimes(call.args["times"])
            "scroll_and_find" -> maxOf(
                1, ScrollLogic.clampMaxScrolls(call.args["maxScrolls"])
            )
            else -> 1
        }
        if (guarded &&
            !stepBudget.tryStepFor(
                call.name, System.currentTimeMillis(), stepCost
            )
        ) {
            return logged(
                call,
                ToolOutcome(
                    ToolDecision.EXECUTE,
                    "Step budget reached (max " +
                        "${AgentLogic.stepCapFor(call.name)} tool " +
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
        // Local-only flashcard tools (v1.5.6): no accessibility.
        if (call.name == "save_study_flashcard") {
            return saveStudyFlashcard(call)
        }
        if (call.name == "start_revision_quiz") {
            return startRevisionQuiz(call)
        }
        // Read-only v1.5.7 tools: on-device OCR (screen path
        // SafetyGate-blocked like see_screen inside) and opt-in
        // focus stats. Neither counts against the step budget.
        if (call.name == "extract_text_from_image") {
            return extractTextFromImage(call)
        }
        if (call.name == "get_focus_stats") {
            return getFocusStats()
        }
        // v1.5.8: zero-permission QR + per-app language. QR
        // handoff is confirmed-only inside; language is local.
        if (call.name == "set_nova_language") {
            return setNovaLanguage(call)
        }
        // v1.5.9: Study Focus DND, local, no accessibility.
        if (call.name == "set_study_dnd") {
            return setStudyDnd(call)
        }
        // v1.5.12: Study Pomodoro, local, no accessibility.
        if (call.name == "pomodoro_timer") {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                onPomodoro(
                    call.args["action"] ?: "start",
                    call.args["focusMinutes"]?.toIntOrNull(),
                    call.args["breakMinutes"]?.toIntOrNull()
                )
            )
        }
        // Tier-2 biometric gate (v1.5.6): when the opt-in lock is
        // on, a confirmed Tier-2 action (notification reply,
        // public send/post submit, type_text send) needs biometric
        // success BEFORE it executes. Unconfirmed calls still get
        // the normal NEEDS_CONFIRMATION round-trip first, so the
        // prompt only fires on the confirmed retry.
        if (biometricLockEnabled() && isConfirmedTier2(call)) {
            val approved = biometricGate(
                "Tier-2 action confirm karo"
            )
            if (!approved) {
                onConfirmationNeeded(
                    "Biometric confirm nahi hua, isliye action " +
                        "nahi chalaya."
                )
                return ToolOutcome(
                    ToolDecision.NEEDS_CONFIRMATION,
                    "Biometric confirmation was not completed, " +
                        "so this Tier-2 action was NOT executed. " +
                        "Tell the user and only retry after they " +
                        "confirm again."
                )
            }
        }
        // QR after the biometric gate: a confirmed UPI/link
        // handoff is Tier-2 when the lock is on.
        if (call.name == "scan_qr_code") {
            return scanQrCode(call)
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
            "open_app_and_wait" -> return openAppAndWait(call)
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
            "get_unread_notifications" -> return unreadNotifications(call)
            "reply_notification" -> return replyNotification(call)
            "media_control" -> return mediaControl(call)
            "run_routine" -> return runRoutine(call)
            "create_routine" -> return createRoutine(call)
            "get_device_context" -> return ToolOutcome(
                ToolDecision.EXECUTE,
                "Device context: " +
                    DeviceContextReader(appContext).readFormatted()
            )
            "read_clipboard_for_user" -> return readClipboard()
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
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "Screen elements (tap by index; " +
                    "occludedByKeyboard elements are behind the " +
                    "keyboard, never tap them):\n" +
                    snapshotBody(snap)
            )
        }
        if (call.name == "see_screen") {
            return seeScreen(service)
        }
        if (call.name == "submit_active_input") {
            return submitActiveInput(call, service)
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
                amount = ScrollLogic.parseAmount(call.args["amount"]),
                times = ScrollLogic.clampScrollTimes(call.args["times"])
            )
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "Done: scrolled ${call.args["direction"].orEmpty()} " +
                    "x${outcome.scrollsDone} via ${outcome.method}, " +
                    "contentChanged=" +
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
            "type_text", "type_and_submit" -> {
                val sendIntent = ScrollLogic.boolArg(
                    call.args["send"]
                )
                if (call.name == "type_and_submit") {
                    val index = AgentLogic.parseIndex(
                        call.args["index"]
                    ) ?: return ToolOutcome(
                        ToolDecision.EXECUTE,
                        "type_and_submit needs the input index " +
                            "from the latest snapshot."
                    )
                    val atIndex = snapshot.elementById(index)
                    if (atIndex != null && !atIndex.isEditable) {
                        return ToolOutcome(
                            ToolDecision.EXECUTE,
                            "Element [$index] is not an input " +
                                "box. Call get_screen_elements " +
                                "and retry with the input index."
                        )
                    }
                    // Tier-2 public send/post/comment: same
                    // confirm rule as submit_active_input.
                    if (sendIntent &&
                        !ScrollLogic.boolArg(
                            call.args["confirmed"]
                        )
                    ) {
                        onConfirmationNeeded("Send/Post karun?")
                        return ToolOutcome(
                            ToolDecision.NEEDS_CONFIRMATION,
                            "Tier-2 public send/post: ask the " +
                                "user to confirm, then retry " +
                                "type_and_submit with " +
                                "confirmed=true. Explicit send " +
                                "karo instruction counts as " +
                                "confirmation."
                        )
                    }
                }
                val result = service.actionExecutor
                    .typeTextAdvanced(
                        text = call.args["text"].orEmpty(),
                        targetHint = call.args["target"],
                        submit = if (call.name ==
                            "type_and_submit"
                        ) {
                            LiveProtocol.pressEnterArg(call)
                        } else {
                            LiveProtocol.submitArg(call)
                        },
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

    /** Confirmed Tier-2 calls gated by the biometric lock. */
    private fun isConfirmedTier2(call: ToolCall): Boolean = when {
        call.name == "reply_notification" ->
            ScrollLogic.boolArg(call.args["confirmed"])
        call.name == "submit_active_input" ->
            ScrollLogic.boolArg(call.args["send"]) &&
                ScrollLogic.boolArg(call.args["confirmed"])
        call.name == "scan_qr_code" ->
            ScrollLogic.boolArg(call.args["confirmed"])
        call.name == "type_text" ->
            ScrollLogic.boolArg(call.args["send"])
        call.name == "type_and_submit" ->
            ScrollLogic.boolArg(call.args["send"]) &&
                ScrollLogic.boolArg(call.args["confirmed"])
        else -> false
    }

    /** save_study_flashcard: bounded on-device SM-2 card. */
    private fun saveStudyFlashcard(call: ToolCall): ToolOutcome {
        val topic = call.args["topic"].orEmpty().trim()
        val front = call.args["front"].orEmpty().trim()
        val back = call.args["back"].orEmpty().trim()
        if (front.isEmpty() || back.isEmpty()) {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "save_study_flashcard needs front (question) and " +
                    "back (answer). Ask the user / derive them " +
                    "from the concept just taught, then retry."
            )
        }
        val card = flashcardStore.save(
            topic.ifEmpty { "General" }, front, back
        )
        return ToolOutcome(
            ToolDecision.EXECUTE,
            "Saved flashcard ${card.id} (${card.topic}): " +
                "\"${card.front}\" — due for revision now, " +
                "SM-2 will space it out. Confirm briefly."
        )
    }

    /**
     * start_revision_quiz: optionally records the SM-2 grade for
     * the card just answered, then returns due cards weakest
     * first for the voice quiz (one question at a time).
     */
    private fun startRevisionQuiz(call: ToolCall): ToolOutcome {
        val gradedId = call.args["graded_card_id"]?.trim()
        val grade = call.args["grade"]?.toDoubleOrNull()?.toInt()
        var gradeNote = ""
        if (!gradedId.isNullOrEmpty() && grade != null) {
            val updated = flashcardStore.grade(gradedId, grade)
            gradeNote = if (updated != null) {
                "Grade $grade recorded for ${updated.id}; next " +
                    "review in ${updated.intervalDays} day(s). "
            } else {
                "Card $gradedId not found; grade ignored. "
            }
        }
        val due = flashcardStore.dueCards(
            topic = call.args["topic"], limit = 10
        )
        if (due.isEmpty()) {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                gradeNote + "No flashcards are due right now " +
                    "(total due: ${flashcardStore.dueCount()}). " +
                    "Tell the user revision is clear, or offer " +
                    "to save new flashcards from today's topic."
            )
        }
        val body = due.joinToString("\n") { card ->
            "[${card.id}] (${card.topic}) Q: ${card.front} " +
                "| A (do not reveal yet): ${card.back}"
        }
        return ToolOutcome(
            ToolDecision.EXECUTE,
            gradeNote + "Revision quiz: ${due.size} due card(s), " +
                "weakest first. Ask ONLY the first card's " +
                "question now and wait for the answer; do not " +
                "reveal answers. After grading, call " +
                "start_revision_quiz again with graded_card_id " +
                "and grade 0..5.\n" + body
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
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "security" -> Settings.ACTION_SECURITY_SETTINGS
            "privacy" -> Settings.ACTION_PRIVACY_SETTINGS
            // No public constant for the notifications list.
            "notifications", "notification" ->
                "android.settings.NOTIFICATION_SETTINGS"
            "language", "locale" -> Settings.ACTION_LOCALE_SETTINGS
            "date", "time", "datetime" -> Settings.ACTION_DATE_SETTINGS
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "nfc" -> Settings.ACTION_NFC_SETTINGS
            "volume", "sound_panel" ->
                if (Build.VERSION.SDK_INT >= 29) {
                    Settings.Panel.ACTION_VOLUME
                } else {
                    Settings.ACTION_SOUND_SETTINGS
                }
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
     * Model payload for one snapshot (RAM-only delta state):
     * index-stable delta vs the last sent snapshot of the same
     * package, else the full compact snapshot. Updates the
     * last-sent state either way.
     */
    private fun snapshotBody(snap: ScreenSnapshot): String {
        val rawNodes = snap.elements.map { it.toRawNode() }
        val body = UiSnapshotText.renderDelta(
            lastSentPackage, lastSentElements,
            snap.packageName, rawNodes,
            snap.keyboardOpen, snap.keyboardTopNorm
        ) ?: UiSnapshotText.renderFull(
            snap.packageName, rawNodes,
            snap.keyboardOpen, snap.keyboardTopNorm,
            snap.isDismissiblePopup
        )
        lastSentPackage = snap.packageName
        lastSentElements = rawNodes
        return body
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
        return recoveryNote + " | Screen now (tap by index):\n" +
            snapshotBody(current)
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


    /**
     * extract_text_from_image (v1.5.7): on-device ML Kit OCR.
     * Screen source reuses the accessibility screenshot path with
     * the exact see_screen SafetyGate block; camera/shared OCR
     * the one-shot RAM frame the lens/share flow deposited, or
     * honestly direct the user to capture/share first. When the
     * unbundled Play Services model is unavailable or OCR fails,
     * falls back to sending the RAM-only vision JPEG.
     */
    private suspend fun extractTextFromImage(
        call: ToolCall
    ): ToolOutcome {
        val source = OcrLogic.parseSource(call.args["source"])
        val script = OcrLogic.parseScript(call.args["script"])
        return when (source) {
            OcrLogic.Source.SCREEN -> ocrScreen(script)
            OcrLogic.Source.CAMERA, OcrLogic.Source.SHARED -> {
                val jpeg = OcrFrameHolder.take(source)
                    ?: return ToolOutcome(
                        ToolDecision.EXECUTE,
                        OcrLogic.unavailableResult(source)
                    )
                val bitmap = BitmapFactory.decodeByteArray(
                    jpeg, 0, jpeg.size
                ) ?: return ToolOutcome(
                    ToolDecision.EXECUTE,
                    "The waiting ${OcrLogic.sourceName(source)} " +
                        "image could not be decoded for OCR. " +
                        OcrLogic.unavailableResult(source)
                )
                ocrBitmap(source, script, bitmap, jpeg)
            }
        }
    }

    /** Screen OCR: SafetyGate block first, like see_screen. */
    private suspend fun ocrScreen(
        script: OcrLogic.Script
    ): ToolOutcome {
        val service = ShadowAccessibilityService.instance
            ?: run {
                onAccessibilityNeeded()
                return ToolOutcome(
                    ToolDecision.EXECUTE,
                    OcrLogic.unavailableResult(
                        OcrLogic.Source.SCREEN
                    )
                )
            }
        if (Build.VERSION.SDK_INT < 30) {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "Screen OCR needs Android 11 or newer for the " +
                    "screenshot path; this phone is older. Use " +
                    "get_screen_elements, or share a photo to " +
                    "Nova and use source=shared."
            )
        }
        val snap = service.captureSnapshot()
        val raw = snap.elements.map { it.toRawNode() }
        val gateVerdict = safetyGate.evaluate(
            action = PlannedAction(
                AgentActionType.WAIT,
                text = "extract text from image"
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
                    "app is on screen. Do not retry OCR or " +
                    "see_screen here."
            )
        }
        val bitmap = service.takeScreenshotBitmap()
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "Screenshot for OCR failed. Use " +
                    "get_screen_elements, or scroll and try " +
                    "extract_text_from_image again."
            )
        // Vision-fallback JPEG made BEFORE OCR consumes (and
        // recycles) the bitmap; sent only if the model fails.
        val fallbackJpeg = runCatching {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 60, out)
            out.toByteArray()
        }.getOrNull()
        return ocrBitmap(
            OcrLogic.Source.SCREEN, script, bitmap, fallbackJpeg
        )
    }

    /**
     * Runs the engine (which recycles [bitmap] in finally) and
     * maps the outcome: redacted text, honest empty, or vision
     * JPEG fallback when the model is unavailable/fails.
     */
    private suspend fun ocrBitmap(
        source: OcrLogic.Source,
        script: OcrLogic.Script,
        bitmap: Bitmap,
        fallbackJpeg: ByteArray?
    ): ToolOutcome {
        val result = NovaOcrEngine.recognize(bitmap, script)
        return when {
            result.kind == OcrLogic.OutcomeKind.TEXT ->
                ToolOutcome(
                    ToolDecision.EXECUTE,
                    OcrLogic.successResult(
                        source, script, result.text
                    )
                )
            result.kind == OcrLogic.OutcomeKind.EMPTY ->
                ToolOutcome(
                    ToolDecision.EXECUTE,
                    OcrLogic.emptyResult(source, script)
                )
            OcrLogic.shouldFallbackToVision(result.kind) &&
                fallbackJpeg != null -> {
                onScreenImage(fallbackJpeg)
                ToolOutcome(
                    ToolDecision.EXECUTE,
                    "On-device OCR model is not ready yet " +
                        "(${result.kind.name.lowercase()}), so " +
                        "the ${OcrLogic.sourceName(source)} " +
                        "image was sent as a vision JPEG " +
                        "instead (${fallbackJpeg.size} bytes). " +
                        "Read the text from the image. OCR will " +
                        "work offline once Play Services " +
                        "finishes downloading the model."
                )
            }
            else -> ToolOutcome(
                ToolDecision.EXECUTE,
                "On-device OCR failed (${result.detail}) and " +
                    "no vision fallback was available. Tell " +
                    "the user honestly; do not invent text."
            )
        }
    }

    /**
     * get_focus_stats (v1.5.7): opt-in, on-demand only. Zero
     * polling, zero stored history.
     */
    private fun getFocusStats(): ToolOutcome {
        val topApps = FocusStatsReader.topAppsToday(appContext)
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                FocusLogic.NOT_GRANTED_MESSAGE
            )
        return ToolOutcome(
            ToolDecision.EXECUTE,
            FocusLogic.summarize(topApps)
        )
    }

    /**
     * Last scanned QR awaiting user confirmation (v1.5.8).
     * Confirmation is tied to THIS payload: confirmed=true with
     * nothing pending scans fresh and explains first, so a link
     * or UPI handoff can never open unexplained.
     */
    @Volatile
    private var pendingQr: com.shadow.agent.qr.QrLogic.QrPayload? =
        null

    /**
     * scan_qr_code (v1.5.8): Play Services scanner, zero CAMERA
     * permission. URL/UPI explain first, open only on the
     * confirmed second call; Wi-Fi opens the panel with the
     * password stripped; plain text is returned redacted.
     */
    private suspend fun scanQrCode(call: ToolCall): ToolOutcome {
        val confirmed = ScrollLogic.boolArg(call.args["confirmed"])
        val pending = pendingQr
        if (confirmed && pending != null) {
            pendingQr = null
            return openQrHandoff(pending)
        }
        val activity = com.shadow.agent.security.BiometricGate
            .currentActivity()
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "QR scan ke liye Nova app screen par hona " +
                    "chahiye. User ko bolo Nova kholkar phir " +
                    "'QR scan karo' bole. Camera permission " +
                    "nahi chahiye."
            )
        return when (
            val result = com.shadow.agent.qr.NovaQrScanner
                .scan(activity)
        ) {
            is com.shadow.agent.qr.NovaQrScanner.ScanResult
                .Failed -> ToolOutcome(
                ToolDecision.EXECUTE, result.reason
            )
            is com.shadow.agent.qr.NovaQrScanner.ScanResult
                .Scanned -> {
                val payload = com.shadow.agent.qr.QrLogic
                    .classify(result.payload)
                when (payload.kind) {
                    com.shadow.agent.qr.QrLogic.Kind.WIFI -> {
                        openWifiPanel()
                        ToolOutcome(
                            ToolDecision.EXECUTE,
                            com.shadow.agent.qr.QrLogic
                                .summary(payload)
                        )
                    }
                    com.shadow.agent.qr.QrLogic.Kind.TEXT ->
                        ToolOutcome(
                            ToolDecision.EXECUTE,
                            com.shadow.agent.qr.QrLogic.summary(
                                payload.copy(
                                    text = SuperAssistantLogic
                                        .redactNotificationText(
                                            payload.text
                                        )
                                )
                            )
                        )
                    else -> {
                        pendingQr = payload
                        ToolOutcome(
                            ToolDecision.NEEDS_CONFIRMATION,
                            com.shadow.agent.qr.QrLogic
                                .summary(payload)
                        )
                    }
                }
            }
        }
    }

    /** Confirmed URL/UPI handoff; payment itself stays manual. */
    private fun openQrHandoff(
        payload: com.shadow.agent.qr.QrLogic.QrPayload
    ): ToolOutcome {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(payload.raw))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = runCatching {
            appContext.startActivity(intent)
        }.isSuccess
        return ToolOutcome(
            ToolDecision.EXECUTE,
            when {
                !opened && payload.kind ==
                    com.shadow.agent.qr.QrLogic.Kind.UPI ->
                    "Koi UPI app nahi mili jo ye QR khole. " +
                        "Payment shuru nahi hua."
                !opened ->
                    "Link kholne wala app nahi mila."
                payload.kind ==
                    com.shadow.agent.qr.QrLogic.Kind.UPI ->
                    "User ki UPI app khol di hai merchant " +
                        payload.merchant.ifBlank { "(naam nahi)" } +
                        " ke liye. PIN aur payment user khud " +
                        "karega — Nova ne auto-pay nahi kiya. " +
                        "Amount dobara check karne ko bolo."
                else ->
                    "Link khol diya: " + payload.host +
                        ". User ko bolo page par kuch bhi " +
                        "password/OTP daalne se pehle host " +
                        "dobara check kare."
            }
        )
    }

    private fun openWifiPanel() {
        val intent = if (Build.VERSION.SDK_INT >= 29) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { appContext.startActivity(intent) }
    }

    /** set_nova_language (v1.5.8): hinglish | hi | en. */
    private suspend fun setNovaLanguage(
        call: ToolCall
    ): ToolOutcome {
        val language = com.shadow.agent.language.NovaLanguage
            .fromMode(call.args["mode"])
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "Language samajh nahi aayi. Options: " +
                    "hinglish, hi (Hindi), en (English)."
            )
        onLanguageChanged(language)
        return ToolOutcome(
            ToolDecision.EXECUTE,
            "Nova ki language " + language.displayName +
                " kar di hai. Ab isi language me jawab do."
        )
    }

    /** set_study_dnd (v1.5.9): priority-only, snapshot/restore. */
    private suspend fun setStudyDnd(call: ToolCall): ToolOutcome {
        val enable = call.args["enable"]?.lowercase() in
            setOf("true", "1", "on", "yes")
        return ToolOutcome(
            ToolDecision.EXECUTE, onStudyDnd(enable)
        )
    }

    /** see_screen: privacy guard, screenshot, stream to Live. */
    private suspend fun seeScreen(
        service: ShadowAccessibilityService
    ): ToolOutcome {
        // Privacy shield (v1.5.10): while Android 15 reports a
        // visible screen recording, capture is paused so a
        // recorder cannot harvest see_screen frames / secrets.
        if (!com.shadow.agent.security.PrivacyShieldLogic
                .seeScreenAllowed(
                    com.shadow.agent.security
                        .ScreenRecordingState
                        .isRecordingVisible.value
                )
        ) {
            return ToolOutcome(
                ToolDecision.BLOCKED,
                com.shadow.agent.security.PrivacyShieldLogic
                    .SEE_SCREEN_PAUSED_MESSAGE
            )
        }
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
        // Screenshot cooldown (v1.5.11): 1.5 s normally, 3.0 s
        // when the phone is warm — protects battery/thermal
        // and vision quota from rapid-fire captures.
        val cooldownRemaining = com.shadow.agent.core
            .ThermalLogic.screenshotCooldownRemainingMs(
                nowMs = System.currentTimeMillis(),
                lastScreenshotMs = lastScreenshotAtMs,
                cooldownMs = thermalPolicy()
                    .screenshotCooldownMs
            )
        if (cooldownRemaining > 0) {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "see_screen cooldown: wait " +
                    (cooldownRemaining / 1000.0) +
                    "s, or use get_screen_elements meanwhile. " +
                    "Do not retry see_screen immediately."
            )
        }
        val jpeg = service.takeScreenshotJpeg()
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "Screenshot failed. Use get_screen_elements, or " +
                    "scroll and try see_screen again."
            )
        lastScreenshotAtMs = System.currentTimeMillis()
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
    ): ToolOutcome = launchApp(
        name = call.args["app_name"].orEmpty(),
        service = service,
        waitForForeground = false,
        retryTool = "open_app"
    )

    /**
     * open_app_and_wait compound: launcher intent, then poll
     * (RAM-only) until the app is foreground, settle, and
     * return the compact snapshot in the same call. Without
     * accessibility the launch still happens but foreground
     * is honestly reported as unverified.
     */
    private suspend fun openAppAndWait(
        call: ToolCall
    ): ToolOutcome = launchApp(
        name = LiveProtocol.appNameArg(call),
        service = ShadowAccessibilityService.instance,
        waitForForeground = true,
        retryTool = "open_app_and_wait"
    )

    private suspend fun launchApp(
        name: String,
        service: ShadowAccessibilityService?,
        waitForForeground: Boolean,
        retryTool: String
    ): ToolOutcome {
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
                    ". Pick the right one with $retryTool again " +
                    "using its exact name, or ask the user."
            )
            else -> {
                val app = candidates.first()
                expectedPackage = app.packageName
                if (!resolver.launch(app)) {
                    return ToolOutcome(
                        ToolDecision.EXECUTE,
                        "Failed: could not open ${app.label}"
                    )
                }
                if (!waitForForeground) {
                    return ToolOutcome(
                        ToolDecision.EXECUTE,
                        "Done: opened ${app.label}" +
                            (service?.let { screenSuffix(it) }
                                ?: "")
                    )
                }
                if (service == null) {
                    delay(OPEN_APP_SETTLE_MS)
                    return ToolOutcome(
                        ToolDecision.EXECUTE,
                        "Done: opened ${app.label} (foreground " +
                            "unverified: accessibility is off, " +
                            "so no snapshot). Ask the user to " +
                            "enable it for screen control."
                    )
                }
                val startedAt = System.currentTimeMillis()
                var foreground = ""
                while (System.currentTimeMillis() - startedAt <
                    OPEN_APP_WAIT_MS
                ) {
                    foreground = runCatching {
                        service.captureSnapshot().packageName
                    }.getOrDefault("")
                    if (foreground == app.packageName) break
                    delay(OPEN_APP_POLL_MS)
                }
                val waitedMs =
                    System.currentTimeMillis() - startedAt
                val verified = foreground == app.packageName
                ToolOutcome(
                    ToolDecision.EXECUTE,
                    (if (verified) {
                        "Done: opened ${app.label}, foreground " +
                            "verified after ${waitedMs}ms."
                    } else {
                        "Opened ${app.label} but foreground is " +
                            "\"$foreground\" after ${waitedMs}ms " +
                            "(still loading or another app is " +
                            "on top). Do not claim it is ready."
                    }) + screenSuffix(service)
                )
            }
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
        // Panels ReliabilityLogic has no spec for: direct
        // Settings intents, still no menu clicking.
        val extraAction = when (
            panel.lowercase().trim().replace('-', '_')
        ) {
            "nfc" -> Settings.ACTION_NFC_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            else -> null
        }
        if (extraAction != null) {
            val opened = runCatching {
                appContext.startActivity(
                    Intent(extraAction)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            }.getOrDefault(false)
            return ToolOutcome(
                ToolDecision.EXECUTE,
                if (opened) {
                    "Done: opened $panel panel."
                } else {
                    "Failed: could not open $panel panel."
                }
            )
        }
        val spec = ReliabilityLogic.systemPanel(
            panel, Build.VERSION.SDK_INT
        ) ?: return ToolOutcome(
            ToolDecision.EXECUTE,
            "open_system_panel: use wifi, internet, volume, " +
                "bluetooth, battery, nfc, or location."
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


    private fun unreadNotifications(call: ToolCall): ToolOutcome {
        val service = NovaNotificationService.instance
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "Notification access is not enabled. Ask the user " +
                    "to enable Nova notifications in Settings > " +
                    "Permissions (optional, opt-in). Do not claim " +
                    "there are no notifications."
            )
        val limit = (call.args["limit"]?.toIntOrNull() ?: 10)
            .coerceIn(1, 20)
        val items = service.activeNotificationSummaries(limit)
        if (items.isEmpty()) {
            return ToolOutcome(
                ToolDecision.EXECUTE, "No active notifications."
            )
        }
        val body = items.joinToString("\n") { n ->
            "[${n.index}] ${n.packageName} | ${n.title} | " +
                "${n.text}" +
                if (n.hasReplyAction) " | reply available" else ""
        }
        return ToolOutcome(
            ToolDecision.EXECUTE,
            "Active notifications (sensitive text redacted):\n" + body
        )
    }

    private fun replyNotification(call: ToolCall): ToolOutcome {
        if (!ScrollLogic.boolArg(call.args["confirmed"])) {
            onConfirmationNeeded(
                "Notification reply bhejun? " +
                    call.args["text"].orEmpty()
            )
            return ToolOutcome(
                ToolDecision.NEEDS_CONFIRMATION,
                "Tier-2: ask the user to confirm this exact " +
                    "reply, then retry with confirmed=true. If " +
                    "the user already explicitly instructed this " +
                    "exact reply, pass confirmed=true directly."
            )
        }
        val service = NovaNotificationService.instance
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "Notification access is not enabled; cannot reply."
            )
        val index = call.args["index"]?.toIntOrNull()
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "reply_notification needs a notification index " +
                    "from get_unread_notifications."
            )
        val ok = service.replyByIndex(
            index, call.args["text"].orEmpty()
        )
        return ToolOutcome(
            ToolDecision.EXECUTE,
            if (ok) "Done: notification reply sent."
            else "Reply failed (no RemoteInput action, stale " +
                "notification, or sensitive text refused). " +
                "Do not claim it was sent."
        )
    }

    private fun mediaControl(call: ToolCall): ToolOutcome {
        val validation = SuperAssistantLogic.validateMediaAction(
            call.args["action"]
        )
        val action = validation.action
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                validation.error ?: "Unknown media action."
            )
        val ok = MediaControllerHelper(appContext).dispatch(action)
        return ToolOutcome(
            ToolDecision.EXECUTE,
            if (ok) "Done: media ${action.name.lowercase()}."
            else "Media control failed (no active session). " +
                "Do not claim playback changed."
        )
    }

    private suspend fun runRoutine(call: ToolCall): ToolOutcome {
        val store = RoutinesStore(appContext)
        val routine = store.find(call.args["name"].orEmpty())
            ?: return ToolOutcome(
                ToolDecision.EXECUTE,
                "Routine not found. Available: " +
                    store.loadAll().joinToString(", ") { it.name }
            )
        val results = mutableListOf<String>()
        for (step in routine.steps) {
            if (step.tool == "run_routine") continue
            val args = step.args.split(";").mapNotNull { part ->
                val kv = part.split("=", limit = 2)
                if (kv.size == 2) kv[0].trim() to kv[1].trim()
                else null
            }.toMap()
            val outcome = executeInternal(
                ToolCall(step.tool, step.tool, args)
            )
            results += "${step.tool}: ${outcome.result.take(160)}"
        }
        return ToolOutcome(
            ToolDecision.EXECUTE,
            "Routine '${routine.name}' ran:\n" +
                results.joinToString("\n")
        )
    }

    private fun createRoutine(call: ToolCall): ToolOutcome {
        val name = call.args["name"].orEmpty().trim()
        val steps = call.args["steps"].orEmpty()
            .split(";").mapNotNull { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) null
                else {
                    val splitAt = trimmed.indexOf(' ')
                    if (splitAt < 0) RoutineStep(trimmed, "")
                    else RoutineStep(
                        trimmed.substring(0, splitAt),
                        trimmed.substring(splitAt + 1)
                            .replace(" ", ";")
                    )
                }
            }
        if (name.isEmpty() || steps.isEmpty()) {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "create_routine needs name and steps."
            )
        }
        val routine = Routine(
            id = SuperAssistantLogic.routineIdForName(name),
            name = name, steps = steps, builtin = false
        )
        val ok = RoutinesStore(appContext).save(routine)
        return ToolOutcome(
            ToolDecision.EXECUTE,
            if (ok) "Done: routine '$name' saved locally."
            else "Routine save failed (10KB local cap)."
        )
    }

    private fun readClipboard(): ToolOutcome {
        val read = ClipboardReader(appContext).readExplicit()
        return ToolOutcome(
            ToolDecision.EXECUTE,
            when {
                read.blockedReason != null ->
                    "Clipboard blocked: ${read.blockedReason}. " +
                        "Do not guess its contents."
                read.text.isNullOrEmpty() -> "Clipboard is empty."
                else -> "Clipboard text: " + read.text
            }
        )
    }

    private suspend fun submitActiveInput(
        call: ToolCall,
        service: ShadowAccessibilityService
    ): ToolOutcome {
        val sendIntent = ScrollLogic.boolArg(call.args["send"])
        if (sendIntent &&
            !ScrollLogic.boolArg(call.args["confirmed"])
        ) {
            onConfirmationNeeded("Send/Post karun?")
            return ToolOutcome(
                ToolDecision.NEEDS_CONFIRMATION,
                "Tier-2 public send/post: ask the user to " +
                    "confirm, then retry confirmed=true. Explicit " +
                    "send karo instruction counts as confirmation."
            )
        }
        val ok = service.actionExecutor.submitActiveInput(sendIntent)
        return ToolOutcome(
            ToolDecision.EXECUTE,
            if (ok) "Done: submitted via adjacent button."
            else "No adjacent Send/Post/Search button resolved " +
                "or tap had no effect. Use see_screen + " +
                "tap_coordinates. Do not claim it was sent."
        )
    }

    private fun describe(call: ToolCall): String = when (call.name) {
        "open_app" -> "opened ${call.args["app_name"].orEmpty()}"
        "open_app_and_wait" ->
            "opened ${LiveProtocol.appNameArg(call)} and waited"
        "type_and_submit" -> if (LiveProtocol.pressEnterArg(call)) {
            "typed and submitted: ${call.args["text"].orEmpty()}"
        } else {
            "typed the text"
        }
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
        "save_study_flashcard" -> "saved a flashcard"
        "start_revision_quiz" -> "started revision quiz"
        "extract_text_from_image" -> "read text from image (OCR)"
        "get_focus_stats" -> "checked focus stats"
        "scan_qr_code" -> "scanned QR code"
        "set_nova_language" -> "changed language"
        "set_study_dnd" -> "toggled study focus DND"
        "pomodoro_timer" -> "ran the study pomodoro"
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
        "get_unread_notifications" -> "read notifications"
        "reply_notification" -> "replied to notification"
        "media_control" -> "controlled media"
        "run_routine" -> "ran routine"
        "create_routine" -> "saved routine"
        "get_device_context" -> "checked device context"
        "read_clipboard_for_user" -> "read clipboard"
        "submit_active_input" -> "submitted input"
        else -> call.name
    }
}


private const val OPEN_APP_WAIT_MS = 3_000L
private const val OPEN_APP_POLL_MS = 150L
private const val OPEN_APP_SETTLE_MS = 800L

private val SNAPSHOT_TOOLS = setOf(
    "open_app", "open_app_and_wait", "scroll", "go_home", "go_back"
)

/** Not counted against the step budget (read-only / local). */
private val NATIVE_TOOLS = setOf(
    // Launcher intent + optional foreground wait; SafetyGate
    // verdict above runs before anything launches.
    "open_app_and_wait",
    "system_action", "set_alarm", "set_timer", "open_url",
    "youtube_search", "maps_navigate", "prepare_call",
    "prepare_sms", "prepare_whatsapp", "open_system_panel",
    "toggle_mobile_data", "toggle_hotspot",
    "get_unread_notifications", "reply_notification",
    "media_control", "run_routine", "create_routine",
    "get_device_context", "read_clipboard_for_user"
)

private val UNGUARDED_TOOLS = setOf(
    "get_screen_elements", "save_study_profile",
    "save_study_flashcard", "start_revision_quiz",
    "get_unread_notifications", "get_device_context",
    "read_clipboard_for_user", "create_routine",
    // v1.5.7 read-only tools: no step-budget cost.
    "extract_text_from_image", "get_focus_stats",
    // v1.5.8: QR explain/confirm + local language switch.
    "scan_qr_code", "set_nova_language", "set_study_dnd",
    // v1.5.12 local study timer: no step-budget cost.
    "pomodoro_timer"
)

/** Screen-changing tools watched by the stuck-loop detector. */
private val SCREEN_TOOLS = setOf(
    "open_app", "open_app_and_wait", "go_home", "go_back",
    "scroll", "tap_element", "type_text", "type_and_submit",
    "press_enter", "scroll_and_find", "web_search",
    "tap_coordinates", "long_press", "swipe_gesture", "open_url",
    "toggle_mobile_data", "toggle_hotspot", "youtube_search",
    "maps_navigate", "open_system_panel"
)
