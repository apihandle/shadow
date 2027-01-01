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
import com.shadow.agent.accessibility.VerifiedContract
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
import com.shadow.agent.accessibility.AccessibilityStepKind
import com.shadow.agent.accessibility.EditStatus
import com.shadow.agent.accessibility.FocusedTextState
import com.shadow.agent.accessibility.InsertPosition
import com.shadow.agent.accessibility.PrecisionAccessibilityPlanner
import com.shadow.agent.accessibility.PrecisionTextEditor
import com.shadow.agent.accessibility.SelectionSpec
import com.shadow.agent.accessibility.SelectableItem
import com.shadow.agent.accessibility.TextEditResult
import com.shadow.agent.accessibility.TextEditSession
import com.shadow.agent.accessibility.TextSelectionPlanner
import com.shadow.agent.accessibility.WordOccurrence
import com.shadow.agent.alarm.AlarmAndTimerController
import com.shadow.agent.alarm.AlarmDay
import com.shadow.agent.alarm.AlarmIntents
import com.shadow.agent.browser.BrowserControllerLogic
import com.shadow.agent.contacts.CallAudioHelper
import com.shadow.agent.contacts.ContactsAndCommsEngine
import com.shadow.agent.contacts.ContactsProviderReader
import com.shadow.agent.contacts.ResolveStatus
import com.shadow.agent.control.ActionPlan
import com.shadow.agent.control.ControlStep
import com.shadow.agent.control.ControlStepKind
import com.shadow.agent.device.DeviceHealth
import com.shadow.agent.device.DeviceSettingsController
import com.shadow.agent.device.DeviceSettingsIntents
import com.shadow.agent.device.RingerMode
import com.shadow.agent.device.SettingsCategory as DeviceSettingsCategory
import com.shadow.agent.device.ToggleDecision
import com.shadow.agent.everyday.EverydayAppsLogic
import com.shadow.agent.notifications.NotificationAction
import com.shadow.agent.notifications.NotificationControlLogic
import com.shadow.agent.notifications.NotificationItem
import com.shadow.agent.orchestrator.ExecutionReceipt
import com.shadow.agent.orchestrator.ReceiptStatus
import com.shadow.agent.orchestrator.Route
import com.shadow.agent.safety.SafetyActionKind
import com.shadow.agent.safety.SafetyContext
import com.shadow.agent.safety.SafetyMatrix
import com.shadow.agent.social.SocialAppControllerLogic
import com.shadow.agent.social.SocialEngagement
import com.shadow.agent.brain.NovaBrainRepository
import com.shadow.agent.accessibility.TextSpan
import com.shadow.agent.accessibility.SelectionPlanStatus
import com.shadow.agent.contacts.ResolveResult
import com.shadow.agent.contacts.ContactEntry
import com.shadow.agent.focus.FocusLogic
import com.shadow.agent.focus.FocusStatsReader
import com.shadow.agent.ocr.NovaOcrEngine
import com.shadow.agent.ocr.OcrFrameHolder
import com.shadow.agent.ocr.OcrLogic
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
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
        },
    /**
     * nova_sleep tool (v1.5.19): container stops TTS/Live
     * audio, closes overlays, enters standby and re-arms the
     * wake word after cooldown. Returns the result line;
     * the actual disconnect is scheduled by the container so
     * this tool response can still be delivered first.
     */
    private val onNovaSleep: () -> String =
        { "Nova standby me ja rahi hai." },
    /**
     * switch_persona_mode tool (v1.5.27, tool #66):
     * container persists + reconnects Live + swaps threads
     * (same path as the voice/chat intercept) and returns
     * true when the mode actually changed. The Live path
     * intercepts this tool in the container before here;
     * this branch keeps direct execute() callers honest —
     * a real switch, never a fake EXECUTE.
     */
    private val onSwitchPersonaMode:
        suspend (com.shadow.agent.persona.NovaPersonaMode)
        -> Boolean = { false }
) {

    /** Local lock/unlock (v1.5.19); credential never leaves it. */
    private val phoneLockController:
        com.shadow.agent.security.PhoneLockController by lazy {
        com.shadow.agent.security.PhoneLockController(appContext)
    }

    /** Last successful see_screen capture (cooldown guard). */
    @Volatile
    private var lastScreenshotAtMs = 0L

    /** Last snapshot sent to the model (delta snapshots). */
    @Volatile
    private var lastSentPackage: String = ""
    @Volatile
    private var lastSentElements: List<com.shadow.agent.accessibility.RawNode> =
        emptyList()

    /**
     * When that snapshot was captured (v1.5.22 stale-screen
     * guard): the delta cache carries package + timestamp and
     * is rejected when stale or the foreground package changed
     * — see SnapshotFreshness. A screen-question turn clears
     * it outright so the next observation is FULL and fresh.
     */
    @Volatile
    private var lastSentAtMs: Long = 0L

    /** Package Nova expects to be in (ad-jump recovery). */
    @Volatile
    private var expectedPackage: String? = null

    /** v1.5.0 guards: 12-step budget + stuck-loop detector. */
    private val stepBudget = StepBudget()
    private val stuckDetector = StuckLoopDetector()

    /**
     * Emergency-stop latch (v1.5.22): once stopped, EVERY
     * queued tool is refused until the user resumes with a
     * new instruction ([noteUserInstruction] / [resetGuards]).
     * The old code refused only the first tool, then cleared.
     */
    private val emergencyLatch =
        com.shadow.agent.safety.EmergencyStopLatch()

    /**
     * Confirmation provenance (v1.5.22): a model-supplied
     * confirmed=true is honoured only when this tracker
     * proves a prior ask + fresh user answer, an exact user
     * instruction recorded in code, or a real UI tap grant.
     */
    private val confirmationTracker =
        com.shadow.agent.safety.ConfirmationTracker()

    /**
     * Serializes ALL tool execution (Live, local commands,
     * widget routine): one device action at a time, so local
     * and Live calls can never race each other.
     */
    private val executionMutex = Mutex()

    /**
     * Emergency stop (double Volume-Down / voice barge-in):
     * latch shut and reset guards. In-flight work is
     * cancelled by the Live client cancelling its tool jobs;
     * every queued call after that is refused by [execute]
     * until the user gives a new instruction.
     */
    fun emergencyStop() {
        emergencyLatch.stop(System.currentTimeMillis())
        confirmationTracker.clear()
        stepBudget.reset()
        stuckDetector.reset()
    }

    /** Fresh user request: resume + reset budget/loop guards. */
    fun resetGuards() {
        emergencyLatch.resume()
        stepBudget.reset()
        stuckDetector.reset()
    }

    /**
     * A real user instruction arrived (typed text or a
     * finished voice turn, wired in code — never from the
     * model): resumes after an emergency stop and makes a
     * pending confirmation answerable.
     */
    fun noteUserInstruction(
        text: String,
        startedAtMs: Long = System.currentTimeMillis()
    ) {
        if (text.isBlank()) return
        emergencyLatch.resume()
        confirmationTracker.noteUserInstruction(
            text, System.currentTimeMillis(), startedAtMs
        )
        // Stale-screen guard (v1.5.22): "screen par kya hai /
        // ab dekho" must be answered from a fresh observation
        // in this turn, never a delta against (or memory of) a
        // screen the user may have left. Invalidate the delta
        // cache and the indexed snapshot now, so the model's
        // get_screen_elements/see_screen call returns a FULL
        // fresh capture of the current foreground package.
        if (com.shadow.agent.accessibility.ScreenQuestionIntent
                .isScreenQuestion(text)
        ) {
            lastSentPackage = ""
            lastSentElements = emptyList()
            lastSentAtMs = 0L
            ShadowAccessibilityService.instance
                ?.indexedCache?.clear()
        }
    }

    /**
     * Real confirmation-UI tap grant for one exact call
     * (e.g. the orb routine button): its confirmed=true is
     * then legitimate exactly once.
     */
    fun grantConfirmationFromUserTap(
        toolName: String,
        args: Map<String, String>
    ) {
        emergencyLatch.resume()
        confirmationTracker.grantFromUserTap(
            confirmationTracker.fingerprint(toolName, args),
            System.currentTimeMillis()
        )
    }

    /**
     * Strips a model-supplied confirmed=true that the
     * tracker cannot prove, and injects confirmed=true for
     * unlock_phone only when the user's exact recorded
     * instruction asked for it (biometric still gates it).
     */
    private fun sanitizeConfirmation(call: ToolCall): ToolCall {
        val now = System.currentTimeMillis()
        val claimed = ScrollLogic.boolArg(call.args["confirmed"])
        if (claimed) {
            val legitimate =
                confirmationTracker.consumeIfLegitimate(
                    call.name, call.args, true, now
                )
            return if (legitimate) {
                call
            } else {
                call.copy(
                    args = call.args + ("confirmed" to "false")
                )
            }
        }
        if (call.name == "unlock_phone" &&
            confirmationTracker.consumeIfLegitimate(
                call.name, call.args, true, now
            )
        ) {
            return call.copy(
                args = call.args + ("confirmed" to "true")
            )
        }
        return call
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

    /**
     * Serialized, time-bounded entry for EVERY caller (Live,
     * local commands, widget): one tool at a time behind
     * [executionMutex], each with a per-tool timeout that
     * fails honestly instead of hanging the session.
     */
    suspend fun execute(rawCall: ToolCall): ToolOutcome =
        executionMutex.withLock {
            val call = sanitizeConfirmation(rawCall)
            try {
                withTimeout(
                    com.shadow.agent.safety.ToolTimeoutLogic
                        .timeoutMs(call.name)
                ) {
                    executeGuarded(call)
                }
            } catch (timeout: TimeoutCancellationException) {
                logged(
                    call,
                    wrapContract(
                        call,
                        ToolOutcome(
                            ToolDecision.EXECUTE,
                            "Tool timed out after " +
                                com.shadow.agent.safety
                                    .ToolTimeoutLogic
                                    .timeoutMs(call.name) / 1000 +
                                "s and was cancelled. Do not " +
                                "claim it succeeded; tell the " +
                                "user and wait."
                        ),
                        beforeHash = null, beforePackage = ""
                    )
                )
            }
        }

    private suspend fun executeGuarded(
        call: ToolCall
    ): ToolOutcome {
        // Emergency latch: refuse EVERY queued tool until the
        // user resumes with a new instruction.
        if (emergencyLatch.isStopped()) {
            return logged(
                call,
                wrapContract(
                    call,
                    ToolOutcome(
                        ToolDecision.EXECUTE,
                        "Stopped by the user (emergency stop). " +
                            "Do not continue the previous task. " +
                            "Wait for the user's next " +
                            "instruction."
                    ),
                    beforeHash = null, beforePackage = ""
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
                wrapContract(
                    call,
                    ToolOutcome(
                        ToolDecision.EXECUTE,
                        "Step budget reached (max " +
                            "${AgentLogic.stepCapFor(call.name)} " +
                            "tool steps for this request). Stop " +
                            "here, tell the user what was done " +
                            "and what remains, and wait for " +
                            "their next instruction."
                    ),
                    beforeHash = null, beforePackage = ""
                )
            )
        }
        // PART2 evidence: screen hash + package BEFORE the
        // action, for hash/foreground verification in
        // wrapContract. Read/local tools skip the capture.
        val beforeSnap = if (call.name in HASH_TOOLS ||
            call.name in FOREGROUND_TOOLS
        ) {
            runCatching {
                ShadowAccessibilityService.instance
                    ?.captureSnapshot()
            }.getOrNull()
        } else {
            null
        }
        val beforeHash = beforeSnap?.let { snap ->
            ScrollLogic.contentHash(
                snap.packageName,
                snap.elements.map { it.toRawNode() }
            )
        }
        val outcome = executeInternal(call)
        // Confirmation provenance: an ask the user still has
        // to answer. Only a fresh user instruction after this
        // point makes a confirmed=true retry legitimate.
        if (outcome.decision ==
            ToolDecision.NEEDS_CONFIRMATION
        ) {
            confirmationTracker.recordPending(
                confirmationTracker.fingerprint(
                    call.name, call.args
                ),
                System.currentTimeMillis()
            )
        }
        var stuckHint = ""
        if (guarded && call.name in SCREEN_TOOLS) {
            val service = ShadowAccessibilityService.instance
            val hash = service?.captureSnapshot()?.let { snap ->
                ScrollLogic.contentHash(
                    snap.packageName,
                    snap.elements.map { it.toRawNode() }
                )
            }
            if (hash != null && stuckDetector.record(hash)) {
                stuckHint = StuckLoopDetector.STUCK_HINT
            }
        }
        return logged(
            call,
            wrapContract(
                call, outcome, beforeHash,
                beforeSnap?.packageName.orEmpty(), stuckHint
            )
        )
    }

    /**
     * v1.5.18 PART2: wraps EVERY tool outcome in the verified
     * contract JSON (see VerifiedContract). Direct-contract
     * paths (open_url, open_app, new PART4 tools) pass
     * through. Legacy paths are classified honestly:
     * hash tools need a changed screen hash, foreground
     * intent tools need a changed package/hash, state/read/
     * local tools need a success result with no failure
     * signal. A legacy "Done:" with an unchanged screen is
     * downgraded to FAILED_NO_EFFECT /
     * NO_EFFECT_SCREEN_UNCHANGED — never claimed success.
     * The legacy text stays in result/detail for compat.
     */
    private suspend fun wrapContract(
        call: ToolCall,
        outcome: ToolOutcome,
        beforeHash: String?,
        beforePackage: String,
        stuckHint: String = ""
    ): ToolOutcome {
        if (VerifiedContract.isContractJson(outcome.result)) {
            if (stuckHint.isBlank()) return outcome
            // Embed the hint without breaking the JSON object.
            val hintJson = ",\"stuckHint\":\"" +
                stuckHint.replace("\"", "'").trim() + "\"}"
            return outcome.copy(
                result = outcome.result.removeSuffix("}") + hintJson
            )
        }
        val service = ShadowAccessibilityService.instance
        if (service != null && outcome.decision ==
            ToolDecision.EXECUTE && call.name in HASH_TOOLS
        ) {
            // Let the post-action screen settle before the
            // after-hash (most paths already suffix-settled;
            // this covers submit_active_input / globals).
            runCatching { service.actionExecutor.waitForSettle() }
        }
        val afterSnap = runCatching {
            service?.captureSnapshot()
        }.getOrNull()
        val afterHash = afterSnap?.let { snap ->
            ScrollLogic.contentHash(
                snap.packageName,
                snap.elements.map { it.toRawNode() }
            )
        }
        val (activePackage, activeTitle, snippet) =
            runCatching { service?.activeWindowInfo() }
                .getOrNull() ?: Triple(
                    afterSnap?.packageName.orEmpty(), "", ""
                )
        val legacy = outcome.result + stuckHint
        // First line only: snapshot/OCR/notification bodies
        // below it are screen content, not result signals.
        val head = legacy.substringBefore(" | Screen now")
            .lineSequence().firstOrNull().orEmpty()
            .lowercase()
        val screenChanged = if (beforeHash != null &&
            afterHash != null
        ) {
            beforeHash != afterHash
        } else {
            null
        }
        var confirmationRequired = false
        var permissionAction: String? = null
        val (status, errorReason) = when (outcome.decision) {
            ToolDecision.BLOCKED ->
                VerifiedContract.BLOCKED_BY_SAFETY_GATE to
                    outcome.result.take(240)
            ToolDecision.NEEDS_CONFIRMATION -> {
                confirmationRequired = true
                VerifiedContract.BLOCKED_BY_SAFETY_GATE to
                    "confirmation_required: " +
                    outcome.result.take(200)
            }
            ToolDecision.ACCESSIBILITY_OFF -> {
                permissionAction =
                    "android.settings.ACCESSIBILITY_SETTINGS"
                VerifiedContract.PERMISSION_MISSING to
                    "accessibility_service_off: enable Nova " +
                    "Accessibility in Settings, then retry"
            }
            ToolDecision.UNKNOWN_TOOL ->
                VerifiedContract.FAILED_NO_EFFECT to
                    "unknown_tool: ${call.name}"
            ToolDecision.EXECUTE -> classifyLegacy(
                call, head, legacy, service != null,
                beforePackage, activePackage, screenChanged
            ).also { (_, _) ->
                permissionAction = VerifiedContract
                    .permissionActionFor(call.name, legacy)
            }
        }
        return ToolOutcome(
            outcome.decision,
            VerifiedContract.contractJson(
                tool = call.name,
                status = status,
                activePackage = activePackage,
                activeWindowTitle = activeTitle,
                verifiedScreenSnippet = snippet,
                errorReason = if (status ==
                    VerifiedContract.VERIFIED_SUCCESS
                ) {
                    ""
                } else {
                    errorReason
                },
                result = legacy,
                decision = outcome.decision.name,
                screenChanged = screenChanged,
                permissionSettingsAction = permissionAction
                    .takeIf {
                        status ==
                            VerifiedContract.PERMISSION_MISSING
                    },
                confirmationRequired = confirmationRequired
            )
        )
    }

    /**
     * Honest status for a legacy (non-contract) EXECUTE
     * result. Returns (status, errorReason).
     */
    private fun classifyLegacy(
        call: ToolCall,
        head: String,
        legacy: String,
        accessibilityOn: Boolean,
        beforePackage: String,
        activePackage: String,
        screenChanged: Boolean?
    ): Pair<String, String> {
        val failed = VerifiedContract.FAILED_NO_EFFECT
        val verified = VerifiedContract.VERIFIED_SUCCESS
        // OS security refusal first: Android itself blocked it
        // (FLAG_SECURE, biometric/keyguard, device policy).
        if (VerifiedContract.isOsSecurityBlock(head)) {
            return VerifiedContract.BLOCKED_BY_OS_SECURITY to
                "blocked_by_os_security: " +
                legacy.substringBefore(" | Screen now")
                    .take(200)
        }
        // Permission signals first: the one grant is named.
        val permissionSignals = listOf(
            "accessibility is off",
            "accessibility service is off",
            "accessibility off",
            "notification access is not enabled",
            "usage access is not granted",
            "policy access is not granted",
            "modify system settings",
            "write settings grant",
            "permission chahiye",
            "do not disturb access"
        )
        if (permissionSignals.any { it in head }) {
            return VerifiedContract.PERMISSION_MISSING to
                "permission_missing: " +
                legacy.substringBefore(" | Screen now")
                    .take(200)
        }
        val failureSignals = listOf(
            "failed", "could not", "not found", "unknown ",
            "nahi ho paya", "nahi ho saka", "nahi mili",
            "nahi mila", "available nahi", "unavailable",
            "no installed app", "multiple close",
            "not submitted", "no adjacent", "stopped by",
            "step budget", "cooldown", "screenshot failed",
            "no camera photo", "no shared image",
            "do not claim", "do not retry", "needs the",
            " needs ",
            "needs a ", "needs an ", "needs hour",
            "needs seconds", "needs x_norm", "needs the input",
            "is not an input", "not enabled; cannot",
            "no clock app", "no editable", "vanished",
            "language samajh nahi", "routine not found",
            "save failed", "clipboard blocked",
            "ocr failed", "could not be decoded",
            "needs front", "contentchanged=false",
            "tapped=false", "foreground is",
            "still loading", "unverified", "timed out",
            "tool cancelled", "stopped by the user"
        )
        if ("clipboard blocked" in head) {
            return VerifiedContract.BLOCKED_BY_SAFETY_GATE to
                "clipboard_sensitive_content_blocked"
        }
        val hasFailure = failureSignals.any { it in head } ||
            head.startsWith("not ") ||
            "no_effect_screen_unchanged" in head
        // scroll_and_find: found (read) verifies even when
        // the item was already visible; found+tapped=false
        // and not-found fail (failureSignals cover both via
        // tapped=false / not found in head... "Not found:"
        // is checked above).
        if (call.name == "scroll_and_find") {
            return if (!hasFailure && "found" in head) {
                verified to ""
            } else {
                failed to "scroll_and_find_no_effect"
            }
        }
        if (call.name in HASH_TOOLS) {
            return when {
                hasFailure -> failed to
                    if ("no_effect_screen_unchanged" in head) {
                        VerifiedContract.NO_EFFECT_REASON
                    } else {
                        "action_failed: " +
                            legacy.substringBefore(" | Screen now")
                                .take(160)
                    }
                screenChanged == true -> verified to ""
                // No before/after hash (service vanished
                // mid-action): cannot verify, do not claim.
                else -> failed to VerifiedContract.NO_EFFECT_REASON
            }
        }
        if (call.name in FOREGROUND_TOOLS) {
            if (hasFailure) {
                return failed to "intent_failed: " +
                    legacy.substringBefore(" | Screen now")
                        .take(160)
            }
            if (!accessibilityOn) {
                // open_settings is the remedy path itself:
                // launching it is the verified step the user
                // needs; every other intent launch without
                // accessibility is honestly unverified.
                return if (call.name == "open_settings") {
                    verified to ""
                } else {
                    VerifiedContract.PERMISSION_MISSING to
                        "launched_but_foreground_unverified_" +
                        "accessibility_off"
                }
            }
            val changed = activePackage.isNotBlank() &&
                (activePackage != beforePackage ||
                    screenChanged == true)
            return if (changed) {
                verified to ""
            } else {
                failed to VerifiedContract.NO_EFFECT_REASON
            }
        }
        // State / read / local tools: success text with no
        // failure signal verifies (toggle tile state, typed
        // field, saved profile, read notifications...).
        // run_routine: any failed step fails the routine.
        if (call.name == "run_routine" &&
            ("failed" in legacy.lowercase() ||
                "could not" in legacy.lowercase())
        ) {
            return failed to "routine_step_failed"
        }
        return if (hasFailure) {
            failed to "action_failed: " +
                legacy.substringBefore(" | Screen now").take(160)
        } else {
            verified to ""
        }
    }

    /**
     * Direct contract outcome for paths that verify their
     * own effect (open_url/open_app/PART4 tools): evidence
     * is read live at return time.
     */
    private fun contractOutcome(
        call: ToolCall,
        status: String,
        errorReason: String,
        result: String,
        decision: ToolDecision = ToolDecision.EXECUTE,
        screenChanged: Boolean? = null,
        permissionSettingsAction: String? = null,
        includeEvidence: Boolean = true
    ): ToolOutcome {
        // Lock/unlock/sleep pass includeEvidence=false: no
        // keyguard screen text ever enters a tool result.
        val (pkg, title, snippet) = if (!includeEvidence) {
            Triple("", "", "")
        } else {
            runCatching {
                ShadowAccessibilityService.instance
                    ?.activeWindowInfo()
            }.getOrNull() ?: Triple("", "", "")
        }
        return ToolOutcome(
            decision,
            VerifiedContract.contractJson(
                tool = call.name,
                status = status,
                activePackage = pkg,
                activeWindowTitle = title,
                verifiedScreenSnippet = snippet,
                errorReason = if (status ==
                    VerifiedContract.VERIFIED_SUCCESS
                ) {
                    ""
                } else {
                    errorReason
                },
                result = result,
                decision = decision.name,
                screenChanged = screenChanged,
                permissionSettingsAction = permissionSettingsAction
            )
        )
    }

    /** Snippet/title evidence from one snapshot (redacted). */
    private fun snippetOf(snap: ScreenSnapshot): String {
        val sensitive = AgentLogic.isPaymentPackage(
            snap.packageName
        ) || snap.elements.any { element ->
            element.isFocused && (element.isPassword ||
                (element.isEditable &&
                    ScreenLogic.isSensitiveLabel(
                        element.toRawNode()
                    )))
        }
        val labels = snap.elements.flatMap { element ->
            listOf(
                element.text, element.contentDesc,
                element.aggregatedLabel
            )
        }.map { SafetyGate.redactSensitiveText(it) }
        return VerifiedContract.snippetFrom(labels, sensitive)
    }

    /**
     * Polls (up to [timeoutMs]) for a verified foreground:
     * expected package (or any changed package), real
     * snippet, package/hash change. Returns
     * (verified, afterPackage, snippet, afterHash).
     * App-chooser packages never verify.
     */
    private suspend fun pollForeground(
        service: ShadowAccessibilityService,
        beforePackage: String,
        beforeHash: String?,
        expectedPackages: Set<String>,
        timeoutMs: Long
    ): PollResult {
        val startedAt = System.currentTimeMillis()
        var last = PollResult(false, "", "", null)
        while (true) {
            val snap = runCatching { service.captureSnapshot() }
                .getOrNull()
            if (snap != null) {
                val hash = ScrollLogic.contentHash(
                    snap.packageName,
                    snap.elements.map { it.toRawNode() }
                )
                val snippet = snippetOf(snap)
                val chooser = snap.packageName.contains(
                    "intentresolver"
                ) || snap.packageName == "android"
                val verdict = if (chooser) {
                    VerifiedContract.FAILED_NO_EFFECT
                } else {
                    VerifiedContract.foregroundVerdict(
                        beforePackage, snap.packageName,
                        expectedPackages, beforeHash, hash, snippet
                    )
                }
                last = PollResult(
                    verdict == VerifiedContract.VERIFIED_SUCCESS,
                    snap.packageName, snippet, hash
                )
                if (last.verified) return last
            }
            if (System.currentTimeMillis() - startedAt >=
                timeoutMs
            ) {
                return last
            }
            delay(FOREGROUND_POLL_MS)
        }
    }

    private data class PollResult(
        val verified: Boolean,
        val afterPackage: String,
        val snippet: String,
        val afterHash: String?
    )

    private suspend fun executeInternal(call: ToolCall): ToolOutcome {
        val planned = LiveProtocol.plannedActionFor(call)
            ?: return LiveProtocol.decideTool(call, null, false)

        // switch_persona_mode (v1.5.27): local-only, both
        // modes, no accessibility, no confirmed argument
        // exists or is read (model cannot self-confirm).
        if (call.name == com.shadow.agent.persona
                .PersonaLogic.SWITCH_TOOL_NAME
        ) {
            val target = com.shadow.agent.persona
                .PersonaLogic.switchToolTarget(call.args)
                ?: return ToolOutcome(
                    ToolDecision.EXECUTE,
                    "switch_persona_mode needs mode=NORMAL " +
                        "or mode=GF; nothing was switched."
                )
            val switched = onSwitchPersonaMode(target)
            return ToolOutcome(
                ToolDecision.EXECUTE,
                if (switched) {
                    "Persona mode switched to " + target.name +
                        ". Session reconnected with the new " +
                        "mode; say nothing more."
                } else {
                    "Already in " + target.name +
                        " mode; nothing changed."
                }
            )
        }

        // Universal SafetyGate verdict for the early/local
        // tools (v1.5.22): study profile, DND, language,
        // web_search, flashcards, OCR, focus stats, pomodoro
        // and settings no longer skip the gate. Argument text
        // is screened too, so a secret cannot leave via a
        // web_search query or be saved into a study profile.
        if (call.name in EARLY_GATED_TOOLS) {
            val snap = runCatching {
                ShadowAccessibilityService.instance
                    ?.captureSnapshot()
            }.getOrNull()
            val verdict = safetyGate.evaluate(
                action = planned,
                target = null,
                packageName = snap?.packageName.orEmpty(),
                screenText = snap?.compactPromptText.orEmpty(),
                strictMode = strictMode()
            )
            val argBlock = safetyGate.draftBlockReason(
                call.args.values.joinToString(" ")
            )
            when {
                verdict.level == RiskLevel.BLOCKED ->
                    return ToolOutcome(
                        ToolDecision.BLOCKED, verdict.reason
                    )
                argBlock != null -> return ToolOutcome(
                    ToolDecision.BLOCKED, argBlock
                )
                verdict.level ==
                    RiskLevel.CONFIRM_REQUIRED &&
                    !ScrollLogic.boolArg(
                        call.args["confirmed"]
                    ) -> {
                    onConfirmationNeeded(verdict.reason)
                    return ToolOutcome(
                        ToolDecision.NEEDS_CONFIRMATION,
                        "Needs the user's confirmation first: " +
                            verdict.reason +
                            ". Ask the user, then retry " +
                            "with confirmed=true on their yes."
                    )
                }
                else -> Unit
            }
        }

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
        // v1.5.19 lock/unlock/sleep: SafetyGate evaluates the
        // planned action only (no keyguard screen text, no
        // credential anywhere in args/planned/result), then
        // the local controller / sleep callback runs. Any
        // argument the model invents (e.g. a PIN) is ignored
        // unread — the stored credential is entered locally.
        if (call.name in LOCK_SLEEP_TOOLS) {
            // unlock_phone is Tier-2 (v1.5.22): confirmation
            // first (tracker-proven, never model-supplied
            // alone), then biometric inside lockSleepTool
            // before any PIN/pattern entry. No phrase-only
            // unlock.
            if (call.name == "unlock_phone" &&
                !ScrollLogic.boolArg(call.args["confirmed"])
            ) {
                onConfirmationNeeded(
                    "Phone unlock karun? Fingerprint/face " +
                        "confirm lagega."
                )
                return ToolOutcome(
                    ToolDecision.NEEDS_CONFIRMATION,
                    "Tier-2: ask the user to confirm phone " +
                        "unlock, then retry unlock_phone " +
                        "with confirmed=true on their yes. " +
                        "Biometric confirmation will still " +
                        "be required before any PIN/pattern " +
                        "entry."
                )
            }
            val verdict = safetyGate.evaluate(
                action = planned,
                target = null,
                packageName = "",
                screenText = "",
                strictMode = strictMode()
            )
            val decision = LiveProtocol.decideTool(
                call, verdict, accessibilityAvailable = true
            )
            if (decision.decision == ToolDecision.BLOCKED ||
                decision.decision ==
                ToolDecision.NEEDS_CONFIRMATION
            ) {
                if (decision.decision ==
                    ToolDecision.NEEDS_CONFIRMATION
                ) {
                    onConfirmationNeeded(verdict.reason)
                }
                return decision
            }
            return lockSleepTool(call)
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
        // v1.5.20 tools: SafetyMatrix.classify
        // (which runs the existing SafetyGate) before any
        // execution inside v1520Tool; confirmed=true satisfies
        // CONFIRM_REQUIRED, BLOCKED never runs.
        if (call.name in V1520_TOOLS) {
            return v1520Tool(call)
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
                (decision0.decision ==
                    ToolDecision.NEEDS_CONFIRMATION &&
                    !ScrollLogic.boolArg(
                        call.args["confirmed"]
                    ))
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
            // v1.5.18 PART4 tools (SafetyGate verdict above
            // already ran via NATIVE_TOOLS).
            "global_action" -> return globalActionTool(call)
            "element_action" -> return elementActionTool(call)
            "gesture" -> return gestureTool(call)
            "device_control" -> return deviceControl(call)
            "toggle_connectivity" -> {
                val kind = VerifiedContract
                    .parseConnectivityKind(call.args["kind"])
                    ?: return contractOutcome(
                        call,
                        VerifiedContract.FAILED_NO_EFFECT,
                        "unknown_connectivity_kind",
                        "toggle_connectivity kind must be wifi, " +
                            "mobile_data, bluetooth, hotspot " +
                            "or location."
                    )
                return toggleConnectivity(call, kind = kind)
            }
            "prepare_email" -> return prepareEmail(call)
            "create_calendar_event" ->
                return createCalendarEvent(call)
        }

        val service = ShadowAccessibilityService.instance
        if (service == null) {
            onAccessibilityNeeded()
            return LiveProtocol.decideTool(call, null, false)
        }

        if (call.name == "get_screen_elements") {
            val snap = service.captureSnapshot()
            // Same privacy block as see_screen (v1.5.22):
            // banking/UPI/payment foreground or a focused
            // password/OTP field never reaches Gemini as
            // element text either.
            val rawNodes = snap.elements.map { it.toRawNode() }
            if (AgentLogic.screenshotBlocked(
                    snap.packageName, rawNodes
                ) || safetyGate.visionBlockReason(
                    packageName = snap.packageName,
                    focusedIsPassword = snap.elements.any {
                        it.isFocused && it.isPassword
                    },
                    focusedSensitiveLabel =
                        snap.elements.any { element ->
                            element.isFocused &&
                                element.isEditable &&
                                ScreenLogic.isSensitiveLabel(
                                    element.toRawNode()
                                )
                        }
                ) != null
            ) {
                return ToolOutcome(
                    ToolDecision.BLOCKED,
                    AgentLogic.SCREENSHOT_BLOCKED_MESSAGE +
                        ": password/OTP field or banking/" +
                        "UPI/payment app is on screen. " +
                        "Screen elements were NOT sent. " +
                        "Do not retry here."
                )
            }
            service.rememberSnapshot(snap)
            expectedPackage = snap.packageName
            return ToolOutcome(
                ToolDecision.EXECUTE,
                // Fresh-observation stamp (v1.5.22): this
                // capture was taken just now from the current
                // foreground package and overrides any earlier
                // screen description in the conversation.
                "FRESH OBSERVATION just now: foreground " +
                    "package=${snap.packageName}. This " +
                    "overrides any earlier screen description; " +
                    "describe only this. Screen elements " +
                    "(tap by index; " +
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
                // Tracker-proven confirmed=true satisfies the
                // verdict; a model self-confirm was already
                // stripped in execute().
                if (!ScrollLogic.boolArg(
                        call.args["confirmed"]
                    )
                ) {
                    onConfirmationNeeded(
                        "${action.describe(target?.text.orEmpty())} — ${verdict.reason}"
                    )
                    return decision
                }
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
            safetyPreApproved =
                !AgentLogic.isPaymentPackage(
                    snapshot.packageName
                )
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
        // v1.5.20 confirmed Tier-2: direct call, notification
        // reply/dismiss, social send/engage, destructive
        // deletes, share, clear/cut-all.
        call.name in V1520_TOOLS &&
            ScrollLogic.boolArg(call.args["confirmed"]) &&
            isV1520Tier2(call) -> true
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
        // Post-action suffixes obey the same privacy block:
        // a tap that lands in a banking/UPI app or on an
        // OTP screen must not leak its elements to Gemini.
        if (AgentLogic.screenshotBlocked(
                snap.packageName, rawNodes
            )
        ) {
            lastSentPackage = snap.packageName
            lastSentElements = emptyList()
            lastSentAtMs = System.currentTimeMillis()
            return "[Screen elements hidden: password/OTP " +
                "field or banking/UPI/payment app is on " +
                "screen. Do not act here.]"
        }
        // Stale-screen guard (v1.5.22): a delta is allowed
        // only against a same-package snapshot captured
        // recently. Package change (user switched apps
        // himself) or an old stamp forces the FULL fresh
        // snapshot, so "no changes" can never describe a
        // screen that is no longer there.
        val deltaUsable =
            com.shadow.agent.accessibility.SnapshotFreshness
                .isUsable(
                    cachedPackage = lastSentPackage,
                    capturedAtMs = lastSentAtMs,
                    foregroundPackage = snap.packageName,
                    nowMs = System.currentTimeMillis()
                )
        val body = (if (deltaUsable) {
            UiSnapshotText.renderDelta(
                lastSentPackage, lastSentElements,
                snap.packageName, rawNodes,
                snap.keyboardOpen, snap.keyboardTopNorm
            )
        } else {
            null
        }) ?: UiSnapshotText.renderFull(
            snap.packageName, rawNodes,
            snap.keyboardOpen, snap.keyboardTopNorm,
            snap.isDismissiblePopup
        )
        lastSentPackage = snap.packageName
        lastSentElements = rawNodes
        lastSentAtMs = System.currentTimeMillis()
        return SafetyGate.redactSensitiveText(body)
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
            // Fresh-observation stamp (v1.5.22), as in
            // get_screen_elements: overrides earlier context.
            "FRESH OBSERVATION just now: foreground " +
                "package=${snap.packageName}. This overrides " +
                "any earlier screen description; describe " +
                "only this. Screenshot sent (${jpeg.size} " +
                "bytes JPEG). Read it " +
                "visually, then act with tap_element index if an " +
                "element matches, else tap_coordinates (0..1000)."
        )
    }

    /** Fuzzy open_app with candidate names on close ties. */
    private suspend fun openApp(
        call: ToolCall,
        service: ShadowAccessibilityService
    ): ToolOutcome = launchApp(
        call = call,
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
        call = call,
        name = LiveProtocol.appNameArg(call),
        service = ShadowAccessibilityService.instance,
        waitForForeground = true,
        retryTool = "open_app_and_wait"
    )

    /**
     * PART2: BOTH open_app and open_app_and_wait verify the
     * target package really is foreground (poll up to
     * [OPEN_APP_WAIT_MS]) with a real snippet before
     * VERIFIED_SUCCESS. Without accessibility the launch
     * still happens but the contract is PERMISSION_MISSING
     * (launched, foreground unverified) — never claimed.
     */
    private suspend fun launchApp(
        call: ToolCall,
        name: String,
        service: ShadowAccessibilityService?,
        waitForForeground: Boolean,
        retryTool: String
    ): ToolOutcome {
        val resolver = AppLauncherResolver(appContext)
        val candidates = resolver.candidates(name)
        return when {
            candidates.isEmpty() -> contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "app_not_found",
                "No installed app matches \"$name\". " +
                    "Ask the user for the exact app name."
            )
            candidates.size > 1 -> contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "app_ambiguous",
                "Multiple close matches for \"$name\": " +
                    candidates.joinToString(", ") { it.label } +
                    ". Pick the right one with $retryTool again " +
                    "using its exact name, or ask the user."
            )
            else -> {
                val app = candidates.first()
                expectedPackage = app.packageName
                val beforeSnap = runCatching {
                    service?.captureSnapshot()
                }.getOrNull()
                val beforeHash = beforeSnap?.let { snap ->
                    ScrollLogic.contentHash(
                        snap.packageName,
                        snap.elements.map { it.toRawNode() }
                    )
                }
                if (!resolver.launch(app)) {
                    return contractOutcome(
                        call, VerifiedContract.FAILED_NO_EFFECT,
                        "launch_refused",
                        "Failed: could not open ${app.label}"
                    )
                }
                if (service == null) {
                    delay(OPEN_APP_SETTLE_MS)
                    return contractOutcome(
                        call, VerifiedContract.PERMISSION_MISSING,
                        "launched_but_foreground_unverified_" +
                            "accessibility_off",
                        "Launched ${app.label}, but foreground " +
                            "is unverified because Accessibility " +
                            "is off. Do not claim it is open; " +
                            "ask the user to enable Nova " +
                            "Accessibility for screen control.",
                        permissionSettingsAction =
                            "android.settings." +
                                "ACCESSIBILITY_SETTINGS"
                    )
                }
                val startedAt = System.currentTimeMillis()
                val poll = pollForeground(
                    service = service,
                    beforePackage =
                        beforeSnap?.packageName.orEmpty(),
                    beforeHash = beforeHash,
                    expectedPackages = setOf(app.packageName),
                    timeoutMs = OPEN_APP_WAIT_MS
                )
                val waitedMs =
                    System.currentTimeMillis() - startedAt
                val suffix = screenSuffix(service)
                if (poll.verified) {
                    contractOutcome(
                        call, VerifiedContract.VERIFIED_SUCCESS,
                        "",
                        "Done: opened ${app.label}, foreground " +
                            "verified after ${waitedMs}ms" +
                            (if (waitForForeground) {
                                " (snapshot included)."
                            } else {
                                "."
                            }) + suffix,
                        screenChanged = true
                    )
                } else {
                    contractOutcome(
                        call, VerifiedContract.FAILED_NO_EFFECT,
                        "foreground_not_verified: " +
                            "activePackage=${poll.afterPackage}",
                        "Opened ${app.label} but foreground is " +
                            "\"${poll.afterPackage}\" after " +
                            "${waitedMs}ms (still loading or " +
                            "another app is on top). Do not " +
                            "claim it is ready." + suffix,
                        screenChanged = false
                    )
                }
            }
        }
    }

    /**
     * Native system shortcuts (flashlight/volume/global),
     * PART2-verified: torch by TorchCallback state, volume
     * by level readback, globals by screen-hash change.
     */
    private suspend fun systemAction(call: ToolCall): ToolOutcome {
        val action = AgentLogic.parseSystemAction(call.args["action"])
            ?: return contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "unknown_system_action",
                "Unknown system_action. Use: " +
                    AgentLogic.SYSTEM_ACTIONS.joinToString(", ")
            )
        return when (action) {
            "flashlight_on", "flashlight_off" -> {
                val on = action == "flashlight_on"
                val done = setTorchVerified(on)
                contractOutcome(
                    call,
                    if (done) {
                        VerifiedContract.VERIFIED_SUCCESS
                    } else {
                        VerifiedContract.FAILED_NO_EFFECT
                    },
                    if (done) "" else "torch_state_not_verified",
                    if (done) {
                        "Done: $action (torch state verified)"
                    } else {
                        "Failed: $action (torch state did not " +
                            "verify; do not claim it changed)"
                    }
                )
            }
            "volume_up", "volume_down", "mute" -> {
                val (done, detail) = adjustVolumeVerified(
                    action, AudioManager.STREAM_MUSIC, "music"
                )
                contractOutcome(
                    call,
                    if (done) {
                        VerifiedContract.VERIFIED_SUCCESS
                    } else {
                        VerifiedContract.FAILED_NO_EFFECT
                    },
                    if (done) "" else "volume_not_changed",
                    detail
                )
            }
            else -> globalActionInternal(call, action)
        }
    }

    /** Last torch state seen via TorchCallback (null=unknown). */
    @Volatile
    private var torchState: Boolean? = null
    @Volatile
    private var torchCallbackRegistered = false

    /**
     * Flashlight with real state verification: registers one
     * TorchCallback, sets the mode, and waits for the
     * callback to report the requested state (already in
     * that state verifies immediately from the last
     * callback). No callback within 900 ms = not verified.
     */
    private suspend fun setTorchVerified(on: Boolean): Boolean {
        if (torchState == on) return true
        val manager = runCatching {
            appContext.getSystemService(
                Context.CAMERA_SERVICE
            ) as CameraManager
        }.getOrNull() ?: return false
        val cameraId = runCatching {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(
                    android.hardware.camera2.CameraCharacteristics
                        .FLASH_INFO_AVAILABLE
                ) == true
            }
        }.getOrNull() ?: return false
        if (!torchCallbackRegistered) {
            torchCallbackRegistered = true
            runCatching {
                manager.registerTorchCallback(
                    object : CameraManager.TorchCallback() {
                        override fun onTorchModeChanged(
                            id: String,
                            enabled: Boolean
                        ) {
                            if (id == cameraId) {
                                torchState = enabled
                            }
                        }
                    },
                    android.os.Handler(
                        android.os.Looper.getMainLooper()
                    )
                )
            }
        }
        val set = runCatching {
            manager.setTorchMode(cameraId, on); true
        }.getOrDefault(false)
        if (!set) return false
        val deadline = System.currentTimeMillis() + 900L
        while (System.currentTimeMillis() < deadline) {
            if (torchState == on) return true
            delay(50L)
        }
        return torchState == on
    }

    /**
     * Volume adjust with level readback: true only when the
     * stream level (or mute state) actually changed. At the
     * max/min limit an up/down that changes nothing is an
     * honest FAILED_NO_EFFECT, not a claimed success.
     */
    private fun adjustVolumeVerified(
        action: String,
        stream: Int,
        streamName: String
    ): Pair<Boolean, String> = runCatching {
        val audio = appContext.getSystemService(
            Context.AUDIO_SERVICE
        ) as AudioManager
        val before = audio.getStreamVolume(stream)
        val beforeMuted = runCatching {
            audio.isStreamMute(stream)
        }.getOrDefault(false)
        when (action) {
            "volume_up" -> audio.adjustStreamVolume(
                stream, AudioManager.ADJUST_RAISE,
                AudioManager.FLAG_SHOW_UI
            )
            "volume_down" -> audio.adjustStreamVolume(
                stream, AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI
            )
            "unmute" -> audio.adjustStreamVolume(
                stream, AudioManager.ADJUST_UNMUTE,
                AudioManager.FLAG_SHOW_UI
            )
            else -> audio.adjustStreamVolume(
                stream, AudioManager.ADJUST_MUTE,
                AudioManager.FLAG_SHOW_UI
            )
        }
        val after = audio.getStreamVolume(stream)
        val afterMuted = runCatching {
            audio.isStreamMute(stream)
        }.getOrDefault(false)
        val max = audio.getStreamMaxVolume(stream)
        val changed = after != before || afterMuted != beforeMuted
        val detail = if (changed) {
            "Done: $action $streamName volume verified " +
                "at $after/$max" +
                if (afterMuted) " (muted)" else ""
        } else {
            "Failed: $action $streamName volume did not " +
                "change (already at $after/$max" +
                (if (afterMuted) ", muted" else "") +
                "); do not claim it changed."
        }
        changed to detail
    }.getOrDefault(false to "Failed: volume control refused.")

    private fun streamConstant(streamName: String): Int =
        when (streamName) {
            "ring" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification" -> AudioManager.STREAM_NOTIFICATION
            "call" -> AudioManager.STREAM_VOICE_CALL
            "system" -> AudioManager.STREAM_SYSTEM
            else -> AudioManager.STREAM_MUSIC
        }

    // ---- v1.5.18 PART4 tool bodies ------------------------------

    /**
     * lock_phone / unlock_phone / nova_sleep bodies
     * (v1.5.19). Verified by KeyguardManager inside the
     * controller; BLOCKED_BY_OS_SECURITY / NO_CREDENTIAL /
     * RATE_LIMITED stay visible in errorReason + message.
     */
    private suspend fun lockSleepTool(
        call: ToolCall
    ): ToolOutcome {
        if (call.name == "nova_sleep") {
            return contractOutcome(
                call, VerifiedContract.VERIFIED_SUCCESS, "",
                onNovaSleep(),
                includeEvidence = false
            )
        }
        val result = if (call.name == "lock_phone") {
            phoneLockController.lock()
        } else {
            // Owner gate BEFORE credential read/entry,
            // always — not only when the opt-in biometric
            // lock is on.
            phoneLockController.unlock {
                biometricGate("Phone unlock confirm karo")
            }
        }
        val status = when {
            result.verified -> VerifiedContract.VERIFIED_SUCCESS
            result.status ==
                com.shadow.agent.security.LockStatus
                    .ACCESSIBILITY_OFF ||
                result.status ==
                com.shadow.agent.security.LockStatus
                    .NO_CREDENTIAL ||
                result.status ==
                com.shadow.agent.security.LockStatus
                    .OWNER_AUTH_REQUIRED ->
                VerifiedContract.PERMISSION_MISSING
            else -> VerifiedContract.FAILED_NO_EFFECT
        }
        if (result.status ==
            com.shadow.agent.security.LockStatus.ACCESSIBILITY_OFF
        ) {
            onAccessibilityNeeded()
        }
        return contractOutcome(
            call, status,
            if (result.verified) "" else result.status.name,
            result.message,
            screenChanged = result.verified,
            permissionSettingsAction = when (result.status) {
                com.shadow.agent.security.LockStatus
                    .ACCESSIBILITY_OFF ->
                    "android.settings.ACCESSIBILITY_SETTINGS"
                else -> null
            },
            includeEvidence = false
        )
    }

    /** global_action tool (see ActionExecutor.globalAction). */
    private suspend fun globalActionTool(
        call: ToolCall
    ): ToolOutcome {
        val action = VerifiedContract
            .parseGlobalAction(call.args["action"])
            ?: return contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "unknown_global_action",
                "global_action action must be one of: " +
                    VerifiedContract.GLOBAL_ACTIONS
                        .joinToString(", ")
            )
        return globalActionInternal(call, action)
    }

    /**
     * Shared global-action path (system_action + global_
     * action): pre-flight accessibility + API level, perform,
     * settle, hash-verify. Dismissing an already-closed
     * shade / locking an already-locked phone changes
     * nothing and honestly reports FAILED_NO_EFFECT.
     */
    private suspend fun globalActionInternal(
        call: ToolCall,
        action: String
    ): ToolOutcome {
        val minSdk = VerifiedContract.globalActionMinSdk(action)
        if (minSdk != null && Build.VERSION.SDK_INT < minSdk) {
            return contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "api_level_too_old: $action needs API $minSdk+, " +
                    "phone is API ${Build.VERSION.SDK_INT}",
                "$action needs Android API $minSdk or newer; " +
                    "this phone is API ${Build.VERSION.SDK_INT}."
            )
        }
        val service = ShadowAccessibilityService.instance
            ?: run {
                onAccessibilityNeeded()
                return contractOutcome(
                    call, VerifiedContract.PERMISSION_MISSING,
                    "accessibility_service_off",
                    "Accessibility is off, so $action cannot " +
                        "run. Ask the user to enable Nova " +
                        "Accessibility, then retry.",
                    permissionSettingsAction =
                        "android.settings.ACCESSIBILITY_SETTINGS"
                )
            }
        val beforeSnap = service.captureSnapshot()
        val beforeHash = ScrollLogic.contentHash(
            beforeSnap.packageName,
            beforeSnap.elements.map { it.toRawNode() }
        )
        val performed = service.actionExecutor.globalAction(action)
        if (!performed) {
            return contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "global_action_refused",
                "Failed: $action (the device refused the " +
                    "global action)."
            )
        }
        val afterSnap = runCatching {
            service.actionExecutor.waitForSettle()
        }.getOrDefault(service.captureSnapshot())
        val afterHash = ScrollLogic.contentHash(
            afterSnap.packageName,
            afterSnap.elements.map { it.toRawNode() }
        )
        val changed = beforeHash != afterHash ||
            beforeSnap.packageName != afterSnap.packageName
        return contractOutcome(
            call,
            if (changed) {
                VerifiedContract.VERIFIED_SUCCESS
            } else {
                VerifiedContract.FAILED_NO_EFFECT
            },
            if (changed) {
                ""
            } else {
                VerifiedContract.NO_EFFECT_REASON
            },
            if (changed) {
                "Done: $action (screen change verified)"
            } else {
                "Failed: $action produced no screen change " +
                    "(${VerifiedContract.NO_EFFECT_REASON}); " +
                    "it may already have been in that state. " +
                    "Do not claim it changed."
            },
            screenChanged = changed
        )
    }

    /** element_action tool (see ActionExecutor.elementAction). */
    private suspend fun elementActionTool(
        call: ToolCall
    ): ToolOutcome {
        val service = ShadowAccessibilityService.instance
            ?: run {
                onAccessibilityNeeded()
                return contractOutcome(
                    call, VerifiedContract.PERMISSION_MISSING,
                    "accessibility_service_off",
                    "Accessibility is off, so element_action " +
                        "cannot run. Ask the user to enable " +
                        "Nova Accessibility, then retry.",
                    permissionSettingsAction =
                        "android.settings.ACCESSIBILITY_SETTINGS"
                )
            }
        val result = service.actionExecutor.elementAction(
            action = call.args["action"].orEmpty(),
            index = AgentLogic.parseIndex(call.args["index"]),
            query = call.args["query"]
                ?: call.args["text_or_id"],
            valuePercent = call.args["valuePercent"]
                ?.toDoubleOrNull()?.toInt()
        )
        val suffix = if (result.succeeded) {
            screenSuffix(service)
        } else {
            ""
        }
        return tapResultOutcome(call, result, suffix)
    }

    /** gesture tool (see ActionExecutor.gestureAction). */
    private suspend fun gestureTool(call: ToolCall): ToolOutcome {
        val service = ShadowAccessibilityService.instance
            ?: run {
                onAccessibilityNeeded()
                return contractOutcome(
                    call, VerifiedContract.PERMISSION_MISSING,
                    "accessibility_service_off",
                    "Accessibility is off, so gesture cannot " +
                        "run. Ask the user to enable Nova " +
                        "Accessibility, then retry.",
                    permissionSettingsAction =
                        "android.settings.ACCESSIBILITY_SETTINGS"
                )
            }
        val result = service.actionExecutor.gestureAction(
            action = call.args["action"].orEmpty(),
            x1 = AgentLogic.parseNorm(call.args["x1"]),
            y1 = AgentLogic.parseNorm(call.args["y1"]),
            x2 = AgentLogic.parseNorm(call.args["x2"]),
            y2 = AgentLogic.parseNorm(call.args["y2"]),
            durationMs = call.args["durationMs"]
                ?.toDoubleOrNull()?.toLong() ?: 400L
        )
        val suffix = if (result.succeeded) {
            screenSuffix(service)
        } else {
            ""
        }
        return tapResultOutcome(call, result, suffix)
    }

    /** TapResult -> contract (BLOCKED keeps its decision). */
    private fun tapResultOutcome(
        call: ToolCall,
        result: com.shadow.agent.accessibility.TapResult,
        suffix: String = ""
    ): ToolOutcome = when {
        result.status == "BLOCKED" -> contractOutcome(
            call, VerifiedContract.BLOCKED_BY_SAFETY_GATE,
            result.detail.ifBlank { "blocked by SafetyGate" },
            "Blocked by SafetyGate: ${result.detail}. " +
                "Do not retry this on a password/OTP or " +
                "banking/UPI/payment screen.",
            decision = ToolDecision.BLOCKED,
            screenChanged = false
        )
        result.succeeded -> contractOutcome(
            call, VerifiedContract.VERIFIED_SUCCESS, "",
            "Done: ${describe(call)} (verified: " +
                "${result.status} ${result.detail})" + suffix,
            screenChanged = result.screenChanged ?: true
        )
        else -> contractOutcome(
            call, VerifiedContract.FAILED_NO_EFFECT,
            if (result.status ==
                ReliabilityLogic.NO_EFFECT
            ) {
                VerifiedContract.NO_EFFECT_REASON
            } else {
                result.status.lowercase()
            },
            "Failed: ${describe(call)} status=" +
                "${result.status} ${result.detail}",
            screenChanged = result.screenChanged ?: false
        )
    }

    /**
     * device_control: volume streams / brightness /
     * auto-rotate / flashlight, each verified by state
     * readback. Brightness + auto-rotate pre-flight the
     * WRITE_SETTINGS grant: without it, PERMISSION_MISSING
     * and the Modify-system-settings page opens (deep link)
     * for the user's one grant.
     */
    private suspend fun deviceControl(call: ToolCall): ToolOutcome {
        val action = call.args["action"]?.lowercase()?.trim()
            ?.replace(' ', '_')?.replace('-', '_').orEmpty()
        val streamName = VerifiedContract
            .parseVolumeStream(call.args["stream"]) ?: "music"
        val stream = streamConstant(streamName)
        fun failed(reason: String, detail: String) =
            contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                reason, detail
            )
        fun verified(detail: String) = contractOutcome(
            call, VerifiedContract.VERIFIED_SUCCESS, "", detail
        )
        return when (action) {
            "flashlight_on", "flashlight_off" -> {
                val on = action == "flashlight_on"
                if (setTorchVerified(on)) {
                    verified(
                        "Done: $action (torch state verified)"
                    )
                } else {
                    failed(
                        "torch_state_not_verified",
                        "Failed: $action (torch state did not " +
                            "verify; do not claim it changed)"
                    )
                }
            }
            "volume_up", "volume_down", "mute", "unmute" -> {
                val (done, detail) = adjustVolumeVerified(
                    action, stream, streamName
                )
                if (done) verified(detail) else {
                    failed("volume_not_changed", detail)
                }
            }
            "set_volume" -> {
                val percent = call.args["levelPercent"]
                    ?.toDoubleOrNull()?.toInt()
                    ?: return failed(
                        "missing_level_percent",
                        "set_volume needs levelPercent 0..100."
                    )
                runCatching {
                    val audio = appContext.getSystemService(
                        Context.AUDIO_SERVICE
                    ) as AudioManager
                    val max = audio.getStreamMaxVolume(stream)
                    val target = VerifiedContract
                        .percentToVolumeIndex(percent, max)
                    audio.setStreamVolume(
                        stream, target, AudioManager.FLAG_SHOW_UI
                    )
                    val readback = audio.getStreamVolume(stream)
                    if (readback == target) {
                        verified(
                            "Done: $streamName volume verified " +
                                "at $readback/$max " +
                                "(${percent.coerceIn(0, 100)}%)"
                        )
                    } else {
                        failed(
                            "volume_readback_mismatch",
                            "Failed: $streamName volume wanted " +
                                "$target/$max but read back " +
                                "$readback/$max; do not claim " +
                                "the requested level."
                        )
                    }
                }.getOrElse {
                    failed(
                        "volume_control_refused",
                        "Failed: set_volume was refused."
                    )
                }
            }
            "set_brightness", "auto_rotate" -> {
                if (!Settings.System.canWrite(appContext)) {
                    // Deep-link intent to the one grant page.
                    runCatching {
                        appContext.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                Uri.parse(
                                    "package:" +
                                        appContext.packageName
                                )
                            ).addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK
                            )
                        )
                    }
                    return contractOutcome(
                        call,
                        VerifiedContract.PERMISSION_MISSING,
                        "write_settings_grant_missing",
                        "Brightness/auto-rotate need the " +
                            "'Modify system settings' grant " +
                            "for Nova. That Settings page is " +
                            "open: ask the user to allow it, " +
                            "then retry device_control. Do " +
                            "not claim the setting changed.",
                        permissionSettingsAction =
                            "android.settings.action." +
                                "MANAGE_WRITE_SETTINGS"
                    )
                }
                if (action == "set_brightness") {
                    val percent = call.args["levelPercent"]
                        ?.toDoubleOrNull()?.toInt()
                        ?: return failed(
                            "missing_level_percent",
                            "set_brightness needs " +
                                "levelPercent 0..100."
                        )
                    val value = VerifiedContract
                        .percentToBrightness(percent)
                    val done = runCatching {
                        Settings.System.putInt(
                            appContext.contentResolver,
                            Settings.System
                                .SCREEN_BRIGHTNESS_MODE,
                            Settings.System
                                .SCREEN_BRIGHTNESS_MODE_MANUAL
                        )
                        Settings.System.putInt(
                            appContext.contentResolver,
                            Settings.System.SCREEN_BRIGHTNESS,
                            value
                        )
                        Settings.System.getInt(
                            appContext.contentResolver,
                            Settings.System.SCREEN_BRIGHTNESS
                        ) == value
                    }.getOrDefault(false)
                    if (done) {
                        verified(
                            "Done: brightness verified at " +
                                "${percent.coerceIn(0, 100)}% " +
                                "(value $value/255, manual mode)"
                        )
                    } else {
                        failed(
                            "brightness_readback_mismatch",
                            "Failed: brightness did not " +
                                "verify by readback."
                        )
                    }
                } else {
                    val enable = ScrollLogic.boolArg(
                        call.args["enable"]
                    )
                    val value = if (enable) 1 else 0
                    val done = runCatching {
                        Settings.System.putInt(
                            appContext.contentResolver,
                            Settings.System.ACCELEROMETER_ROTATION,
                            value
                        )
                        Settings.System.getInt(
                            appContext.contentResolver,
                            Settings.System.ACCELEROMETER_ROTATION
                        ) == value
                    }.getOrDefault(false)
                    if (done) {
                        verified(
                            "Done: auto-rotate verified " +
                                (if (enable) "ON" else "OFF")
                        )
                    } else {
                        failed(
                            "auto_rotate_readback_mismatch",
                            "Failed: auto-rotate did not " +
                                "verify by readback."
                        )
                    }
                }
            }
            else -> failed(
                "unknown_device_action",
                "device_control action must be set_volume, " +
                    "volume_up, volume_down, mute, unmute, " +
                    "set_brightness, auto_rotate, " +
                    "flashlight_on or flashlight_off."
            )
        }
    }

    /**
     * prepare_email: draft-only composer (ACTION_SENDTO
     * mailto), SafetyGate draft block, foreground-verified.
     * Never sends.
     */
    private suspend fun prepareEmail(call: ToolCall): ToolOutcome {
        val to = call.args["to"].orEmpty().trim()
        val subject = call.args["subject"].orEmpty()
        val body = call.args["body"].orEmpty()
        if (!VerifiedContract.validEmailAddress(to)) {
            return contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "invalid_email_address",
                "prepare_email needs a valid recipient email."
            )
        }
        safetyGate.draftBlockReason("$subject $body")?.let {
            return contractOutcome(
                call, VerifiedContract.BLOCKED_BY_SAFETY_GATE,
                it,
                "Blocked by SafetyGate: $it. The email " +
                    "draft was not opened.",
                decision = ToolDecision.BLOCKED
            )
        }
        val intent = Intent(
            Intent.ACTION_SENDTO, Uri.parse("mailto:$to")
        ).putExtra(Intent.EXTRA_SUBJECT, subject)
            .putExtra(Intent.EXTRA_TEXT, body)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return launchDraftVerified(
            call, intent,
            "Done: email draft prepared for $to. It has NOT " +
                "been sent — the user taps send themselves.",
            "email composer"
        )
    }

    /**
     * create_calendar_event: draft-only editor
     * (ACTION_INSERT), SafetyGate draft block, foreground-
     * verified. Never saves silently.
     */
    private suspend fun createCalendarEvent(
        call: ToolCall
    ): ToolOutcome {
        val title = call.args["title"].orEmpty().trim()
        val description = call.args["description"].orEmpty()
        val location = call.args["location"].orEmpty()
        if (title.isEmpty()) {
            return contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "missing_title",
                "create_calendar_event needs a title."
            )
        }
        safetyGate.draftBlockReason(
            "$title $description $location"
        )?.let {
            return contractOutcome(
                call, VerifiedContract.BLOCKED_BY_SAFETY_GATE,
                it,
                "Blocked by SafetyGate: $it. The calendar " +
                    "draft was not opened.",
                decision = ToolDecision.BLOCKED
            )
        }
        val begin = VerifiedContract.calendarBeginMillis(
            call.args["beginIso"],
            java.time.ZoneId.systemDefault().id
        ) ?: return contractOutcome(
            call, VerifiedContract.FAILED_NO_EFFECT,
            "invalid_begin_time",
            "create_calendar_event needs beginIso like " +
                "2026-12-31T10:00 (local time)."
        )
        val durationMinutes = (call.args["durationMinutes"]
            ?.toDoubleOrNull()?.toInt() ?: 60).coerceIn(1, 10_080)
        val intent = Intent(Intent.ACTION_INSERT)
            .setData(
                android.provider.CalendarContract.Events.CONTENT_URI
            )
            .putExtra(
                android.provider.CalendarContract.Events.TITLE,
                title
            )
            .putExtra(
                android.provider.CalendarContract
                    .EXTRA_EVENT_BEGIN_TIME, begin
            )
            .putExtra(
                android.provider.CalendarContract
                    .EXTRA_EVENT_END_TIME,
                begin + durationMinutes * 60_000L
            )
            .putExtra(
                android.provider.CalendarContract.Events.DESCRIPTION,
                description
            )
            .putExtra(
                android.provider.CalendarContract.Events.EVENT_LOCATION,
                location
            )
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return launchDraftVerified(
            call, intent,
            "Done: calendar draft editor opened for " +
                "\"$title\". It has NOT been saved — the " +
                "user taps Save themselves. Do not claim " +
                "the event is created.",
            "calendar editor"
        )
    }

    /**
     * Launches a draft intent and foreground-verifies it
     * (poll up to 1800 ms). Without accessibility:
     * PERMISSION_MISSING, launched but unverified.
     */
    private suspend fun launchDraftVerified(
        call: ToolCall,
        intent: Intent,
        successDetail: String,
        what: String
    ): ToolOutcome {
        val service = ShadowAccessibilityService.instance
        val beforeSnap = runCatching {
            service?.captureSnapshot()
        }.getOrNull()
        val beforeHash = beforeSnap?.let { snap ->
            ScrollLogic.contentHash(
                snap.packageName,
                snap.elements.map { it.toRawNode() }
            )
        }
        val launched = runCatching {
            appContext.startActivity(intent); true
        }.getOrDefault(false)
        if (!launched) {
            return contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "no_handler_app",
                "Failed: no $what app could be opened."
            )
        }
        if (service == null) {
            delay(OPEN_APP_SETTLE_MS)
            return contractOutcome(
                call, VerifiedContract.PERMISSION_MISSING,
                "launched_but_foreground_unverified_" +
                    "accessibility_off",
                "Launched the $what, but it is unverified " +
                    "because Accessibility is off. Do not " +
                    "claim it opened; ask the user to enable " +
                    "Nova Accessibility.",
                permissionSettingsAction =
                    "android.settings.ACCESSIBILITY_SETTINGS"
            )
        }
        val poll = pollForeground(
            service = service,
            beforePackage = beforeSnap?.packageName.orEmpty(),
            beforeHash = beforeHash,
            expectedPackages = emptySet(),
            timeoutMs = OPEN_URL_SETTLE_MS
        )
        return if (poll.verified &&
            poll.afterPackage != appContext.packageName
        ) {
            contractOutcome(
                call, VerifiedContract.VERIFIED_SUCCESS, "",
                successDetail, screenChanged = true
            )
        } else {
            contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "foreground_not_verified: " +
                    "activePackage=${poll.afterPackage}",
                "Launched the $what but could not verify " +
                    "it in the foreground " +
                    "(activePackage=${poll.afterPackage}). " +
                    "Do not claim it opened.",
                screenChanged = false
            )
        }
    }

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

    /**
     * PART2 open_url: normalize to https (bare domain and
     * http upgraded, other schemes refused), ACTION_VIEW
     * with NEW_TASK, settle/poll up to 1800 ms, and verify
     * the foreground really changed to a browser/target app
     * with a real title/snippet. Anything else (chooser,
     * same screen, blank snippet, snippet that is only the
     * host) is FAILED_NO_EFFECT; without accessibility it
     * is PERMISSION_MISSING (launched, unverified). The
     * model may describe only verifiedScreenSnippet.
     */
    private suspend fun openUrl(call: ToolCall): ToolOutcome {
        val url = VerifiedContract.normalizeUrl(call.args["url"])
            ?: return contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "invalid_or_blocked_url",
                "open_url only opens http/https URLs or bare " +
                    "domains (normalized to https); other " +
                    "schemes are refused."
            )
        val service = ShadowAccessibilityService.instance
        val beforeSnap = runCatching {
            service?.captureSnapshot()
        }.getOrNull()
        val beforeHash = beforeSnap?.let { snap ->
            ScrollLogic.contentHash(
                snap.packageName,
                snap.elements.map { it.toRawNode() }
            )
        }
        val launched = runCatching {
            appContext.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
        if (!launched) {
            return contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                "no_browser_or_handler",
                "Could not open $url (no browser/handler app)."
            )
        }
        if (service == null) {
            delay(OPEN_APP_SETTLE_MS)
            return contractOutcome(
                call, VerifiedContract.PERMISSION_MISSING,
                "launched_but_foreground_unverified_" +
                    "accessibility_off",
                "Launched $url, but the opened page is " +
                    "unverified because Accessibility is off. " +
                    "Do not claim the page opened or describe " +
                    "its content; ask the user to enable Nova " +
                    "Accessibility.",
                permissionSettingsAction =
                    "android.settings.ACCESSIBILITY_SETTINGS"
            )
        }
        val poll = pollForeground(
            service = service,
            beforePackage = beforeSnap?.packageName.orEmpty(),
            beforeHash = beforeHash,
            // Any changed non-chooser package is the
            // browser/deep-link target; activePackage in the
            // contract names it exactly.
            expectedPackages = emptySet(),
            timeoutMs = OPEN_URL_SETTLE_MS
        )
        // Snippet must be real page text, not only the host
        // in the address bar.
        val host = VerifiedContract.hostOf(url)
        val snippetBeyondHost = poll.snippet.lowercase()
            .replace(host, " ")
            .replace("www.", " ")
            .filter { it.isLetterOrDigit() }
        val verified = poll.verified &&
            snippetBeyondHost.length >= 3 &&
            poll.afterPackage != appContext.packageName
        return if (verified) {
            expectedPackage = poll.afterPackage
            contractOutcome(
                call, VerifiedContract.VERIFIED_SUCCESS, "",
                "Done: opened $url in ${poll.afterPackage}. " +
                    "Describe only verifiedScreenSnippet; " +
                    "call get_screen_elements or see_screen " +
                    "for more of the page.",
                screenChanged = true
            )
        } else {
            contractOutcome(
                call, VerifiedContract.FAILED_NO_EFFECT,
                if (poll.afterPackage.contains("intentresolver")) {
                    "app_chooser_opened_user_must_pick_browser"
                } else {
                    "foreground_not_verified: " +
                        "activePackage=${poll.afterPackage}"
                },
                "Launched $url but could not verify a " +
                    "browser/target page with a real title " +
                    "within ${OPEN_URL_SETTLE_MS}ms " +
                    "(activePackage=${poll.afterPackage}). " +
                    "Do not claim the page opened and do not " +
                    "describe its content. Retry once with " +
                    "web_search or get_screen_elements, or " +
                    "tell the user honestly.",
                screenChanged = false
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
     * Connectivity toggles (wifi / mobile_data / bluetooth /
     * hotspot / location; Android 10+ no silent toggle):
     * Quick Settings tile -> inspect isChecked/stateDescription ->
     * tap only when state != enable -> verify. Fallbacks:
     * system panel / TetherSettings / wireless settings with
     * indexed switch tap + verify. Never claims success
     * without a verified state; panel-only fallback is
     * honest (wrapper: FAILED_NO_EFFECT / PERMISSION_MISSING
     * when accessibility is off).
     */
    /** Panel/settings fallback per connectivity kind. */
    private fun connectivityFallback(kind: String): Boolean =
        when (kind) {
            "hotspot" -> ReliabilityLogic.hotspotFallbacks()
                .any { launchSpec(it) }
            "wifi" -> ReliabilityLogic.systemPanel(
                "wifi", Build.VERSION.SDK_INT
            )?.let { launchSpec(it) } ?: false
            "bluetooth" -> ReliabilityLogic.systemPanel(
                "bluetooth", Build.VERSION.SDK_INT
            )?.let { launchSpec(it) } ?: false
            "location" -> ReliabilityLogic.systemPanel(
                "location", Build.VERSION.SDK_INT
            )?.let { launchSpec(it) } ?: false
            else -> launchSpec(
                ReliabilityLogic.mobileDataFallback(
                    Build.VERSION.SDK_INT
                )
            )
        }

    private suspend fun toggleConnectivity(
        call: ToolCall,
        kind: String
    ): ToolOutcome {
        val enable = ScrollLogic.boolArg(call.args["enable"])
        val label = VerifiedContract.connectivityLabel(kind)
        val service = ShadowAccessibilityService.instance
        if (service == null) {
            onAccessibilityNeeded()
            val fallback = connectivityFallback(kind)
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
        val opened = connectivityFallback(kind)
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
                (if (n.hasReplyAction) " | reply available" else "") +
                if (n.isClearable) " | dismissible" else ""
        }
        return ToolOutcome(
            ToolDecision.EXECUTE,
            "Active notifications (sensitive text redacted):\n" + body
        )
    }

    private fun replyNotification(call: ToolCall): ToolOutcome {
        val dismiss = call.args["action"]
            ?.trim()?.lowercase() == "dismiss"
        if (!ScrollLogic.boolArg(call.args["confirmed"])) {
            onConfirmationNeeded(
                if (dismiss) {
                    "Notification dismiss karun?"
                } else {
                    "Notification reply bhejun? " +
                        call.args["text"].orEmpty()
                }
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
        if (dismiss) {
            val dismissed = service.dismissByIndex(index)
            return ToolOutcome(
                ToolDecision.EXECUTE,
                if (dismissed) {
                    "Done: notification dismissed (verified gone)."
                } else {
                    "Dismiss failed (stale index, or the " +
                        "notification is ongoing/OS-protected " +
                        "and not clearable). Do not claim it " +
                        "was dismissed."
                }
            )
        }
        val replyText = call.args["text"].orEmpty()
        if (replyText.isBlank()) {
            return ToolOutcome(
                ToolDecision.EXECUTE,
                "reply_notification needs exact reply text " +
                    "(or action=dismiss)."
            )
        }
        val ok = service.replyByIndex(index, replyText)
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
            // Routine steps get the same guards as top-level
            // calls (v1.5.22): emergency latch, confirmation
            // provenance stripping, pending-ask recording.
            // A stored routine can never smuggle a
            // confirmed=true or run during an emergency stop.
            if (emergencyLatch.isStopped()) {
                results += step.tool +
                    ": stopped by the user (emergency stop)"
                break
            }
            val stepCall = sanitizeConfirmation(
                ToolCall(step.tool, step.tool, args)
            )
            val outcome = executeInternal(stepCall)
            if (outcome.decision ==
                ToolDecision.NEEDS_CONFIRMATION
            ) {
                confirmationTracker.recordPending(
                    confirmationTracker.fingerprint(
                        stepCall.name, stepCall.args
                    ),
                    System.currentTimeMillis()
                )
            }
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
                else -> "Clipboard text: " +
                    SafetyGate.redactSensitiveText(read.text)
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

    // ---- v1.5.20 tools (56 -> 65) ------------------------------
    // Every handler below: SafetyMatrix.classify first (it runs
    // the existing SafetyGate and can only escalate), then real
    // execution via intents / accessibility / provider readers /
    // pure-logic plans, then an ExecutionReceipt whose
    // receiptStatus is VERIFIED_SUCCESS only on read-back proof,
    // ALREADY_IN_DESIRED_STATE when the desired state already
    // held (no tap), NEEDS_USER_CONFIRMATION when the user must
    // pick/approve, PERMISSION_MISSING for the one named grant,
    // BLOCKED_BY_SAFETY_GATE for hard blocks, else
    // FAILED_NO_EFFECT. confirmed=true satisfies a
    // CONFIRM_REQUIRED verdict (explicit user instruction);
    // BLOCKED never runs.

    private val safetyMatrix: SafetyMatrix by lazy {
        SafetyMatrix(safetyGate)
    }

    /** Per-field undo/redo for edit_text (RAM only). */
    private val textEditSession = TextEditSession()

    private fun arg(call: ToolCall, key: String): String =
        call.args[key]?.trim().orEmpty()

    private fun boolArg(call: ToolCall, key: String): Boolean =
        ScrollLogic.boolArg(call.args[key])

    private fun intArg(call: ToolCall, key: String): Int? =
        call.args[key]?.toDoubleOrNull()?.toInt()

    private fun actionOf(call: ToolCall): String =
        arg(call, "action").lowercase()
            .replace(' ', '_').replace('-', '_')

    /** Confirmed v1.5.20 actions that are Tier-2 (biometric). */
    private fun isV1520Tier2(call: ToolCall): Boolean {
        val action = actionOf(call)
        return when (call.name) {
            "contacts_comms" -> action in setOf(
                "call", "save_contact", "edit_contact"
            ) || (action == "call_control" &&
                arg(call, "mode").lowercase() in setOf(
                    "end_call", "answer", "reject"
                ))
            "notification_control" -> action in setOf(
                "reply", "dismiss", "mark_read", "share_text"
            )
            "social_control" -> action in setOf("send", "engage")
            "alarm_control" -> action in setOf("delete", "dismiss")
            "everyday_control" -> action in setOf(
                "calendar_delete", "calendar_create",
                "calendar_edit"
            ) || (action == "file" &&
                arg(call, "fileAction").lowercase() in setOf(
                    "delete", "share", "rename"
                ))
            "edit_text" -> action in setOf("clear", "cut_all")
            "select_text" -> action == "cut_selection"
            "browser_control" -> action in setOf(
                "close_tab", "fill_form"
            )
            else -> false
        }
    }

    /**
     * ExecutionReceipt -> ToolOutcome with live evidence
     * (package/title/redacted snippet from activeWindowInfo).
     */
    private fun receiptOutcome(
        call: ToolCall,
        status: ReceiptStatus,
        detail: String,
        errorReason: String = "",
        screenChanged: Boolean? = null,
        permissionSettingsAction: String? = null,
        route: Route? = null,
        includeEvidence: Boolean = true
    ): ToolOutcome {
        val (pkg, title, snippet) = if (!includeEvidence) {
            Triple("", "", "")
        } else {
            runCatching {
                ShadowAccessibilityService.instance
                    ?.activeWindowInfo()
            }.getOrNull() ?: Triple("", "", "")
        }
        val decision = when (status) {
            ReceiptStatus.BLOCKED_BY_SAFETY_GATE ->
                ToolDecision.BLOCKED
            ReceiptStatus.NEEDS_USER_CONFIRMATION ->
                ToolDecision.NEEDS_CONFIRMATION
            else -> ToolDecision.EXECUTE
        }
        if (status == ReceiptStatus.NEEDS_USER_CONFIRMATION) {
            onConfirmationNeeded(detail.take(240))
        }
        if (permissionSettingsAction ==
            "android.settings.ACCESSIBILITY_SETTINGS"
        ) {
            onAccessibilityNeeded()
        }
        val receipt = ExecutionReceipt(
            status = status,
            tool = call.name,
            detail = detail,
            errorReason = if (status.isSuccess) {
                ""
            } else {
                errorReason.ifBlank {
                    status.name.lowercase()
                }
            },
            activePackage = pkg,
            activeWindowTitle = title,
            verifiedScreenSnippet = snippet,
            screenChanged = screenChanged,
            route = route,
            permissionSettingsAction =
                if (status == ReceiptStatus.PERMISSION_MISSING) {
                    permissionSettingsAction
                } else {
                    null
                }
        )
        return ToolOutcome(decision, receipt.toJson(decision.name))
    }

    private fun failedReceipt(
        call: ToolCall,
        detail: String,
        errorReason: String = "failed_no_effect"
    ): ToolOutcome = receiptOutcome(
        call, ReceiptStatus.FAILED_NO_EFFECT, detail,
        errorReason, screenChanged = false
    )

    private fun blockedReceipt(
        call: ToolCall,
        detail: String
    ): ToolOutcome = receiptOutcome(
        call, ReceiptStatus.BLOCKED_BY_SAFETY_GATE,
        "Blocked by SafetyGate: $detail. Do not retry or " +
            "work around it.",
        errorReason = "blocked_by_safety_gate",
        screenChanged = false
    )

    private fun confirmReceipt(
        call: ToolCall,
        detail: String,
        choices: List<String> = emptyList()
    ): ToolOutcome = receiptOutcome(
        call, ReceiptStatus.NEEDS_USER_CONFIRMATION,
        detail + (if (choices.isEmpty()) {
            ""
        } else {
            " Choices: " + choices.joinToString(" | ") + "."
        }) + " Ask the user, then retry with " +
            "confirmed=true on their yes. Do not claim it " +
            "already happened.",
        errorReason = "confirmation_required",
        screenChanged = false
    )

    private fun permissionReceipt(
        call: ToolCall,
        detail: String,
        settingsAction: String? = null
    ): ToolOutcome = receiptOutcome(
        call, ReceiptStatus.PERMISSION_MISSING, detail,
        errorReason = "permission_missing",
        screenChanged = false,
        permissionSettingsAction = settingsAction
    )

    private fun accessibilityOffReceipt(
        call: ToolCall,
        what: String
    ): ToolOutcome = permissionReceipt(
        call,
        "Accessibility is off, so $what cannot run or be " +
            "verified. Ask the user to enable Nova " +
            "Accessibility, then retry. Do not claim it happened.",
        "android.settings.ACCESSIBILITY_SETTINGS"
    )

    /**
     * SafetyMatrix.classify (existing SafetyGate inside) for
     * one v1.5.20 action. Returns a refusal outcome, or null
     * to proceed: BLOCKED always refuses; CONFIRM_REQUIRED
     * refuses unless confirmed=true.
     */
    private fun safetyCheck(
        call: ToolCall,
        kind: SafetyActionKind,
        targetLabel: String = "",
        actionText: String = "",
        recipientAmbiguous: Boolean = false,
        targetAmbiguous: Boolean = false,
        targetIsPassword: Boolean = false
    ): ToolOutcome? {
        val snap = runCatching {
            ShadowAccessibilityService.instance?.captureSnapshot()
        }.getOrNull()
        val verdict = safetyMatrix.classify(
            kind = kind,
            context = SafetyContext(
                targetLabel = targetLabel,
                packageName = snap?.packageName.orEmpty(),
                screenText = snap?.compactPromptText.orEmpty(),
                actionText = actionText,
                targetIsPassword = targetIsPassword,
                strictMode = strictMode(),
                recipientAmbiguous = recipientAmbiguous,
                targetAmbiguous = targetAmbiguous
            )
        )
        return when {
            verdict.isBlocked -> blockedReceipt(call, verdict.reason)
            verdict.needsConfirmation && !boolArg(call, "confirmed") ->
                confirmReceipt(
                    call,
                    "Needs the user's confirmation first: " +
                        verdict.reason + "."
                )
            else -> null
        }
    }

    /** IntentSpec -> Intent with mime/long/boolean extras. */
    private fun intentFromSpec(
        spec: ReliabilityLogic.IntentSpec
    ): Intent {
        val intent = Intent(spec.action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val mime = spec.extras["__mime_type"]
        when {
            spec.uri != null && mime != null ->
                intent.setDataAndType(Uri.parse(spec.uri), mime)
            spec.uri != null -> intent.data = Uri.parse(spec.uri)
            mime != null -> intent.type = mime
        }
        spec.packageName?.let { intent.setPackage(it) }
        if (spec.componentPackage != null &&
            spec.componentClass != null
        ) {
            intent.component = ComponentName(
                spec.componentPackage, spec.componentClass
            )
        }
        spec.extras.forEach { (key, value) ->
            when (key) {
                "__mime_type" -> Unit
                "beginTime", "endTime" ->
                    value.toLongOrNull()?.let {
                        intent.putExtra(key, it)
                    } ?: intent.putExtra(key, value)
                "allDay" -> intent.putExtra(
                    key, value == "1" || value == "true"
                )
                else -> intent.putExtra(key, value)
            }
        }
        return intent
    }

    /**
     * Launches an intent and foreground-verifies it (poll up
     * to 1800 ms). Share/chooser intents verify on the
     * chooser itself; other choosers are a user pick, not a
     * success. Without accessibility: PERMISSION_MISSING.
     */
    private suspend fun launchIntentVerified(
        call: ToolCall,
        intent: Intent,
        successDetail: String,
        what: String,
        chooserIsSuccess: Boolean = false,
        expectedPackages: Set<String> = emptySet()
    ): ToolOutcome {
        val service = ShadowAccessibilityService.instance
        val beforeSnap = runCatching {
            service?.captureSnapshot()
        }.getOrNull()
        val beforeHash = beforeSnap?.let { snap ->
            ScrollLogic.contentHash(
                snap.packageName,
                snap.elements.map { it.toRawNode() }
            )
        }
        val launched = runCatching {
            appContext.startActivity(intent); true
        }.getOrDefault(false)
        if (!launched) {
            return failedReceipt(
                call,
                "Failed: no $what app could be opened. " +
                    "Do not claim it opened.",
                "no_handler_app"
            )
        }
        if (service == null) {
            delay(OPEN_APP_SETTLE_MS)
            return permissionReceipt(
                call,
                "Launched the $what, but it is unverified " +
                    "because Accessibility is off. Do not " +
                    "claim it opened; ask the user to enable " +
                    "Nova Accessibility.",
                "android.settings.ACCESSIBILITY_SETTINGS"
            )
        }
        val poll = pollForeground(
            service = service,
            beforePackage = beforeSnap?.packageName.orEmpty(),
            beforeHash = beforeHash,
            expectedPackages = expectedPackages,
            timeoutMs = OPEN_URL_SETTLE_MS
        )
        val chooser = poll.afterPackage.contains("intentresolver") ||
            poll.afterPackage == "android"
        return when {
            poll.verified && chooser && chooserIsSuccess ->
                receiptOutcome(
                    call, ReceiptStatus.VERIFIED_SUCCESS,
                    successDetail, screenChanged = true,
                    route = Route.INTENT
                )
            poll.verified && !chooser &&
                poll.afterPackage != appContext.packageName ->
                receiptOutcome(
                    call, ReceiptStatus.VERIFIED_SUCCESS,
                    successDetail, screenChanged = true,
                    route = Route.INTENT
                )
            else -> failedReceipt(
                call,
                "Launched the $what but could not verify it " +
                    "in the foreground (activePackage=" +
                    "${poll.afterPackage}). Do not claim it opened.",
                if (chooser) {
                    "app_chooser_opened_user_must_pick"
                } else {
                    "foreground_not_verified"
                }
            )
        }
    }

    /** Visible labels of the current screen (redacted). */
    private fun screenLabels(
        service: ShadowAccessibilityService
    ): List<String> {
        val snap = service.captureSnapshot()
        return snap.elements.flatMap { element ->
            listOf(
                element.text, element.contentDesc,
                element.aggregatedLabel
            )
        }.map { SafetyGate.redactSensitiveText(it.trim()) }
            .filter { it.isNotBlank() }.distinct()
    }

    /** Refusal outcome -> plan-step note with a stable marker. */
    private fun refusalNote(outcome: ToolOutcome): String = when {
        outcome.result.contains("BLOCKED_BY_SAFETY_GATE") ->
            "Blocked by SafetyGate: " + outcome.result
        outcome.result.contains("confirmation_required") ->
            "NEEDS_USER_CONFIRMATION confirmation_required: " +
                outcome.result
        else -> outcome.result
    }

    /**
     * Popup/IME-aware tap by label alternatives ("A|B"):
     * dismisses a safe popup first (orchestrator detection),
     * refuses occluded-by-keyboard targets, hash-verifies via
     * tapByQuery. Shopping hard-stop guard runs before the
     * tap when [guardShopping].
     */
    private suspend fun tapLabelVerified(
        call: ToolCall,
        service: ShadowAccessibilityService,
        alternatives: List<String>,
        guardShopping: Boolean = false
    ): Pair<Boolean, String> {
        // Popup first: only safe-to-dismiss popups (never
        // permission/payment dialogs).
        val snap0 = service.captureSnapshot()
        val popup = com.shadow.agent.orchestrator
            .AgentOrchestrator.detectPopup(
                snap0.packageName,
                snap0.elements.map { it.toRawNode() }
            )
        if (popup != null && popup.safeToAutoDismiss) {
            service.actionExecutor.tapByQuery(popup.label)
            service.actionExecutor.waitForSettle()
        }
        if (guardShopping) {
            val guard = EverydayAppsLogic.shoppingGuardPlan(
                screenLabels(service),
                alternatives.firstOrNull().orEmpty()
            )
            if (guard.isBlocked) {
                return false to (guard.blockedReason
                    ?: "Shopping hard-stop.")
            }
        }
        for (label in alternatives) {
            val clean = label.trim()
            if (clean.isEmpty()) continue
            // Per-tap SafetyMatrix on the real label.
            val kind = when {
                clean.lowercase() in setOf("send") ->
                    SafetyActionKind.SEND_MESSAGE
                clean.lowercase() in setOf("post", "publish") ->
                    SafetyActionKind.PUBLIC_POST
                clean.lowercase() in setOf("comment") ->
                    SafetyActionKind.PUBLIC_COMMENT
                clean.lowercase() in setOf(
                    "delete", "remove", "uninstall"
                ) -> SafetyActionKind.DELETE_ITEM
                clean.lowercase().contains("checkout") ||
                    clean.lowercase().contains("place order") ||
                    clean.lowercase().contains("pay") ->
                    SafetyActionKind.CHECKOUT
                else -> SafetyActionKind.TAP_GENERIC
            }
            safetyCheck(call, kind, targetLabel = clean)?.let {
                return false to refusalNote(it)
            }
            val result = service.actionExecutor.tapByQuery(clean)
            if (result.succeeded) {
                return true to "tapped \"$clean\" " +
                    "(verified: ${result.status})"
            }
            if (result.status == "OCCLUDED_BY_KEYBOARD") {
                return false to "Target \"$clean\" is behind " +
                    "the keyboard (IME); scroll or close the " +
                    "keyboard first, never tap through it."
            }
            if (result.status == "BLOCKED") {
                return false to "Blocked by SafetyGate: " +
                    result.detail
            }
        }
        return false to "Could not tap " +
            alternatives.joinToString("/") +
            " (not found or no screen change). Do not claim " +
            "it was tapped."
    }

    /** Tap the best result whose label matches [query] tokens. */
    private suspend fun tapResultMatching(
        service: ShadowAccessibilityService,
        query: String
    ): Pair<Boolean, String> {
        val snap = service.captureSnapshot()
        val tokens = query.lowercase().split(Regex("\\s+"))
            .filter { it.length >= 2 }
        val raw = snap.elements.map { it.toRawNode() }
        val candidates = raw.filter { node ->
            !node.isPassword && !node.occludedByKeyboard &&
                (node.isClickable || node.hasLabel)
        }.map { node ->
            val label = listOf(
                node.text, node.contentDescription,
                node.aggregatedLabel
            ).joinToString(" ")
            val hits = tokens.count {
                label.lowercase().contains(it)
            }
            Triple(node, label.trim(), hits)
        }.filter { it.third > 0 && it.second.isNotBlank() }
            .sortedByDescending { it.third }
        val best = candidates.firstOrNull()
            ?: return false to "No result matching \"$query\" " +
                "on screen; nothing was played/opened."
        val result = service.actionExecutor.tapVerified(
            best.first, raw, snap
        )
        return if (result.succeeded) {
            true to "tapped result \"${best.second.take(80)}\" " +
                "(verified: ${result.status})"
        } else {
            false to "Result tap had no verified effect " +
                "(${result.status} ${result.detail})."
        }
    }

    /**
     * Executes a pure-logic [ActionPlan] through existing
     * mechanisms. Blocked plans execute nothing;
     * requiresConfirmation plans stop at
     * NEEDS_USER_CONFIRMATION unless confirmed=true.
     */
    private suspend fun executeActionPlan(
        call: ToolCall,
        plan: ActionPlan,
        guardShopping: Boolean = false,
        successPrefix: String = ""
    ): ToolOutcome {
        if (plan.isBlocked) {
            val reason = plan.blockedReason.orEmpty()
            val safety = listOf(
                "secret", "otp", "password", "pin", "payment",
                "checkout", "order button", "sensitive",
                "engagement", "bhej do", "hard-stop"
            ).any { reason.lowercase().contains(it) }
            return if (safety) {
                blockedReceipt(call, reason)
            } else {
                failedReceipt(call, reason, "plan_blocked")
            }
        }
        if (plan.requiresConfirmation &&
            !boolArg(call, "confirmed")
        ) {
            val choices = if (plan.choices.isNotEmpty()) {
                " Choices: " + plan.choices.joinToString("; ")
            } else {
                ""
            }
            return confirmReceipt(
                call,
                (plan.summary.ifBlank { "Confirm this action?" }) +
                    choices
            )
        }
        val notes = mutableListOf<String>()
        if (successPrefix.isNotBlank()) notes += successPrefix
        for (step in plan.steps) {
            val (ok, note) = executeControlStep(
                call, step, guardShopping
            )
            if (note.isNotBlank()) notes += note
            if (!ok) {
                return if (note.startsWith("Blocked by SafetyGate")) {
                    blockedReceipt(call, note)
                } else if (note.contains(
                        "NEEDS_USER_CONFIRMATION"
                    ) || note.contains("confirmation_required")
                ) {
                    confirmReceipt(call, note)
                } else {
                    failedReceipt(
                        call,
                        "Step failed (${step.label}): $note " +
                            "Completed so far: " +
                            notes.joinToString("; ") +
                            ". Do not claim the whole action " +
                            "succeeded.",
                        "plan_step_failed"
                    )
                }
            }
        }
        val detail = (notes + listOfNotNull(
            plan.summary.takeIf { it.isNotBlank() }
                ?.let { "Done: $it." },
            plan.verification.takeIf { it.isNotBlank() }
                ?.let { "Verification: $it" }
        )).joinToString(" ")
        return receiptOutcome(
            call, ReceiptStatus.VERIFIED_SUCCESS, detail,
            screenChanged = true, route = Route.ACCESSIBILITY
        )
    }

    /** One ControlStep; (performed, note). */
    private suspend fun executeControlStep(
        call: ToolCall,
        step: ControlStep,
        guardShopping: Boolean
    ): Pair<Boolean, String> {
        val service = ShadowAccessibilityService.instance
        return when (step.kind) {
            ControlStepKind.STOP ->
                false to step.label
            ControlStepKind.OPEN_APP -> {
                val pkg = step.target
                val launch = runCatching {
                    appContext.packageManager
                        .getLaunchIntentForPackage(pkg)
                }.getOrNull()
                    ?: return false to "$pkg is not installed; " +
                        "nothing was opened."
                val outcome = launchIntentVerified(
                    call,
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    "Opened $pkg (foreground verified).",
                    "app",
                    expectedPackages = setOf(pkg)
                )
                val ok = outcome.result.contains(
                    "\"receiptStatus\":\"VERIFIED_SUCCESS\""
                )
                ok to if (ok) {
                    "opened $pkg"
                } else {
                    outcome.result
                }
            }
            ControlStepKind.OPEN_INTENT -> {
                val spec = step.intent
                    ?: return false to "intent step has no intent"
                val chooser = spec.action == Intent.ACTION_SEND
                val intent = if (chooser) {
                    Intent.createChooser(
                        intentFromSpec(spec), step.label
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                } else {
                    intentFromSpec(spec)
                }
                val outcome = launchIntentVerified(
                    call, intent,
                    "Done: ${step.label} (foreground verified).",
                    step.label,
                    chooserIsSuccess = chooser,
                    expectedPackages = spec.packageName
                        ?.let { setOf(it) } ?: emptySet()
                )
                val ok = outcome.result.contains(
                    "\"receiptStatus\":\"VERIFIED_SUCCESS\""
                )
                ok to if (ok) step.label else outcome.result
            }
            ControlStepKind.TAP_LABEL -> {
                if (service == null) {
                    return false to "Accessibility is off; " +
                        "cannot tap \"${step.target}\"."
                }
                if (step.target.startsWith("result_matching:")) {
                    tapResultMatching(
                        service,
                        step.target.removePrefix("result_matching:")
                    )
                } else if (step.target == "address_bar") {
                    // Address bar: tap the URL-ish editable/
                    // clickable near the top, else fail honest.
                    val snap = service.captureSnapshot()
                    val bar = snap.elements.firstOrNull {
                        (it.isEditable || it.isClickable) &&
                            (it.viewId.contains("url") ||
                                it.text.contains(".") &&
                                it.bounds.top < 400)
                    } ?: return false to "Address bar not " +
                        "found on screen."
                    val raw = snap.elements.map { it.toRawNode() }
                    val tapped = service.actionExecutor
                        .tapElement(bar, raw)
                    tapped to if (tapped) {
                        "tapped address bar"
                    } else {
                        "address bar tap refused"
                    }
                } else {
                    tapLabelVerified(
                        call, service,
                        step.target.split("|"),
                        guardShopping
                    )
                }
            }
            ControlStepKind.TYPE_TEXT -> {
                if (service == null) {
                    return false to "Accessibility is off; " +
                        "cannot type."
                }
                safetyCheck(
                    call, SafetyActionKind.TYPE_TEXT,
                    targetLabel = step.target,
                    actionText = step.text
                )?.let { return false to refusalNote(it) }
                val hint = when (step.target) {
                    "search_field", "composer", "find_field" ->
                        null
                    else -> step.target.takeIf { it.isNotBlank() }
                }
                val result = service.actionExecutor
                    .typeTextAdvanced(
                        text = step.text,
                        targetHint = hint,
                        submit = false,
                        index = null,
                        sendIntent = false
                    )
                result.typed to if (result.typed) {
                    "typed \"${step.text.take(60)}\" " +
                        "(${result.detail})"
                } else {
                    "typing failed: ${result.detail}"
                }
            }
            ControlStepKind.PRESS_ENTER -> {
                if (service == null) {
                    return false to "Accessibility is off."
                }
                val done = service.actionExecutor
                    .pressEnterOrSend(sendIntent = false)
                done to if (done) {
                    "pressed Enter/Search"
                } else {
                    "Enter/Search had no verified effect"
                }
            }
            ControlStepKind.SCROLL -> {
                if (service == null) {
                    return false to "Accessibility is off."
                }
                val outcome = service.actionExecutor
                    .scrollReliable("down", ScrollLogic.parseAmount(null), 1)
                outcome.contentChanged to
                    "scrolled (contentChanged=" +
                    "${outcome.contentChanged})"
            }
            ControlStepKind.WAIT_FOR -> {
                if (service != null) {
                    service.actionExecutor.waitForSettle()
                } else {
                    delay(600L)
                }
                true to ""
            }
            ControlStepKind.VERIFY -> verifyControlStep(
                service, step
            )
            ControlStepKind.READ_SCREEN -> {
                if (service == null) {
                    return false to "Accessibility is off; " +
                        "cannot read the screen."
                }
                val snap = service.captureSnapshot()
                service.rememberSnapshot(snap)
                val body = if (step.target.startsWith("page_text")) {
                    val max = step.target.substringAfter(":")
                        .toIntOrNull() ?: 4000
                    screenLabels(service).joinToString("\n")
                        .take(max.coerceIn(500, 8000))
                } else {
                    snapshotBody(snap)
                }
                true to "Screen now (${snap.packageName}):\n$body"
            }
            ControlStepKind.SYSTEM_ACTION -> {
                when {
                    step.target == "back" -> {
                        if (service == null) {
                            false to "Accessibility is off."
                        } else {
                            val done = service.actionExecutor
                                .globalAction("back")
                            if (done) {
                                service.actionExecutor
                                    .waitForSettle()
                            }
                            done to "pressed Back"
                        }
                    }
                    else -> false to "system step " +
                        "\"${step.target}\" is handled by its " +
                        "own tool handler, not the plan executor"
                }
            }
        }
    }

    /** VERIFY step: package / URL / chat-header / presence. */
    private fun verifyControlStep(
        service: ShadowAccessibilityService?,
        step: ControlStep
    ): Pair<Boolean, String> {
        if (service == null) {
            return false to "Accessibility is off; cannot " +
                "verify \"${step.label}\"."
        }
        val snap = service.captureSnapshot()
        val target = step.target
        return when {
            target.contains(".") && !target.contains(" ") &&
                !target.startsWith("http") -> {
                // Package target.
                val ok = snap.packageName == target
                ok to if (ok) {
                    "verified foreground $target"
                } else {
                    "foreground is ${snap.packageName}, " +
                        "not $target"
                }
            }
            target.startsWith("http") -> {
                val labels = screenLabels(service)
                val actualUrl = labels.firstOrNull {
                    it.contains(".") && !it.contains(" ")
                }.orEmpty()
                val check = BrowserControllerLogic.verifyPage(
                    expectedUrl = target,
                    actualUrl = if (actualUrl.startsWith("http")) {
                        actualUrl
                    } else {
                        "https://$actualUrl"
                    },
                    actualTitle = labels.firstOrNull().orEmpty()
                )
                check.mayInteract to check.reason
            }
            target in setOf(
                "video_player", "now_playing", "search_results",
                "current_page", "page_load"
            ) -> {
                val ok = snap.elements.isNotEmpty()
                ok to if (ok) {
                    "screen read back (${snap.packageName})"
                } else {
                    "screen is empty; cannot verify $target"
                }
            }
            target.isNotBlank() -> {
                // Chat-header style verify: top-of-screen texts.
                val headerTexts = snap.elements
                    .filter { it.bounds.top < 500 }
                    .flatMap {
                        listOf(it.text, it.contentDesc)
                    }.filter { it.isNotBlank() }
                val check = SocialAppControllerLogic
                    .verifyChatHeader(target, headerTexts)
                check.mayType to check.reason
            }
            else -> true to ""
        }
    }

    /** v1.5.20 dispatch by tool name. */
    private suspend fun v1520Tool(call: ToolCall): ToolOutcome =
        when (call.name) {
            "device_settings" -> deviceSettingsTool(call)
            "alarm_control" -> alarmControlTool(call)
            "contacts_comms" -> contactsCommsTool(call)
            "notification_control" -> notificationControlTool(call)
            "social_control" -> socialControlTool(call)
            "browser_control" -> browserControlTool(call)
            "everyday_control" -> everydayControlTool(call)
            "edit_text" -> editTextTool(call)
            "select_text" -> selectTextTool(call)
            else -> failedReceipt(
                call, "Unknown tool: ${call.name}", "unknown_tool"
            )
        }

    // ---- device_settings ----------------------------------------

    private suspend fun deviceSettingsTool(
        call: ToolCall
    ): ToolOutcome {
        val action = actionOf(call)
        val kind = arg(call, "kind").lowercase()
            .replace(' ', '_').replace('-', '_')
        val category = DeviceSettingsController.parseCategory(
            arg(call, "category").ifBlank { kind }
        )
        // SafetyMatrix first: device-admin / grant pages are
        // classified by their real kind; ordinary settings
        // changes are CHANGE_SETTING (gate may still escalate
        // on factory-reset / permission phrases on screen).
        val safetyKind = when {
            category == DeviceSettingsCategory.DEVICE_ADMIN ->
                SafetyActionKind.DEVICE_ADMIN
            category in setOf(
                DeviceSettingsCategory.OVERLAY_PERMISSION,
                DeviceSettingsCategory.WRITE_SETTINGS,
                DeviceSettingsCategory.NOTIFICATION_LISTENER,
                DeviceSettingsCategory.USAGE_ACCESS,
                DeviceSettingsCategory.DND_POLICY_ACCESS,
                DeviceSettingsCategory.INSTALL_UNKNOWN_APPS,
                DeviceSettingsCategory.BATTERY_OPTIMIZATION
            ) && action == "open" ->
                SafetyActionKind.GRANT_PERMISSION
            action in setOf(
                "read_volume", "read_brightness", "read_ringer",
                "health", "open"
            ) -> SafetyActionKind.NAVIGATE
            else -> SafetyActionKind.CHANGE_SETTING
        }
        safetyCheck(
            call, safetyKind,
            targetLabel = listOf(action, kind, arg(call, "category"))
                .filter { it.isNotBlank() }.joinToString(" ")
        )?.let { return it }

        return when (action) {
            "open" -> {
                val cat = category ?: return failedReceipt(
                    call,
                    "device_settings open needs a known " +
                        "category (wifi, bluetooth, display, " +
                        "sound, battery, apps, accessibility, " +
                        "security, privacy, language, storage, " +
                        "dnd, hotspot, location, nfc, ...).",
                    "unknown_settings_category"
                )
                val pkg = arg(call, "packageName")
                    .ifBlank { appContext.packageName }
                val specs = DeviceSettingsController.deepLinkPlan(
                    cat, Build.VERSION.SDK_INT, pkg
                )
                var last: ToolOutcome? = null
                for (spec in specs) {
                    val outcome = launchIntentVerified(
                        call, intentFromSpec(spec),
                        "Done: opened Settings category " +
                            "${cat.name.lowercase()} " +
                            "(foreground verified). " +
                            "Read the screen before toggling " +
                            "anything (read-before-toggle).",
                        "settings page"
                    )
                    if (outcome.result.contains(
                            "\"receiptStatus\":\"VERIFIED_SUCCESS\""
                        )
                    ) {
                        return outcome
                    }
                    last = outcome
                    // Accessibility off: launching more
                    // fallbacks cannot verify either; stop.
                    if (outcome.result.contains(
                            "PERMISSION_MISSING"
                        )
                    ) {
                        return outcome
                    }
                }
                last ?: failedReceipt(
                    call, "Could not open Settings.",
                    "settings_open_failed"
                )
            }
            "toggle" -> deviceToggle(call, kind)
            "read_volume" -> receiptOutcome(
                call, ReceiptStatus.VERIFIED_SUCCESS,
                "Volume: " + DeviceSettingsController
                    .formatVolume(
                        DeviceSettingsIntents
                            .readVolumes(appContext),
                        DeviceSettingsIntents
                            .readRingerMode(appContext)
                    ) + " (read back live).",
                route = Route.INTENT
            )
            "set_volume" -> {
                val stream = arg(call, "stream")
                    .ifBlank { "music" }.lowercase()
                val percent = intArg(call, "percent")
                    ?: intArg(call, "levelPercent")
                    ?: return failedReceipt(
                        call,
                        "set_volume needs percent 0..100.",
                        "missing_percent"
                    )
                val before = DeviceSettingsIntents
                    .readVolume(appContext, stream)
                    ?: return failedReceipt(
                        call,
                        "Unknown volume stream \"$stream\" " +
                            "(music, ring, alarm, " +
                            "notification, call, system).",
                        "unknown_stream"
                    )
                val plan = DeviceSettingsController.volumePlan(
                    stream, percent, before.index, before.maxIndex
                )
                if (plan.alreadyInDesiredState) {
                    return receiptOutcome(
                        call,
                        ReceiptStatus.ALREADY_IN_DESIRED_STATE,
                        "$stream volume is already " +
                            "${before.percent}% " +
                            "(${before.index}/${before.maxIndex}); " +
                            "not changed.",
                        screenChanged = false, route = Route.INTENT
                    )
                }
                val after = DeviceSettingsIntents
                    .setVolumePercent(appContext, stream, percent)
                if (after != null &&
                    after.index == plan.targetIndex
                ) {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: $stream volume verified at " +
                            "${after.percent}% " +
                            "(${after.index}/${after.maxIndex}).",
                        screenChanged = true, route = Route.INTENT
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: $stream volume did not verify " +
                            "by read-back (wanted " +
                            "${plan.targetIndex}/${before.maxIndex}, " +
                            "read ${after?.index}). Do not " +
                            "claim it changed.",
                        "volume_readback_mismatch"
                    )
                }
            }
            "read_brightness" -> {
                val read = DeviceSettingsIntents
                    .readBrightness(appContext)
                    ?: return failedReceipt(
                        call, "Brightness could not be read.",
                        "brightness_unreadable"
                    )
                receiptOutcome(
                    call, ReceiptStatus.VERIFIED_SUCCESS,
                    DeviceSettingsController.formatBrightness(
                        read.first, read.second
                    ) + " (read back live).",
                    route = Route.INTENT
                )
            }
            "set_brightness" -> {
                val percent = intArg(call, "percent")
                    ?: intArg(call, "levelPercent")
                    ?: return failedReceipt(
                        call,
                        "set_brightness needs percent 0..100.",
                        "missing_percent"
                    )
                val read = DeviceSettingsIntents
                    .readBrightness(appContext)
                val canWrite = DeviceSettingsIntents
                    .canWriteSettings(appContext)
                if (read != null) {
                    val plan = DeviceSettingsController
                        .brightnessPlan(
                            percent, read.first, read.second,
                            canWrite
                        )
                    if (plan.alreadyInDesiredState) {
                        return receiptOutcome(
                            call,
                            ReceiptStatus
                                .ALREADY_IN_DESIRED_STATE,
                            "Brightness is already near " +
                                "$percent% (manual); " +
                                "not changed.",
                            screenChanged = false,
                            route = Route.INTENT
                        )
                    }
                }
                if (!canWrite) {
                    runCatching {
                        appContext.startActivity(
                            DeviceSettingsIntents
                                .writeSettingsIntent(appContext)
                        )
                    }
                    return permissionReceipt(
                        call,
                        "Brightness needs the 'Modify system " +
                            "settings' grant for Nova. That " +
                            "Settings page is open: ask the " +
                            "user to allow it, then retry. " +
                            "Do not claim brightness changed.",
                        "android.settings.action." +
                            "MANAGE_WRITE_SETTINGS"
                    )
                }
                val done = DeviceSettingsIntents
                    .setBrightnessPercent(appContext, percent)
                if (done) {
                    val after = DeviceSettingsIntents
                        .readBrightness(appContext)
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: brightness verified " +
                            (after?.let {
                                DeviceSettingsController
                                    .formatBrightness(
                                        it.first, it.second
                                    )
                            } ?: "at $percent%") + ".",
                        screenChanged = true, route = Route.INTENT
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: brightness did not verify " +
                            "by read-back. Do not claim it changed.",
                        "brightness_readback_mismatch"
                    )
                }
            }
            "read_ringer" -> receiptOutcome(
                call, ReceiptStatus.VERIFIED_SUCCESS,
                DeviceSettingsController.formatRinger(
                    DeviceSettingsIntents
                        .readRingerMode(appContext)
                ) + " (read back live).",
                route = Route.INTENT
            )
            "set_ringer" -> {
                val mode = RingerMode.parse(arg(call, "mode"))
                    ?: return failedReceipt(
                        call,
                        "set_ringer needs mode silent, " +
                            "vibrate or normal.",
                        "unknown_ringer_mode"
                    )
                val before = DeviceSettingsIntents
                    .readRingerMode(appContext)
                if (before == mode) {
                    return receiptOutcome(
                        call,
                        ReceiptStatus.ALREADY_IN_DESIRED_STATE,
                        "Ringer is already " +
                            "${mode.name.lowercase()}; " +
                            "not changed.",
                        screenChanged = false, route = Route.INTENT
                    )
                }
                val done = DeviceSettingsIntents
                    .setRingerMode(appContext, mode)
                when {
                    done && DeviceSettingsIntents
                        .readRingerMode(appContext) == mode ->
                        receiptOutcome(
                            call, ReceiptStatus.VERIFIED_SUCCESS,
                            "Done: ringer verified " +
                                "${mode.name.lowercase()} " +
                                "(read back live).",
                            screenChanged = true,
                            route = Route.INTENT
                        )
                    !DeviceSettingsIntents
                        .hasDndPolicyAccess(appContext) -> {
                        runCatching {
                            appContext.startActivity(
                                DeviceSettingsIntents
                                    .dndPolicyAccessIntent()
                            )
                        }
                        permissionReceipt(
                            call,
                            "Silent ringer needs Do Not " +
                                "Disturb policy access. That " +
                                "Settings page is open: ask " +
                                "the user to allow Nova, then " +
                                "retry. Do not claim ringer changed.",
                            "android.settings." +
                                "NOTIFICATION_POLICY_ACCESS_SETTINGS"
                        )
                    }
                    else -> failedReceipt(
                        call,
                        "Failed: ringer mode did not verify " +
                            "by read-back. Do not claim it changed.",
                        "ringer_readback_mismatch"
                    )
                }
            }
            "health" -> receiptOutcome(
                call, ReceiptStatus.VERIFIED_SUCCESS,
                readDeviceHealth(),
                route = Route.INTENT
            )
            else -> failedReceipt(
                call,
                "device_settings action must be open, " +
                    "toggle, read_volume, set_volume, " +
                    "read_brightness, set_brightness, " +
                    "set_ringer, read_ringer or health.",
                "unknown_device_settings_action"
            )
        }
    }

    /** Battery/storage/RAM health, read live, honest unknowns. */
    private fun readDeviceHealth(): String {
        val batteryIntent = runCatching {
            appContext.registerReceiver(
                null,
                android.content.IntentFilter(
                    Intent.ACTION_BATTERY_CHANGED
                )
            )
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(
            android.os.BatteryManager.EXTRA_LEVEL, -1
        ) ?: -1
        val scale = batteryIntent?.getIntExtra(
            android.os.BatteryManager.EXTRA_SCALE, -1
        ) ?: -1
        val percent = if (level >= 0 && scale > 0) {
            level * 100 / scale
        } else {
            null
        }
        val status = batteryIntent?.getIntExtra(
            android.os.BatteryManager.EXTRA_STATUS, -1
        ) ?: -1
        val charging = status ==
            android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            status == android.os.BatteryManager.BATTERY_STATUS_FULL
        val healthCode = batteryIntent?.getIntExtra(
            android.os.BatteryManager.EXTRA_HEALTH, -1
        ) ?: -1
        val health = when (healthCode) {
            android.os.BatteryManager.BATTERY_HEALTH_GOOD ->
                "good"
            android.os.BatteryManager.BATTERY_HEALTH_OVERHEAT ->
                "overheat"
            android.os.BatteryManager.BATTERY_HEALTH_DEAD ->
                "dead"
            android.os.BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE ->
                "over voltage"
            android.os.BatteryManager
                .BATTERY_HEALTH_UNSPECIFIED_FAILURE ->
                "unspecified failure"
            android.os.BatteryManager.BATTERY_HEALTH_COLD ->
                "cold"
            else -> null
        }
        val tempTenths = batteryIntent?.getIntExtra(
            android.os.BatteryManager.EXTRA_TEMPERATURE, -1
        ) ?: -1
        val statFs = runCatching {
            android.os.StatFs(
                android.os.Environment.getDataDirectory().path
            )
        }.getOrNull()
        val activityManager = appContext.getSystemService(
            Context.ACTIVITY_SERVICE
        ) as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        runCatching { activityManager?.getMemoryInfo(memInfo) }
        return DeviceSettingsController.formatHealth(
            DeviceHealth(
                batteryPercent = percent,
                charging = charging,
                batteryHealth = health,
                temperatureC = if (tempTenths >= 0) {
                    tempTenths / 10f
                } else {
                    null
                },
                storageFreeBytes = statFs?.availableBytes,
                storageTotalBytes = statFs?.totalBytes,
                ramFreeBytes = memInfo.availMem
                    .takeIf { it > 0 },
                ramTotalBytes = memInfo.totalMem
                    .takeIf { it > 0 }
            )
        )
    }

    /**
     * Read-before-toggle for settings/QS switches: QS tile
     * first for tile kinds, then the settings deep link +
     * OEM search fallback. Already-desired = no tap;
     * unknown state = observe, never blind-tap.
     */
    private suspend fun deviceToggle(
        call: ToolCall,
        kind: String
    ): ToolOutcome {
        if (kind.isBlank()) {
            return failedReceipt(
                call,
                "device_settings toggle needs kind (wifi, " +
                    "mobile_data, bluetooth, hotspot, " +
                    "location, nfc, airplane_mode, dnd, " +
                    "battery_saver, dark_theme, auto_rotate).",
                "missing_toggle_kind"
            )
        }
        val desired = when {
            call.args.containsKey("enable") ->
                boolArg(call, "enable")
            arg(call, "desired").lowercase() in setOf(
                "on", "true", "enable", "enabled"
            ) -> true
            arg(call, "desired").lowercase() in setOf(
                "off", "false", "disable", "disabled"
            ) -> false
            else -> return failedReceipt(
                call,
                "device_settings toggle needs enable=true/" +
                    "false (or desired=on/off).",
                "missing_desired_state"
            )
        }
        // Connectivity kinds reuse the verified QS machinery.
        if (kind in setOf(
                "wifi", "mobile_data", "bluetooth",
                "hotspot", "location"
            )
        ) {
            val legacy = toggleConnectivity(
                ToolCall(
                    call.id, "toggle_connectivity",
                    mapOf(
                        "kind" to kind,
                        "enable" to desired.toString()
                    )
                ),
                kind = kind
            )
            val text = legacy.result
            val status = when {
                text.contains("already") &&
                    text.contains("verified") ->
                    ReceiptStatus.ALREADY_IN_DESIRED_STATE
                text.startsWith("Done:") ->
                    ReceiptStatus.VERIFIED_SUCCESS
                text.contains("Accessibility is off") ->
                    ReceiptStatus.PERMISSION_MISSING
                else -> ReceiptStatus.FAILED_NO_EFFECT
            }
            return receiptOutcome(
                call, status, text,
                errorReason = if (status.isSuccess) {
                    ""
                } else {
                    "toggle_not_verified"
                },
                screenChanged = status ==
                    ReceiptStatus.VERIFIED_SUCCESS,
                permissionSettingsAction = if (status ==
                    ReceiptStatus.PERMISSION_MISSING
                ) {
                    "android.settings.ACCESSIBILITY_SETTINGS"
                } else {
                    null
                },
                route = Route.ACCESSIBILITY
            )
        }
        val service = ShadowAccessibilityService.instance
            ?: return accessibilityOffReceipt(
                call, "the $kind toggle"
            )
        // QS tile first (airplane/dnd/flashlight-style kinds),
        // following DeviceSettingsController.qsTilePlan.
        val qsKinds = setOf(
            "airplane_mode", "dnd", "flashlight", "nfc"
        )
        if (kind in qsKinds) {
            service.actionExecutor.globalAction("quick_settings")
            delay(700L)
            var snap = service.actionExecutor.waitForSettle()
            var plan = DeviceSettingsController.togglePlan(
                snap.elements.map { it.toRawNode() },
                kind, desired
            )
            if (plan.decision ==
                ToggleDecision.NOT_FOUND_SEARCH
            ) {
                // Expand QS once, then re-read.
                service.actionExecutor.swipeGesture(
                    500.0, 200.0, 500.0, 700.0, 350L
                )
                delay(600L)
                snap = service.actionExecutor.waitForSettle()
                plan = DeviceSettingsController.togglePlan(
                    snap.elements.map { it.toRawNode() },
                    kind, desired
                )
            }
            when (plan.decision) {
                ToggleDecision.ALREADY_IN_DESIRED_STATE -> {
                    closeQuickSettings(service)
                    return receiptOutcome(
                        call,
                        ReceiptStatus.ALREADY_IN_DESIRED_STATE,
                        plan.detail + " (verified tile state).",
                        screenChanged = false,
                        route = Route.ACCESSIBILITY
                    )
                }
                ToggleDecision.TAP_TO_CHANGE -> {
                    val node = plan.node
                    val element = node?.let {
                        snap.elementById(it.id)
                    }
                    if (element != null) {
                        service.actionExecutor.tapElement(
                            element,
                            snap.elements.map { it.toRawNode() }
                        )
                        delay(600L)
                        val after = service.actionExecutor
                            .waitForSettle()
                        val verdict = DeviceSettingsController
                            .verifyToggle(
                                after.elements.map {
                                    it.toRawNode()
                                },
                                kind, desired
                            )
                        closeQuickSettings(service)
                        return receiptOutcome(
                            call, verdict,
                            if (verdict ==
                                ReceiptStatus.VERIFIED_SUCCESS
                            ) {
                                "Done: $kind turned " +
                                    (if (desired) "ON" else "OFF") +
                                    " (verified tile state)."
                            } else {
                                "Failed: $kind tile state did " +
                                    "not verify as " +
                                    (if (desired) "ON" else "OFF") +
                                    ". Do not claim it changed."
                            },
                            errorReason = "toggle_not_verified",
                            screenChanged = verdict ==
                                ReceiptStatus.VERIFIED_SUCCESS,
                            route = Route.ACCESSIBILITY
                        )
                    }
                }
                ToggleDecision.STATE_UNKNOWN_OBSERVE -> {
                    closeQuickSettings(service)
                    return failedReceipt(
                        call,
                        plan.detail + " Do not claim $kind " +
                            "changed; ask the user to check " +
                            "the tile, or retry after " +
                            "get_screen_elements.",
                        "toggle_state_unknown"
                    )
                }
                ToggleDecision.BLOCKED_DISABLED -> {
                    closeQuickSettings(service)
                    return blockedReceipt(call, plan.detail)
                }
                ToggleDecision.NOT_FOUND_SEARCH -> {
                    closeQuickSettings(service)
                    // Fall through to settings deep link.
                }
            }
        }
        // Settings deep link + read-before-toggle + OEM search.
        val category = DeviceSettingsController.parseCategory(
            when (kind) {
                "dark_theme" -> "display"
                "auto_rotate" -> "display"
                "battery_saver" -> "battery_saver"
                "airplane_mode" -> "airplane_mode"
                "dnd" -> "dnd"
                "nfc" -> "nfc"
                else -> kind
            }
        ) ?: DeviceSettingsCategory.ROOT
        val specs = DeviceSettingsController.deepLinkPlan(
            category, Build.VERSION.SDK_INT,
            appContext.packageName
        )
        var opened = false
        for (spec in specs) {
            if (runCatching {
                    appContext.startActivity(intentFromSpec(spec))
                    true
                }.getOrDefault(false)
            ) {
                opened = true
                break
            }
        }
        if (!opened) {
            return failedReceipt(
                call,
                "Failed: could not open Settings for $kind.",
                "settings_open_failed"
            )
        }
        delay(900L)
        var snap = service.actionExecutor.waitForSettle()
        var plan = DeviceSettingsController.togglePlan(
            snap.elements.map { it.toRawNode() }, kind, desired
        )
        if (plan.decision == ToggleDecision.NOT_FOUND_SEARCH) {
            // OEM settings-search fallback (bounded, one term
            // at a time, stop when the row appears).
            val steps = DeviceSettingsController.oemSearchPlan(
                category, Build.MANUFACTURER
            )
            val searchBar = steps.getOrNull(1)?.query
                ?: "Search settings"
            val (tappedBar, _) = tapLabelVerified(
                call, service, listOf(searchBar, "Search")
            )
            if (tappedBar) {
                for (step in steps.filter {
                    it.toolHint == "type_and_submit"
                }) {
                    service.actionExecutor.typeTextAdvanced(
                        text = step.query,
                        targetHint = null,
                        submit = true,
                        index = null,
                        sendIntent = false
                    )
                    delay(700L)
                    snap = service.actionExecutor.waitForSettle()
                    plan = DeviceSettingsController.togglePlan(
                        snap.elements.map { it.toRawNode() },
                        kind, desired
                    )
                    if (plan.decision !=
                        ToggleDecision.NOT_FOUND_SEARCH
                    ) {
                        break
                    }
                    // Tap a matching result row, then re-read.
                    val (tappedRow, _) = tapLabelVerified(
                        call, service, listOf(step.query)
                    )
                    if (tappedRow) {
                        delay(700L)
                        snap = service.actionExecutor
                            .waitForSettle()
                        plan = DeviceSettingsController
                            .togglePlan(
                                snap.elements.map {
                                    it.toRawNode()
                                },
                                kind, desired
                            )
                        if (plan.decision !=
                            ToggleDecision.NOT_FOUND_SEARCH
                        ) {
                            break
                        }
                    }
                }
            }
        }
        return when (plan.decision) {
            ToggleDecision.ALREADY_IN_DESIRED_STATE ->
                receiptOutcome(
                    call,
                    ReceiptStatus.ALREADY_IN_DESIRED_STATE,
                    plan.detail + " (verified switch state).",
                    screenChanged = false,
                    route = Route.ACCESSIBILITY
                )
            ToggleDecision.BLOCKED_DISABLED ->
                blockedReceipt(call, plan.detail)
            ToggleDecision.STATE_UNKNOWN_OBSERVE ->
                failedReceipt(
                    call,
                    plan.detail + " Settings is open on the " +
                        "$kind row; ask the user to check " +
                        "the switch. Do not claim it changed.",
                    "toggle_state_unknown"
                )
            ToggleDecision.NOT_FOUND_SEARCH ->
                failedReceipt(
                    call,
                    "Failed: $kind switch not found in " +
                        "Settings (deep link + OEM search " +
                        "tried). Do not claim it changed.",
                    "toggle_switch_not_found"
                )
            ToggleDecision.TAP_TO_CHANGE -> {
                val node = plan.node
                val element = node?.let { snap.elementById(it.id) }
                if (element == null) {
                    return failedReceipt(
                        call,
                        "Failed: $kind switch vanished " +
                            "before tapping.",
                        "toggle_switch_vanished"
                    )
                }
                service.actionExecutor.tapElement(
                    element, snap.elements.map { it.toRawNode() }
                )
                delay(600L)
                val after = service.actionExecutor.waitForSettle()
                val verdict = DeviceSettingsController
                    .verifyToggle(
                        after.elements.map { it.toRawNode() },
                        kind, desired
                    )
                receiptOutcome(
                    call, verdict,
                    if (verdict ==
                        ReceiptStatus.VERIFIED_SUCCESS
                    ) {
                        "Done: $kind turned " +
                            (if (desired) "ON" else "OFF") +
                            " (verified switch state)."
                    } else {
                        "Failed: $kind switch state did not " +
                            "verify as " +
                            (if (desired) "ON" else "OFF") +
                            ". Do not claim it changed."
                    },
                    errorReason = "toggle_not_verified",
                    screenChanged = verdict ==
                        ReceiptStatus.VERIFIED_SUCCESS,
                    route = Route.ACCESSIBILITY
                )
            }
        }
    }

    // ---- alarm_control ------------------------------------------

    private suspend fun alarmControlTool(
        call: ToolCall
    ): ToolOutcome {
        val action = actionOf(call)
        val safetyKind = when (action) {
            "delete", "dismiss", "dismiss_timer" ->
                SafetyActionKind.DELETE_ITEM
            "list", "next", "show_alarms", "show_timers" ->
                SafetyActionKind.NAVIGATE
            else -> SafetyActionKind.CHANGE_SETTING
        }
        safetyCheck(
            call, safetyKind,
            targetLabel = "alarm $action " + arg(call, "label")
        )?.let { return it }

        val time = AlarmAndTimerController.parseTimeText(
            arg(call, "time")
        ) ?: run {
            val hour = intArg(call, "hour")
            val minute = intArg(call, "minute")
            if (hour != null && minute != null) {
                hour to minute
            } else {
                null
            }
        }
        val label = arg(call, "label")

        return when (action) {
            "set" -> {
                val (hour, minute) = time ?: return failedReceipt(
                    call,
                    "alarm_control set needs hour+minute " +
                        "or time like '6:00 AM'.",
                    "missing_alarm_time"
                )
                val days = arg(call, "days").split(",")
                    .mapNotNull { raw ->
                        AlarmAndTimerController.parseDays(raw)
                            .firstOrNull()
                    }.toSet()
                val intent = AlarmIntents.setAlarmIntent(
                    hour, minute, label,
                    skipUi = boolArg(call, "skipUi"),
                    days = days
                ) ?: return failedReceipt(
                    call,
                    "Invalid alarm time $hour:$minute.",
                    "invalid_alarm_time"
                )
                launchIntentVerified(
                    call, intent,
                    "Done: alarm set for " +
                        "%02d:%02d".format(hour, minute) +
                        (if (label.isNotBlank()) {
                            " \"$label\""
                        } else {
                            ""
                        }) +
                        " (clock app foreground verified; " +
                        "user may need to confirm in the app).",
                    "clock app"
                )
            }
            "show_alarms" -> launchIntentVerified(
                call, AlarmIntents.showAlarmsIntent(),
                "Done: clock app alarm list opened " +
                    "(foreground verified).",
                "clock app"
            )
            "show_timers" -> launchIntentVerified(
                call, AlarmIntents.showTimersIntent(),
                "Done: clock app timers opened " +
                    "(foreground verified).",
                "clock app"
            )
            "set_timer" -> {
                val seconds = intArg(call, "seconds")
                    ?: return failedReceipt(
                        call,
                        "alarm_control set_timer needs " +
                            "seconds 1..86400.",
                        "missing_timer_seconds"
                    )
                val intent = AlarmIntents.setTimerIntent(
                    seconds, label,
                    skipUi = boolArg(call, "skipUi")
                ) ?: return failedReceipt(
                    call,
                    "Invalid timer seconds $seconds.",
                    "invalid_timer_seconds"
                )
                launchIntentVerified(
                    call, intent,
                    "Done: timer set for " +
                        AlarmAndTimerController
                            .formatDuration(seconds) +
                        " (clock app foreground verified).",
                    "clock app"
                )
            }
            "dismiss" -> {
                val intent = AlarmIntents.dismissAlarmIntent(
                    label = label.ifBlank { null },
                    hour = time?.first,
                    minute = time?.second,
                    all = boolArg(call, "all")
                )
                val launched = runCatching {
                    appContext.startActivity(intent); true
                }.getOrDefault(false)
                if (!launched) {
                    failedReceipt(
                        call,
                        "Failed: no clock app handled " +
                            "dismiss alarm.",
                        "no_clock_app"
                    )
                } else {
                    // Verify by re-reading the alarm list.
                    delay(800L)
                    val entries = readAlarmEntries()
                    val stillOn = entries?.any {
                        it.enabled == true &&
                            (time == null ||
                                (it.hour == time.first &&
                                    it.minute == time.second)) &&
                            (label.isBlank() ||
                                it.label.equals(
                                    label, ignoreCase = true
                                ))
                    }
                    when {
                        entries == null -> failedReceipt(
                            call,
                            "Dismiss intent sent but the " +
                                "alarm list could not be " +
                                "re-read (Accessibility off " +
                                "or clock app not showing). " +
                                "Do not claim it is dismissed.",
                            "dismiss_unverified"
                        )
                        stillOn == true -> failedReceipt(
                            call,
                            "Failed: alarm still shows ON " +
                                "in the clock list. Do not " +
                                "claim it is dismissed.",
                            "dismiss_not_verified"
                        )
                        else -> receiptOutcome(
                            call,
                            ReceiptStatus.VERIFIED_SUCCESS,
                            "Done: alarm dismissed (verified: " +
                                "no matching ON alarm in the " +
                                "re-read list).",
                            screenChanged = true,
                            route = Route.INTENT
                        )
                    }
                }
            }
            "snooze" -> {
                val intent = AlarmIntents.snoozeAlarmIntent(
                    label = label.ifBlank { null },
                    durationMinutes =
                        intArg(call, "durationMinutes")
                )
                val launched = runCatching {
                    appContext.startActivity(intent); true
                }.getOrDefault(false)
                if (launched) {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: snooze intent sent to the " +
                            "clock app" +
                            (intArg(call, "durationMinutes")
                                ?.let { " for $it minute(s)" }
                                ?: "") +
                            ". If no alarm was ringing, " +
                            "nothing snoozed.",
                        screenChanged = true, route = Route.INTENT
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: no clock app handled snooze.",
                        "no_clock_app"
                    )
                }
            }
            "dismiss_timer" -> {
                val intent = AlarmIntents.dismissTimerIntent(
                    label = label.ifBlank { null },
                    all = boolArg(call, "all")
                )
                val launched = runCatching {
                    appContext.startActivity(intent); true
                }.getOrDefault(false)
                if (launched) {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: dismiss-timer intent sent to " +
                            "the clock app.",
                        screenChanged = true, route = Route.INTENT
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: no clock app handled " +
                            "dismiss timer.",
                        "no_clock_app"
                    )
                }
            }
            "list", "next" -> {
                val entries = readAlarmEntries()
                    ?: return accessibilityOffReceipt(
                        call, "reading the alarm list"
                    )
                val listText = AlarmAndTimerController
                    .formatAlarmList(entries)
                val nextText = if (action == "next") {
                    val next = AlarmAndTimerController
                        .nextEnabledAlarm(
                            entries,
                            java.time.LocalDateTime.now()
                        )
                    if (next == null) {
                        "\nNext enabled alarm: none."
                    } else {
                        "\nNext enabled alarm: " +
                            next.first.describe() + " at " +
                            next.second.toString()
                                .replace('T', ' ')
                    }
                } else {
                    ""
                }
                receiptOutcome(
                    call, ReceiptStatus.VERIFIED_SUCCESS,
                    "Alarms (read from the clock app list):\n" +
                        listText + nextText,
                    route = Route.ACCESSIBILITY
                )
            }
            "toggle" -> {
                val (hour, minute) = time
                    ?: return failedReceipt(
                        call,
                        "alarm_control toggle needs the " +
                            "alarm time (hour+minute or time).",
                        "missing_alarm_time"
                    )
                if (!call.args.containsKey("enable")) {
                    return failedReceipt(
                        call,
                        "alarm_control toggle needs " +
                            "enable=true/false.",
                        "missing_desired_state"
                    )
                }
                val desired = boolArg(call, "enable")
                val service = ShadowAccessibilityService.instance
                    ?: return accessibilityOffReceipt(
                        call, "the alarm toggle"
                    )
                val entries = readAlarmEntries()
                    ?: return failedReceipt(
                        call,
                        "Could not read the clock alarm list.",
                        "alarm_list_unreadable"
                    )
                val entry = AlarmAndTimerController.findAlarm(
                    entries, hour, minute, label.ifBlank { null }
                )
                val plan = AlarmAndTimerController.togglePlan(
                    entry, desired
                )
                when (plan.decision) {
                    com.shadow.agent.alarm.AlarmToggleDecision
                        .ALREADY_IN_DESIRED_STATE ->
                        receiptOutcome(
                            call,
                            ReceiptStatus
                                .ALREADY_IN_DESIRED_STATE,
                            plan.detail +
                                " (verified switch state).",
                            screenChanged = false,
                            route = Route.ACCESSIBILITY
                        )
                    com.shadow.agent.alarm.AlarmToggleDecision
                        .ALARM_NOT_FOUND ->
                        failedReceipt(
                            call, plan.detail,
                            "alarm_not_found"
                        )
                    com.shadow.agent.alarm.AlarmToggleDecision
                        .STATE_UNKNOWN_OBSERVE ->
                        failedReceipt(
                            call,
                            plan.detail + " Do not claim " +
                                "the alarm changed.",
                            "alarm_state_unknown"
                        )
                    com.shadow.agent.alarm.AlarmToggleDecision
                        .TAP_SWITCH -> {
                        val alarmEntry = entry
                            ?: return failedReceipt(
                                call,
                                "Alarm vanished before " +
                                    "toggling.",
                                "alarm_not_found"
                            )
                        val snap = service.captureSnapshot()
                        val switchId =
                            alarmEntry.switchNodeId
                                ?: alarmEntry.nodeId
                        val element = switchId?.let {
                            snap.elementById(it)
                        } ?: return failedReceipt(
                            call,
                            "Alarm switch vanished before " +
                                "tapping.",
                            "alarm_switch_vanished"
                        )
                        service.actionExecutor.tapElement(
                            element,
                            snap.elements.map { it.toRawNode() }
                        )
                        delay(600L)
                        val after = AlarmAndTimerController
                            .parseAlarmList(
                                service.actionExecutor
                                    .waitForSettle().elements
                                    .map { it.toRawNode() }
                            )
                        val verdict = AlarmAndTimerController
                            .verifyToggled(after, alarmEntry, desired)
                        receiptOutcome(
                            call, verdict,
                            if (verdict ==
                                ReceiptStatus.VERIFIED_SUCCESS
                            ) {
                                "Done: alarm " +
                                    alarmEntry.formatTime() +
                                    " turned " +
                                    (if (desired) "ON" else "OFF") +
                                    " (verified in re-read list)."
                            } else {
                                "Failed: alarm " +
                                    alarmEntry.formatTime() +
                                    " state did not verify. " +
                                    "Do not claim it changed."
                            },
                            errorReason = "alarm_toggle_not_verified",
                            screenChanged = verdict ==
                                ReceiptStatus.VERIFIED_SUCCESS,
                            route = Route.ACCESSIBILITY
                        )
                    }
                }
            }
            "delete" -> {
                val (hour, minute) = time
                    ?: return failedReceipt(
                        call,
                        "alarm_control delete needs the " +
                            "alarm time (hour+minute or time).",
                        "missing_alarm_time"
                    )
                val service = ShadowAccessibilityService.instance
                    ?: return accessibilityOffReceipt(
                        call, "alarm delete"
                    )
                val entries = readAlarmEntries()
                    ?: return failedReceipt(
                        call,
                        "Could not read the clock alarm list.",
                        "alarm_list_unreadable"
                    )
                val entry = AlarmAndTimerController.findAlarm(
                    entries, hour, minute, label.ifBlank { null }
                ) ?: return failedReceipt(
                    call,
                    "Alarm %02d:%02d not found in the "
                        .format(hour, minute) +
                        "clock list; nothing deleted.",
                    "alarm_not_found"
                )
                // OEM delete flow steps (confirmed already
                // enforced by SafetyMatrix DELETE_ITEM).
                val steps = AlarmAndTimerController.deletePlan(
                    entry, Build.MANUFACTURER
                )
                var note = ""
                for (step in steps.drop(1).dropLast(1)) {
                    val (ok, stepNote) = when (step.toolHint) {
                        "long_press" -> {
                            val snap = service.captureSnapshot()
                            val element = entry.nodeId?.let {
                                snap.elementById(it)
                            }
                            if (element == null) {
                                false to "alarm row vanished"
                            } else {
                                val result = service
                                    .actionExecutor.tapIndexed(
                                        index = element.id,
                                        query = null,
                                        longPress = true
                                    )
                                result.succeeded to result.detail
                            }
                        }
                        else -> tapLabelVerified(
                            call, service,
                            listOf(
                                step.query, "Delete", "Remove",
                                "OK"
                            ).filter { it.isNotBlank() }
                                .distinct()
                        )
                    }
                    note = stepNote
                    if (!ok && step.toolHint == "tap_element" &&
                        step.query == "Delete"
                    ) {
                        // One retry: long-press the row, look
                        // for Delete again.
                        val snap = service.captureSnapshot()
                        entry.nodeId?.let { snap.elementById(it) }
                            ?.let { element ->
                                service.actionExecutor.tapIndexed(
                                    index = element.id,
                                    query = null,
                                    longPress = true
                                )
                            }
                        delay(600L)
                        val retry = tapLabelVerified(
                            call, service,
                            listOf("Delete", "Remove")
                        )
                        if (!retry.first) {
                            return failedReceipt(
                                call,
                                "Failed: Delete control not " +
                                    "found for alarm " +
                                    entry.formatTime() +
                                    " ($note). Nothing was " +
                                    "deleted; do not claim it was.",
                                "alarm_delete_control_not_found"
                            )
                        }
                    }
                    delay(600L)
                    service.actionExecutor.waitForSettle()
                }
                val after = AlarmAndTimerController
                    .parseAlarmList(
                        service.captureSnapshot().elements
                            .map { it.toRawNode() }
                    )
                val verdict = AlarmAndTimerController
                    .verifyDeleted(after, entry)
                receiptOutcome(
                    call, verdict,
                    if (verdict ==
                        ReceiptStatus.VERIFIED_SUCCESS
                    ) {
                        "Done: alarm ${entry.formatTime()} " +
                            "deleted (verified gone from " +
                            "the re-read list)."
                    } else {
                        "Failed: alarm ${entry.formatTime()} " +
                            "still shows in the list. Do " +
                            "not claim it was deleted."
                    },
                    errorReason = "alarm_delete_not_verified",
                    screenChanged = verdict ==
                        ReceiptStatus.VERIFIED_SUCCESS,
                    route = Route.ACCESSIBILITY
                )
            }
            "stopwatch" -> {
                val mode = arg(call, "mode")
                    .ifBlank { "start" }.lowercase()
                val service = ShadowAccessibilityService.instance
                    ?: return accessibilityOffReceipt(
                        call, "the stopwatch"
                    )
                runCatching {
                    appContext.startActivity(
                        AlarmIntents.showAlarmsIntent()
                    )
                }
                delay(900L)
                service.actionExecutor.waitForSettle()
                val (tabOk, tabNote) = tapLabelVerified(
                    call, service, listOf("Stopwatch")
                )
                if (!tabOk) {
                    return failedReceipt(
                        call,
                        "Failed: Stopwatch tab not found " +
                            "in the clock app ($tabNote).",
                        "stopwatch_tab_not_found"
                    )
                }
                delay(600L)
                val control = when (mode) {
                    "pause", "stop" -> "Pause"
                    "reset" -> "Reset"
                    "lap" -> "Lap"
                    else -> "Start"
                }
                val (ok, note) = tapLabelVerified(
                    call, service, listOf(control)
                )
                if (ok) {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: stopwatch $control tapped " +
                            "(verified screen change).",
                        screenChanged = true,
                        route = Route.ACCESSIBILITY
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: stopwatch $control not " +
                            "tapped ($note).",
                        "stopwatch_control_not_found"
                    )
                }
            }
            else -> failedReceipt(
                call,
                "alarm_control action must be set, list, " +
                    "next, toggle, delete, dismiss, snooze, " +
                    "show_alarms, set_timer, show_timers, " +
                    "dismiss_timer or stopwatch.",
                "unknown_alarm_action"
            )
        }
    }

    /**
     * Opens the clock alarm list (if not already there) and
     * parses it. Null when accessibility is off.
     */
    private suspend fun readAlarmEntries(
    ): List<com.shadow.agent.alarm.AlarmEntry>? {
        val service = ShadowAccessibilityService.instance
            ?: return null
        val snap0 = service.captureSnapshot()
        val alreadyClock = snap0.packageName.contains("clock") ||
            snap0.packageName.contains("deskclock")
        if (!alreadyClock) {
            val launched = runCatching {
                appContext.startActivity(
                    AlarmIntents.showAlarmsIntent()
                )
                true
            }.getOrDefault(false)
            if (!launched) return emptyList()
            delay(900L)
        }
        val snap = service.actionExecutor.waitForSettle()
        return AlarmAndTimerController.parseAlarmList(
            snap.elements.map { it.toRawNode() }
        )
    }

    // ---- contacts_comms -----------------------------------------

    private suspend fun contactsCommsTool(
        call: ToolCall
    ): ToolOutcome {
        val action = actionOf(call)
        val query = arg(call, "query").ifBlank {
            arg(call, "name")
        }
        val number = arg(call, "number").ifBlank {
            arg(call, "phone")
        }
        val reader = ContactsProviderReader(appContext)

        suspend fun loadContacts(
        ): Pair<List<ContactEntry>?, ToolOutcome?> {
            return when (val read = reader.readContacts()) {
                is ContactsProviderReader.ReadResult.Ok ->
                    read.value to null
                is ContactsProviderReader.ReadResult
                    .PermissionMissing -> null to permissionReceipt(
                    call,
                    "Contacts permission is not granted. " +
                        "Ask the user to allow Contacts in " +
                        "Android Settings > Apps > Nova > " +
                        "Permissions, then " +
                        "retry. Do not guess the number.",
                    "android.settings.APPLICATION_DETAILS_SETTINGS"
                )
                is ContactsProviderReader.ReadResult.Failed ->
                    null to failedReceipt(
                        call,
                        "Contacts could not be read: " +
                            read.reason,
                        "contacts_read_failed"
                    )
            }
        }

        /** Resolve query/number; ambiguous -> confirmation. */
        suspend fun resolveTarget(
            needConfirmOnAmbiguous: Boolean = true
        ): Pair<ResolveResult?, ToolOutcome?> {
            if (number.isNotBlank() &&
                ContactsAndCommsEngine.isPlausiblePhone(number)
            ) {
                val contacts = loadContacts().first
                    .orEmpty()
                return ContactsAndCommsEngine.resolveByNumber(
                    number, contacts
                ) to null
            }
            if (query.isBlank()) {
                return null to failedReceipt(
                    call,
                    "contacts_comms needs query (contact " +
                        "name) or a plausible number.",
                    "missing_contact_query"
                )
            }
            val (contacts, error) = loadContacts()
            if (contacts == null) return null to error
            val relationships = runCatching {
                val texts = NovaBrainRepository
                    .create(appContext).search("")
                    .map { it.text }
                ContactsAndCommsEngine
                    .relationshipsFromBrainTexts(texts)
            }.getOrDefault(emptyList())
            val result = ContactsAndCommsEngine.resolve(
                query, contacts, relationships,
                last4Hint = arg(call, "last4")
                    .ifBlank { null }
            )
            return when (result.status) {
                ResolveStatus.RESOLVED -> result to null
                ResolveStatus.AMBIGUOUS -> result to
                    if (needConfirmOnAmbiguous) {
                        confirmReceipt(
                            call,
                            result.prompt +
                                " Do not guess the " +
                                "recipient; ask, then retry " +
                                "with last4.",
                            result.candidates.map {
                                it.promptLabel
                            }
                        )
                    } else {
                        null
                    }
                ResolveStatus.NOT_FOUND -> result to
                    failedReceipt(
                        call, result.prompt, "contact_not_found"
                    )
                ResolveStatus.INVALID -> result to
                    failedReceipt(
                        call, result.prompt, "contact_invalid"
                    )
            }
        }

        return when (action) {
            "resolve" -> {
                safetyCheck(
                    call, SafetyActionKind.SEARCH,
                    targetLabel = "contact $query"
                )?.let { return it }
                val (result, error) = resolveTarget()
                if (result == null) return error!!
                val match = result.match
                if (match == null) return error!!
                receiptOutcome(
                    call, ReceiptStatus.VERIFIED_SUCCESS,
                    "Contact resolved: ${match.contact.displayName} " +
                        ContactsAndCommsEngine.maskedPhone(
                            match.phone
                        ) +
                        " (contactId=${match.contact.id}, " +
                        "reason: ${match.reason}). " +
                        "Full number is not shown.",
                    route = Route.INTENT
                )
            }
            "call", "dial", "sms_draft" -> {
                val safetyKind = when (action) {
                    "call" -> SafetyActionKind.CALL
                    "sms_draft" -> SafetyActionKind.SEND_MESSAGE
                    else -> SafetyActionKind.NAVIGATE
                }
                // Resolve first so ambiguity is known to the
                // safety classifier (never guess recipient).
                val (result, error) = resolveTarget()
                if (error != null &&
                    result?.status == ResolveStatus.AMBIGUOUS
                ) {
                    safetyCheck(
                        call, safetyKind,
                        targetLabel = "$action $query",
                        recipientAmbiguous = true
                    )?.let { return it }
                    return error
                }
                if (result?.match == null) {
                    return error ?: failedReceipt(
                        call, "Contact not resolved.",
                        "contact_not_resolved"
                    )
                }
                safetyCheck(
                    call, safetyKind,
                    targetLabel = "$action " +
                        result.match.contact.displayName
                )?.let { return it }
                val explicit = boolArg(call, "confirmed")
                val plan = when (action) {
                    "call" -> ContactsAndCommsEngine.callPlan(
                        result, explicitUserRequest = explicit
                    )
                    "dial" -> ContactsAndCommsEngine.callPlan(
                        result, explicitUserRequest = false
                    )
                    else -> ContactsAndCommsEngine.smsPlan(
                        result, arg(call, "message")
                    )
                }
                // sms draft plan requires confirmation by
                // design; the draft itself never sends, so a
                // confirmed sms_draft executes the plan steps
                // only. Unconfirmed -> ask first.
                if (action == "sms_draft" && !explicit &&
                    !plan.isBlocked
                ) {
                    return confirmReceipt(
                        call,
                        plan.summary +
                            " Ask the user, then retry " +
                            "with confirmed=true. The SMS " +
                            "is only drafted, never sent " +
                            "by Nova.",
                        plan.choices
                    )
                }
                val outcome = executeActionPlan(
                    call,
                    if (action == "sms_draft") {
                        plan.copy(requiresConfirmation = false)
                    } else {
                        plan
                    }
                )
                if (action == "call" && explicit &&
                    !outcome.result.contains("VERIFIED_SUCCESS")
                ) {
                    // In-call state may verify even when the
                    // dialer package name differs by OEM.
                    delay(900L)
                    if (CallAudioHelper(appContext).isInCall()) {
                        return receiptOutcome(
                            call,
                            ReceiptStatus.VERIFIED_SUCCESS,
                            "Done: call placed to " +
                                result.match.contact.displayName +
                                " " +
                                ContactsAndCommsEngine
                                    .maskedPhone(
                                        result.match.phone
                                    ) +
                                " (verified: call active).",
                            screenChanged = true,
                            route = Route.INTENT
                        )
                    }
                }
                outcome
            }
            "save_contact", "edit_contact" -> {
                safetyCheck(
                    call, SafetyActionKind.TYPE_TEXT,
                    targetLabel = "$action " + arg(call, "name")
                )?.let { return it }
                val intent = if (action == "save_contact") {
                    val name = arg(call, "name")
                    val phone = number
                    if (name.isBlank() && phone.isBlank()) {
                        return failedReceipt(
                            call,
                            "save_contact needs name and/or phone.",
                            "missing_contact_fields"
                        )
                    }
                    ContactsAndCommsEngine.saveContactIntent(
                        name, phone, arg(call, "email")
                    )
                } else {
                    val contactId = arg(call, "contactId")
                        .toLongOrNull()
                        ?: return failedReceipt(
                            call,
                            "edit_contact needs contactId " +
                                "from contacts_comms resolve.",
                            "missing_contact_id"
                        )
                    ContactsAndCommsEngine.editContactIntent(
                        contactId,
                        newPhone = number,
                        newName = arg(call, "name")
                    )
                }
                val contactIntent = intent
                    ?: return failedReceipt(
                        call,
                        "Contact name/number is not " +
                            "valid; nothing was opened.",
                        "invalid_contact_fields"
                    )
                launchIntentVerified(
                    call, intentFromSpec(contactIntent),
                    "Done: contacts editor opened with the " +
                        "fields filled (foreground " +
                        "verified). The user must tap Save " +
                        "themselves; Nova never writes " +
                        "contacts silently. Do not claim " +
                        "the contact is saved.",
                    "contacts editor"
                )
            }
            "call_log" -> {
                safetyCheck(
                    call, SafetyActionKind.NAVIGATE,
                    targetLabel = "call log"
                )?.let { return it }
                val limit = (intArg(call, "limit") ?: 10)
                    .coerceIn(1, 50)
                when (val read = reader.readCallLog(limit)) {
                    is ContactsProviderReader.ReadResult.Ok -> {
                        val contacts = loadContacts().first
                            .orEmpty()
                        receiptOutcome(
                            call,
                            ReceiptStatus.VERIFIED_SUCCESS,
                            ContactsAndCommsEngine
                                .formatCallLog(
                                    read.value, contacts, limit
                                ).joinToString("\n")
                                .ifEmpty {
                                    "No call log entries."
                                },
                            route = Route.INTENT
                        )
                    }
                    is ContactsProviderReader.ReadResult
                        .PermissionMissing -> permissionReceipt(
                        call,
                        "Call log permission is not " +
                            "granted. Ask the user to allow " +
                            "Call log in Nova's permission " +
                            "checklist, then retry.",
                        "android.settings." +
                            "APPLICATION_DETAILS_SETTINGS"
                    )
                    is ContactsProviderReader.ReadResult
                        .Failed -> failedReceipt(
                        call,
                        "Call log could not be read: " +
                            read.reason,
                        "call_log_read_failed"
                    )
                }
            }
            "call_control" -> {
                val mode = arg(call, "mode").lowercase()
                    .replace(' ', '_').replace('-', '_')
                val explicit = boolArg(call, "confirmed")
                val safetyKind = when (mode) {
                    "end_call", "reject" ->
                        SafetyActionKind.DELETE_ITEM
                    "answer" -> SafetyActionKind.CALL
                    else -> SafetyActionKind.CHANGE_SETTING
                }
                safetyCheck(
                    call, safetyKind,
                    targetLabel = "call control $mode"
                )?.let { return it }
                val plan = ContactsAndCommsEngine
                    .callControlPlan(
                        when (mode) {
                            "speaker_on" -> "speaker_on"
                            "speaker_off" -> "speaker_off"
                            "mute" -> "mute"
                            "unmute" -> "unmute"
                            "end_call" -> "end"
                            "answer" -> "answer"
                            "reject" -> "reject"
                            else -> mode
                        },
                        explicitUserRequest = explicit
                    )
                if (plan.isBlocked) {
                    return blockedReceipt(
                        call,
                        plan.blockedReason ?: plan.summary
                    )
                }
                val helper = CallAudioHelper(appContext)
                when (mode) {
                    "speaker_on", "speaker_off" -> {
                        val desired = mode == "speaker_on"
                        if (helper.isSpeakerOn() == desired) {
                            receiptOutcome(
                                call,
                                ReceiptStatus
                                    .ALREADY_IN_DESIRED_STATE,
                                "Speaker is already " +
                                    (if (desired) "ON" else "OFF") +
                                    "; not changed.",
                                screenChanged = false,
                                route = Route.INTENT
                            )
                        } else {
                            helper.setSpeaker(desired)
                            delay(300L)
                            if (helper.isSpeakerOn() == desired) {
                                receiptOutcome(
                                    call,
                                    ReceiptStatus
                                        .VERIFIED_SUCCESS,
                                    "Done: speaker verified " +
                                        (if (desired) "ON" else "OFF") +
                                        ".",
                                    screenChanged = true,
                                    route = Route.INTENT
                                )
                            } else {
                                failedReceipt(
                                    call,
                                    "Failed: speaker state " +
                                        "did not verify. Do " +
                                        "not claim it changed.",
                                    "speaker_not_verified"
                                )
                            }
                        }
                    }
                    "mute", "unmute" -> {
                        val desired = mode == "mute"
                        if (helper.isMuted() == desired) {
                            receiptOutcome(
                                call,
                                ReceiptStatus
                                    .ALREADY_IN_DESIRED_STATE,
                                "Microphone is already " +
                                    (if (desired) {
                                        "muted"
                                    } else {
                                        "unmuted"
                                    }) + "; not changed.",
                                screenChanged = false,
                                route = Route.INTENT
                            )
                        } else {
                            helper.setMuted(desired)
                            delay(300L)
                            if (helper.isMuted() == desired) {
                                receiptOutcome(
                                    call,
                                    ReceiptStatus
                                        .VERIFIED_SUCCESS,
                                    "Done: microphone verified " +
                                        (if (desired) {
                                            "muted"
                                        } else {
                                            "unmuted"
                                        }) + ".",
                                    screenChanged = true,
                                    route = Route.INTENT
                                )
                            } else {
                                failedReceipt(
                                    call,
                                    "Failed: mute state did " +
                                        "not verify. Do not " +
                                        "claim it changed.",
                                    "mute_not_verified"
                                )
                            }
                        }
                    }
                    "end_call", "reject" -> {
                        if (!helper.isInCall() &&
                            mode == "end_call"
                        ) {
                            return receiptOutcome(
                                call,
                                ReceiptStatus
                                    .ALREADY_IN_DESIRED_STATE,
                                "No call is active; nothing " +
                                    "to end.",
                                screenChanged = false,
                                route = Route.INTENT
                            )
                        }
                        if (!reader.hasAnswerPhoneCallsPermission()) {
                            return permissionReceipt(
                                call,
                                "Ending/rejecting a call " +
                                    "needs the Answer phone " +
                                    "calls permission. Ask " +
                                    "the user to allow it in " +
                                    "Nova's permission " +
                                    "checklist, then retry.",
                                "android.settings." +
                                    "APPLICATION_DETAILS_SETTINGS"
                            )
                        }
                        val done = helper.endCall()
                        delay(700L)
                        if (done && !helper.isInCall()) {
                            receiptOutcome(
                                call,
                                ReceiptStatus.VERIFIED_SUCCESS,
                                "Done: call ended (verified: " +
                                    "no active call).",
                                screenChanged = true,
                                route = Route.INTENT
                            )
                        } else {
                            failedReceipt(
                                call,
                                "Failed: call did not " +
                                    "verify as ended. Do not " +
                                    "claim it ended.",
                                "end_call_not_verified"
                            )
                        }
                    }
                    "answer" -> {
                        if (!reader.hasAnswerPhoneCallsPermission()) {
                            return permissionReceipt(
                                call,
                                "Answering a call needs " +
                                    "the Answer phone calls " +
                                    "permission. Ask the user " +
                                    "to allow it in Android " +
                                    "Settings > Apps > Nova > " +
                                    "Permissions, " +
                                    "then retry.",
                                "android.settings." +
                                    "APPLICATION_DETAILS_SETTINGS"
                            )
                        }
                        val done = helper.answerCall()
                        delay(700L)
                        if (done && helper.isInCall()) {
                            receiptOutcome(
                                call,
                                ReceiptStatus.VERIFIED_SUCCESS,
                                "Done: call answered " +
                                    "(verified: call active).",
                                screenChanged = true,
                                route = Route.INTENT
                            )
                        } else {
                            failedReceipt(
                                call,
                                "Failed: call did not " +
                                    "verify as answered " +
                                    "(maybe nothing was " +
                                    "ringing). Do not claim " +
                                    "it was answered.",
                                "answer_not_verified"
                            )
                        }
                    }
                    else -> failedReceipt(
                        call,
                        "call_control mode must be " +
                            "speaker_on, speaker_off, mute, " +
                            "unmute, end_call, answer or reject.",
                        "unknown_call_control_mode"
                    )
                }
            }
            else -> failedReceipt(
                call,
                "contacts_comms action must be resolve, " +
                    "call, dial, sms_draft, save_contact, " +
                    "edit_contact, call_log or call_control.",
                "unknown_contacts_action"
            )
        }
    }

    // ---- notification_control -----------------------------------

    private suspend fun notificationControlTool(
        call: ToolCall
    ): ToolOutcome {
        val action = actionOf(call)
        val service = NovaNotificationService.instance

        fun items(): List<NotificationItem> =
            service?.activeNotificationSummaries(50)
                ?.map { summary ->
                    NotificationItem(
                        key = summary.key,
                        packageName = summary.packageName,
                        appLabel = runCatching {
                            appContext.packageManager
                                .getApplicationLabel(
                                    appContext.packageManager
                                        .getApplicationInfo(
                                            summary.packageName, 0
                                        )
                                ).toString()
                        }.getOrDefault(summary.packageName),
                        title = summary.title,
                        text = summary.text,
                        postTimeMs = summary.postTimeMs,
                        isClearable = summary.isClearable,
                        hasReplyAction = summary.hasReplyAction,
                        hasContentIntent =
                            summary.hasContentIntent
                    )
                }.orEmpty()

        if (action in setOf("share_text", "clipboard")) {
            safetyCheck(
                call,
                if (action == "share_text") {
                    SafetyActionKind.SHARE_EXTERNAL
                } else {
                    SafetyActionKind.COPY_TEXT
                },
                targetLabel = action
            )?.let { return it }
            return if (action == "share_text") {
                val plan = NotificationControlLogic.sharePlan(
                    arg(call, "text"),
                    arg(call, "subject")
                )
                executeActionPlan(call, plan)
            } else {
                val read = ClipboardReader(appContext)
                    .readExplicit()
                val rawText = read.text
                when {
                    rawText != null -> {
                        val verdict = NotificationControlLogic
                            .clipboardVerdict(rawText)
                        if (verdict.allowed &&
                            verdict.text != null
                        ) {
                            receiptOutcome(
                                call,
                                ReceiptStatus.VERIFIED_SUCCESS,
                                "Clipboard text: " + verdict.text,
                                route = Route.INTENT
                            )
                        } else {
                            blockedReceipt(
                                call,
                                verdict.reason
                                    ?: "Clipboard text refused."
                            )
                        }
                    }
                    read.blockedReason != null &&
                        read.blockedReason.contains(
                            "empty", ignoreCase = true
                        ) -> receiptOutcome(
                        call,
                        ReceiptStatus.ALREADY_IN_DESIRED_STATE,
                        "Clipboard is empty.",
                        screenChanged = false,
                        route = Route.INTENT
                    )
                    else -> blockedReceipt(
                        call,
                        read.blockedReason
                            ?: "Clipboard could not be read."
                    )
                }
            }
        }

        if (service == null) {
            return permissionReceipt(
                call,
                "Notification access is not granted, so " +
                    "notifications cannot be read or " +
                    "controlled. Ask the user to enable " +
                    "Nova notification access, then retry. " +
                    "Do not claim there are no notifications.",
                "android.settings." +
                    "ACTION_NOTIFICATION_LISTENER_SETTINGS"
            )
        }

        val current = items()
        val index = intArg(call, "index")
        val appQuery = arg(call, "app")

        fun pick(): Pair<NotificationItem?, ToolOutcome?> {
            if (index != null) {
                val item = current.getOrNull(index)
                return item to if (item == null) {
                    failedReceipt(
                        call,
                        "No notification at index $index " +
                            "(${current.size} active). List " +
                            "again first.",
                        "notification_index_not_found"
                    )
                } else {
                    null
                }
            }
            if (appQuery.isBlank()) {
                return null to confirmReceipt(
                    call,
                    "Which app's notification? List first " +
                        "or pass app/index. Do not guess.",
                    NotificationControlLogic
                        .groupByApp(current)
                        .map { it.appLabel }
                )
            }
            val (item, prompt) = NotificationControlLogic
                .pickOne(current, appQuery)
            return item to if (item == null) {
                confirmReceipt(
                    call, prompt,
                    NotificationControlLogic
                        .filterByApp(current, appQuery)
                        .map { it.appLabel + ": " + it.title }
                )
            } else {
                null
            }
        }

        return when (action) {
            "summary", "list" -> {
                safetyCheck(
                    call, SafetyActionKind.NAVIGATE,
                    targetLabel = "notifications $action"
                )?.let { return it }
                val limit = (intArg(call, "limit") ?: 20)
                    .coerceIn(1, 50)
                val body = if (action == "summary") {
                    NotificationControlLogic.summarize(
                        current, maxGroups = 10
                    )
                } else {
                    if (current.isEmpty()) {
                        "No active notifications."
                    } else {
                        current.take(limit)
                            .mapIndexed { i, item ->
                                "[$i] ${item.appLabel}: " +
                                    "${item.title} — ${item.text}" +
                                    if (!item.isClearable) {
                                        " (ongoing, cannot dismiss)"
                                    } else {
                                        ""
                                    } +
                                    if (item.hasReplyAction) {
                                        " (reply possible)"
                                    } else {
                                        ""
                                    }
                            }.joinToString("\n")
                    }
                }
                receiptOutcome(
                    call, ReceiptStatus.VERIFIED_SUCCESS,
                    body, route = Route.INTENT
                )
            }
            "open" -> {
                val (item, error) = pick()
                if (item == null) return error!!
                safetyCheck(
                    call, SafetyActionKind.OPEN_APP,
                    targetLabel = "notification " + item.appLabel
                )?.let { return it }
                val plan = NotificationControlLogic.planAction(
                    item, NotificationAction.OPEN,
                    explicitUserRequest = boolArg(
                        call, "confirmed"
                    )
                )
                if (plan.isBlocked) {
                    return blockedReceipt(
                        call, plan.blockedReason ?: plan.summary
                    )
                }
                val before = ShadowAccessibilityService.instance
                    ?.activeWindowInfo()?.first.orEmpty()
                if (!service.openByKey(item.key)) {
                    return failedReceipt(
                        call,
                        "Failed: ${item.appLabel} " +
                            "notification could not be opened.",
                        "notification_open_failed"
                    )
                }
                val serviceA11y = ShadowAccessibilityService
                    .instance
                if (serviceA11y == null) {
                    return permissionReceipt(
                        call,
                        "Notification tap sent but the " +
                            "result cannot be verified " +
                            "without Accessibility. Do not " +
                            "claim the app opened.",
                        "android.settings.ACCESSIBILITY_SETTINGS"
                    )
                }
                val poll = pollForeground(
                    serviceA11y, before, "",
                    setOf(item.packageName),
                    OPEN_URL_SETTLE_MS
                )
                if (poll.verified) {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: opened ${item.appLabel} " +
                            "notification (foreground " +
                            "verified: ${poll.afterPackage}).",
                        screenChanged = true,
                        route = Route.INTENT
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: ${item.appLabel} did not " +
                            "come to foreground after " +
                            "tapping its notification. Do " +
                            "not claim it opened.",
                        "notification_open_unverified"
                    )
                }
            }
            "reply" -> {
                val (item, error) = pick()
                if (item == null) return error!!
                safetyCheck(
                    call, SafetyActionKind.SEND_MESSAGE,
                    targetLabel = "notification reply " +
                        item.appLabel
                )?.let { return it }
                val plan = NotificationControlLogic.planAction(
                    item, NotificationAction.REPLY,
                    replyText = arg(call, "text"),
                    explicitUserRequest = boolArg(
                        call, "confirmed"
                    )
                )
                if (plan.isBlocked) {
                    return blockedReceipt(
                        call, plan.blockedReason ?: plan.summary
                    )
                }
                if (plan.requiresConfirmation &&
                    !boolArg(call, "confirmed")
                ) {
                    return confirmReceipt(
                        call,
                        plan.summary + " Ask the user, then " +
                            "retry with confirmed=true.",
                        plan.choices
                    )
                }
                val sent = service.replyByKey(
                    item.key, arg(call, "text")
                )
                if (!sent) {
                    return failedReceipt(
                        call,
                        "Failed: reply to ${item.appLabel} " +
                            "could not be sent. Do not " +
                            "claim it was sent.",
                        "notification_reply_failed"
                    )
                }
                delay(500L)
                val after = items()
                val stillSame = after.any {
                    it.key == item.key &&
                        it.postTimeMs == item.postTimeMs
                }
                receiptOutcome(
                    call,
                    if (stillSame) {
                        ReceiptStatus.FAILED_NO_EFFECT
                    } else {
                        ReceiptStatus.VERIFIED_SUCCESS
                    },
                    if (stillSame) {
                        "Reply action was sent but the " +
                            "notification still shows " +
                            "unchanged; do not claim the " +
                            "reply was delivered."
                    } else {
                        "Done: reply sent to " +
                            "${item.appLabel} (verified: " +
                            "notification updated/gone)."
                    },
                    errorReason = "notification_reply_unverified",
                    screenChanged = !stillSame,
                    route = Route.INTENT
                )
            }
            "dismiss", "mark_read" -> {
                val (item, error) = pick()
                if (item == null) return error!!
                safetyCheck(
                    call, SafetyActionKind.DELETE_ITEM,
                    targetLabel = "$action notification " +
                        item.appLabel
                )?.let { return it }
                val plan = NotificationControlLogic.planAction(
                    item,
                    if (action == "dismiss") {
                        NotificationAction.DISMISS
                    } else {
                        NotificationAction.MARK_READ
                    },
                    explicitUserRequest = boolArg(
                        call, "confirmed"
                    )
                )
                if (plan.isBlocked) {
                    return blockedReceipt(
                        call, plan.blockedReason ?: plan.summary
                    )
                }
                if (plan.requiresConfirmation &&
                    !boolArg(call, "confirmed")
                ) {
                    return confirmReceipt(
                        call,
                        plan.summary + " Ask the user, then " +
                            "retry with confirmed=true.",
                        plan.choices
                    )
                }
                val gone = service.dismissByKey(item.key)
                if (gone) {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: ${item.appLabel} notification " +
                            (if (action == "dismiss") {
                                "dismissed"
                            } else {
                                "marked read (dismissed)"
                            }) +
                            " (verified gone).",
                        screenChanged = true,
                        route = Route.INTENT
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: ${item.appLabel} " +
                            "notification did not verify " +
                            "as gone. Do not claim it was " +
                            "dismissed.",
                        "notification_dismiss_unverified"
                    )
                }
            }
            else -> failedReceipt(
                call,
                "notification_control action must be " +
                    "summary, list, open, reply, dismiss, " +
                    "mark_read, share_text or clipboard.",
                "unknown_notification_action"
            )
        }
    }

    // ---- social_control -----------------------------------------

    private suspend fun socialControlTool(
        call: ToolCall
    ): ToolOutcome {
        val action = actionOf(call)
        val appRaw = arg(call, "app")
        val app = SocialAppControllerLogic.resolveApp(appRaw)
            ?: SocialAppControllerLogic.appForPackage(appRaw)
        val explicit = boolArg(call, "confirmed")

        if (action in setOf("whatsapp_draft", "telegram_draft")) {
            safetyCheck(
                call, SafetyActionKind.SEND_MESSAGE,
                targetLabel = action
            )?.let { return it }
            val spec = if (action == "whatsapp_draft") {
                SocialAppControllerLogic.whatsAppDraftIntent(
                    arg(call, "number"), arg(call, "message")
                )
            } else {
                SocialAppControllerLogic.telegramDraftIntent(
                    arg(call, "username"), arg(call, "message")
                )
            } ?: return failedReceipt(
                call,
                if (action == "whatsapp_draft") {
                    "whatsapp_draft needs a plausible phone " +
                        "number with country code."
                } else {
                    "telegram_draft needs a valid public " +
                        "username."
                },
                "invalid_draft_target"
            )
            return launchIntentVerified(
                call, intentFromSpec(spec),
                "Done: draft opened in " +
                    (if (action == "whatsapp_draft") {
                        "WhatsApp"
                    } else {
                        "Telegram"
                    }) +
                    " with the message filled (foreground " +
                    "verified). It is NOT sent; the user " +
                    "taps Send. Do not claim it was sent.",
                "chat app"
            )
        }

        if (app == null) {
            return failedReceipt(
                call,
                "social_control app must be WhatsApp, " +
                    "WhatsApp Business, Telegram, Instagram, " +
                    "Facebook or Messenger.",
                "unknown_social_app"
            )
        }

        return when (action) {
            "open" -> {
                safetyCheck(
                    call, SafetyActionKind.OPEN_APP,
                    targetLabel = app.displayName
                )?.let { return it }
                executeActionPlan(
                    call,
                    SocialAppControllerLogic.openAppPlan(app)
                )
            }
            "tab" -> {
                safetyCheck(
                    call, SafetyActionKind.NAVIGATE,
                    targetLabel = app.displayName + " tab"
                )?.let { return it }
                executeActionPlan(
                    call,
                    SocialAppControllerLogic.tabPlan(
                        app, arg(call, "tab")
                    )
                )
            }
            "search" -> {
                safetyCheck(
                    call, SafetyActionKind.SEARCH,
                    targetLabel = app.displayName + " search"
                )?.let { return it }
                executeActionPlan(
                    call,
                    SocialAppControllerLogic.searchPlan(
                        app, arg(call, "query")
                    )
                )
            }
            "draft_message" -> {
                val name = arg(call, "name")
                val message = arg(call, "message")
                    .ifBlank { arg(call, "text") }
                safetyCheck(
                    call, SafetyActionKind.TYPE_TEXT,
                    targetLabel = "draft to $name on " +
                        app.displayName
                )?.let { return it }
                if (name.isBlank()) {
                    return failedReceipt(
                        call,
                        "draft_message needs name (the " +
                            "chat header to verify). Open " +
                            "the exact chat first; Nova " +
                            "never guesses the chat.",
                        "missing_chat_name"
                    )
                }
                val plan = SocialAppControllerLogic
                    .draftMessagePlan(app, name, message)
                if (plan.isBlocked) {
                    return blockedReceipt(
                        call, plan.blockedReason ?: plan.summary
                    )
                }
                if (!explicit) {
                    return confirmReceipt(
                        call,
                        plan.summary + ": header will be " +
                            "verified before typing; draft " +
                            "only, never sent. Ask the " +
                            "user, then retry with " +
                            "confirmed=true.",
                        plan.choices
                    )
                }
                executeActionPlan(
                    call,
                    plan.copy(requiresConfirmation = false)
                )
            }
            "send" -> {
                val name = arg(call, "name")
                safetyCheck(
                    call, SafetyActionKind.SEND_MESSAGE,
                    targetLabel = "send on " + app.displayName +
                        if (name.isNotBlank()) {
                            " to $name"
                        } else {
                            ""
                        }
                )?.let { return it }
                val service = ShadowAccessibilityService.instance
                    ?: return accessibilityOffReceipt(
                        call, "social send"
                    )
                if (name.isNotBlank()) {
                    val snap = service.captureSnapshot()
                    val headerTexts = snap.elements
                        .filter { it.bounds.top < 500 }
                        .flatMap {
                            listOf(it.text, it.contentDesc)
                        }.filter { it.isNotBlank() }
                    val check = SocialAppControllerLogic
                        .verifyChatHeader(name, headerTexts)
                    if (!check.mayType) {
                        return blockedReceipt(
                            call,
                            "Chat header does not verify " +
                                "as \"$name\" (${check.reason}). " +
                                "Nothing was sent; open the " +
                                "exact chat first."
                        )
                    }
                }
                val plan = SocialAppControllerLogic.sendStep(
                    app, explicitSendRequest = explicit
                )
                if (plan.isBlocked) {
                    return confirmReceipt(
                        call,
                        plan.blockedReason ?: plan.summary,
                        plan.choices
                    )
                }
                executeActionPlan(call, plan)
            }
            "engage" -> {
                val engagement = when (
                    arg(call, "engagement").lowercase()
                ) {
                    "like" -> SocialEngagement.LIKE
                    "comment" -> SocialEngagement.COMMENT
                    "follow" -> SocialEngagement.FOLLOW
                    "share" -> SocialEngagement.SHARE
                    "post" -> SocialEngagement.POST
                    "react" -> SocialEngagement.REACT
                    else -> return failedReceipt(
                        call,
                        "engage needs engagement like, " +
                            "comment, follow, share, post " +
                            "or react.",
                        "unknown_engagement"
                    )
                }
                val safetyKind = when (engagement) {
                    SocialEngagement.POST ->
                        SafetyActionKind.PUBLIC_POST
                    SocialEngagement.COMMENT ->
                        SafetyActionKind.PUBLIC_COMMENT
                    SocialEngagement.SHARE ->
                        SafetyActionKind.SHARE_EXTERNAL
                    else -> SafetyActionKind.TAP_GENERIC
                }
                safetyCheck(
                    call, safetyKind,
                    targetLabel = engagement.name.lowercase() +
                        " on " + app.displayName
                )?.let { return it }
                val plan = SocialAppControllerLogic
                    .engagementPlan(
                        app, engagement,
                        userWording = arg(call, "userWording"),
                        explicitUserRequest = explicit,
                        text = arg(call, "text")
                            .ifBlank { arg(call, "message") }
                    )
                if (plan.isBlocked) {
                    return blockedReceipt(
                        call, plan.blockedReason ?: plan.summary
                    )
                }
                executeActionPlan(call, plan)
            }
            else -> failedReceipt(
                call,
                "social_control action must be open, tab, " +
                    "search, draft_message, send, engage, " +
                    "whatsapp_draft or telegram_draft.",
                "unknown_social_action"
            )
        }
    }

    // ---- browser_control ----------------------------------------

    private suspend fun browserControlTool(
        call: ToolCall
    ): ToolOutcome {
        val action = actionOf(call)
        val expectedUrl = arg(call, "expectedUrl")

        suspend fun verifyExpectedPage(
        ): ToolOutcome? {
            if (expectedUrl.isBlank()) return null
            val service = ShadowAccessibilityService.instance
                ?: return accessibilityOffReceipt(
                    call, "browser page verification"
                )
            val labels = screenLabels(service)
            val actualUrl = labels.firstOrNull {
                it.contains(".") && !it.contains(" ")
            }.orEmpty()
            val check = BrowserControllerLogic.verifyPage(
                expectedUrl = expectedUrl,
                actualUrl = if (actualUrl.startsWith("http")) {
                    actualUrl
                } else {
                    "https://$actualUrl"
                },
                actualTitle = labels.firstOrNull().orEmpty()
            )
            return if (check.mayInteract) {
                null
            } else {
                blockedReceipt(
                    call,
                    "Page does not verify as $expectedUrl " +
                        "(${check.reason}). Nothing was " +
                        "tapped or filled."
                )
            }
        }

        return when (action) {
            "open" -> {
                safetyCheck(
                    call, SafetyActionKind.NAVIGATE,
                    targetLabel = "browser open " +
                        arg(call, "url").ifBlank {
                            arg(call, "query")
                        }
                )?.let { return it }
                executeActionPlan(
                    call,
                    BrowserControllerLogic.openPlan(
                        arg(call, "url").ifBlank {
                            arg(call, "query")
                        }
                    )
                )
            }
            "search" -> {
                safetyCheck(
                    call, SafetyActionKind.SEARCH,
                    targetLabel = "browser search"
                )?.let { return it }
                executeActionPlan(
                    call,
                    BrowserControllerLogic.searchPlan(
                        arg(call, "query")
                    )
                )
            }
            "back", "forward", "reload", "new_tab",
            "close_tab", "next_tab", "previous_tab",
            "address_bar" -> {
                val nav = when (action) {
                    "back" -> BrowserControllerLogic
                        .BrowserNav.BACK
                    "forward" -> BrowserControllerLogic
                        .BrowserNav.FORWARD
                    "reload" -> BrowserControllerLogic
                        .BrowserNav.RELOAD
                    "new_tab" -> BrowserControllerLogic
                        .BrowserNav.NEW_TAB
                    "close_tab" -> BrowserControllerLogic
                        .BrowserNav.CLOSE_TAB
                    "next_tab" -> BrowserControllerLogic
                        .BrowserNav.NEXT_TAB
                    "previous_tab" -> BrowserControllerLogic
                        .BrowserNav.PREVIOUS_TAB
                    else -> BrowserControllerLogic
                        .BrowserNav.ADDRESS_BAR
                }
                safetyCheck(
                    call,
                    if (action == "close_tab") {
                        SafetyActionKind.DELETE_ITEM
                    } else {
                        SafetyActionKind.NAVIGATE
                    },
                    targetLabel = "browser $action"
                )?.let { return it }
                executeActionPlan(
                    call, BrowserControllerLogic.navPlan(nav)
                )
            }
            "find_in_page" -> {
                safetyCheck(
                    call, SafetyActionKind.SEARCH,
                    targetLabel = "find in page"
                )?.let { return it }
                executeActionPlan(
                    call,
                    BrowserControllerLogic.findInPagePlan(
                        arg(call, "query")
                    )
                )
            }
            "read_page" -> {
                safetyCheck(
                    call, SafetyActionKind.NAVIGATE,
                    targetLabel = "read page"
                )?.let { return it }
                verifyExpectedPage()?.let { return it }
                executeActionPlan(
                    call, BrowserControllerLogic.readPagePlan()
                )
            }
            "click" -> {
                val label = arg(call, "label")
                safetyCheck(
                    call, SafetyActionKind.TAP_GENERIC,
                    targetLabel = label
                )?.let { return it }
                verifyExpectedPage()?.let { return it }
                executeActionPlan(
                    call,
                    BrowserControllerLogic.clickPlan(
                        label, expectedUrl
                    ),
                    guardShopping = true
                )
            }
            "fill_form" -> {
                val fieldLabel = arg(call, "fieldLabel")
                val fieldValue = arg(call, "fieldValue")
                safetyCheck(
                    call, SafetyActionKind.TYPE_TEXT,
                    targetLabel = "fill $fieldLabel",
                    targetIsPassword = BrowserControllerLogic
                        .isPasswordField(fieldLabel, false)
                )?.let { return it }
                verifyExpectedPage()?.let { return it }
                val plan = BrowserControllerLogic.fillFormPlan(
                    listOf(BrowserControllerLogic.FormField(fieldLabel, fieldValue)),
                    expectedUrl
                )
                if (plan.isBlocked) {
                    return blockedReceipt(
                        call, plan.blockedReason ?: plan.summary
                    )
                }
                executeActionPlan(call, plan)
            }
            else -> failedReceipt(
                call,
                "browser_control action must be open, " +
                    "search, back, forward, reload, " +
                    "new_tab, close_tab, next_tab, " +
                    "previous_tab, address_bar, " +
                    "find_in_page, read_page, click or " +
                    "fill_form.",
                "unknown_browser_action"
            )
        }
    }

    // ---- everyday_control ---------------------------------------

    private suspend fun everydayControlTool(
        call: ToolCall
    ): ToolOutcome {
        val action = actionOf(call)
        val explicit = boolArg(call, "confirmed")
        val query = arg(call, "query")

        return when (action) {
            "youtube_search", "youtube_play" -> {
                safetyCheck(
                    call, SafetyActionKind.SEARCH,
                    targetLabel = "youtube $query"
                )?.let { return it }
                executeActionPlan(
                    call,
                    EverydayAppsLogic.youtubeSearchPlayPlan(
                        query,
                        autoPlayFirst = action == "youtube_play"
                    )
                )
            }
            "music_play" -> {
                safetyCheck(
                    call, SafetyActionKind.SEARCH,
                    targetLabel = "music $query"
                )?.let { return it }
                val appPackage = arg(call, "appPackage")
                    .ifBlank {
                        "com.google.android.apps.youtube.music"
                    }
                executeActionPlan(
                    call,
                    EverydayAppsLogic.musicSearchPlayPlan(
                        query, appPackage
                    )
                )
            }
            "playback" -> {
                val mode = arg(call, "mode").lowercase()
                    .replace(' ', '_').replace('-', '_')
                safetyCheck(
                    call, SafetyActionKind.TAP_GENERIC,
                    targetLabel = "playback $mode"
                )?.let { return it }
                val service = ShadowAccessibilityService.instance
                if (mode == "skip_ad") {
                    val labels = service?.let {
                        screenLabels(it)
                    }.orEmpty()
                    val plan = EverydayAppsLogic.playbackPlan(
                        EverydayAppsLogic.PlaybackAction.SKIP_AD,
                        skipAdVisible = EverydayAppsLogic
                            .isSkipAdVisible(labels)
                    )
                    return if (plan.isBlocked) {
                        failedReceipt(
                            call,
                            plan.blockedReason ?: plan.summary,
                            "skip_ad_not_visible"
                        )
                    } else {
                        executeActionPlan(call, plan)
                    }
                }
                val seekSeconds = (intArg(call, "seekSeconds")
                    ?: 10).coerceIn(5, 120)
                val rawAction = when (mode) {
                    "play" -> "play"
                    "pause" -> "pause"
                    "next" -> "next"
                    "previous" -> "previous"
                    "seek_forward" -> "seek_forward_$seekSeconds"
                    "seek_back" -> "seek_back_$seekSeconds"
                    else -> return failedReceipt(
                        call,
                        "playback mode must be play, pause, " +
                            "next, previous, seek_forward, " +
                            "seek_back or skip_ad.",
                        "unknown_playback_mode"
                    )
                }
                val helper = MediaControllerHelper(appContext)
                val beforeSummary = helper.nowPlayingSummary()
                val dispatched = helper.dispatch(rawAction)
                if (dispatched) {
                    delay(500L)
                    val afterSummary = helper.nowPlayingSummary()
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: playback $mode dispatched to " +
                            "the active media session" +
                            (afterSummary?.let {
                                " (now playing: $it)"
                            } ?: beforeSummary?.let {
                                " (was: $it)"
                            } ?: "") + ".",
                        screenChanged = true, route = Route.INTENT
                    )
                } else if (service != null &&
                    mode in setOf(
                        "play", "pause", "next", "previous"
                    )
                ) {
                    // No media session: try the visible control.
                    val planAction = when (mode) {
                        "play" -> EverydayAppsLogic
                            .PlaybackAction.PLAY
                        "pause" -> EverydayAppsLogic
                            .PlaybackAction.PAUSE
                        "next" -> EverydayAppsLogic
                            .PlaybackAction.NEXT
                        else -> EverydayAppsLogic
                            .PlaybackAction.PREVIOUS
                    }
                    executeActionPlan(
                        call,
                        EverydayAppsLogic.playbackPlan(planAction)
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: no active media session " +
                            "accepted playback $mode. Do " +
                            "not claim playback changed.",
                        "no_media_session"
                    )
                }
            }
            "maps_navigate", "maps_search" -> {
                val destination = arg(call, "destination")
                    .ifBlank { query }
                safetyCheck(
                    call, SafetyActionKind.NAVIGATE,
                    targetLabel = "maps $destination"
                )?.let { return it }
                if (destination.isBlank()) {
                    return failedReceipt(
                        call,
                        "maps needs destination/place name.",
                        "missing_destination"
                    )
                }
                if (action == "maps_search") {
                    val spec = EverydayAppsLogic
                        .mapsSearchIntent(destination)
                        ?: return failedReceipt(
                            call, "Invalid place name.",
                            "invalid_place"
                        )
                    launchIntentVerified(
                        call, intentFromSpec(spec),
                        "Done: Maps search opened for " +
                            "\"$destination\" (foreground " +
                            "verified). Read the results " +
                            "before claiming anything.",
                        "Maps"
                    )
                } else {
                    val travelMode = when (
                        arg(call, "mode").lowercase()
                    ) {
                        "walking" -> EverydayAppsLogic
                            .TravelMode.WALKING
                        "transit" -> EverydayAppsLogic
                            .TravelMode.TRANSIT
                        "bicycling", "cycling" ->
                            EverydayAppsLogic
                                .TravelMode.BICYCLING
                        else -> EverydayAppsLogic
                            .TravelMode.DRIVING
                    }
                    val specs = EverydayAppsLogic.mapsNavIntents(
                        destination, travelMode
                    )
                    var last: ToolOutcome? = null
                    for (spec in specs) {
                        val outcome = launchIntentVerified(
                            call, intentFromSpec(spec),
                            "Done: navigation to " +
                                "\"$destination\" opened " +
                                "(${travelMode.name.lowercase()}" +
                                ", foreground verified). " +
                                "Read the route before " +
                                "claiming ETA/distance.",
                            "Maps"
                        )
                        if (outcome.result.contains(
                                "\"receiptStatus\":" +
                                    "\"VERIFIED_SUCCESS\""
                            )
                        ) {
                            return outcome
                        }
                        last = outcome
                        if (outcome.result.contains(
                                "PERMISSION_MISSING"
                            )
                        ) {
                            return outcome
                        }
                    }
                    last ?: failedReceipt(
                        call, "Could not open Maps.",
                        "maps_open_failed"
                    )
                }
            }
            "calendar_create", "calendar_edit" -> {
                safetyCheck(
                    call, SafetyActionKind.TYPE_TEXT,
                    targetLabel = "calendar " +
                        arg(call, "title")
                )?.let { return it }
                val begin = VerifiedContract.calendarBeginMillis(
                    arg(call, "beginIso"),
                    java.time.ZoneId.systemDefault().id
                ) ?: return failedReceipt(
                    call,
                    "calendar needs beginIso like " +
                        "2026-12-31T10:00 (local time).",
                    "invalid_begin_time"
                )
                val duration = (intArg(
                    call, "durationMinutes"
                ) ?: 60).coerceIn(1, 10_080)
                val draft = EverydayAppsLogic.CalendarEventDraft(
                    title = arg(call, "title"),
                    beginMs = begin,
                    endMs = begin + duration * 60_000L,
                    description = arg(call, "description"),
                    location = arg(call, "location")
                )
                val plan = if (action == "calendar_create") {
                    EverydayAppsLogic.createEventPlan(draft)
                } else {
                    val eventId = arg(call, "eventId")
                        .toLongOrNull()
                        ?: return failedReceipt(
                            call,
                            "calendar_edit needs eventId.",
                            "missing_event_id"
                        )
                    EverydayAppsLogic.editEventPlan(
                        eventId, draft
                    )
                }
                if (plan.isBlocked) {
                    return blockedReceipt(
                        call, plan.blockedReason ?: plan.summary
                    )
                }
                if (!explicit) {
                    return confirmReceipt(
                        call,
                        plan.summary + ": editor will open " +
                            "filled; user taps Save. Ask, " +
                            "then retry with confirmed=true.",
                        plan.choices
                    )
                }
                executeActionPlan(
                    call,
                    plan.copy(requiresConfirmation = false)
                )
            }
            "calendar_delete" -> {
                safetyCheck(
                    call, SafetyActionKind.DELETE_ITEM,
                    targetLabel = "calendar event " +
                        arg(call, "title")
                )?.let { return it }
                val eventId = arg(call, "eventId").toLongOrNull()
                    ?: return failedReceipt(
                        call,
                        "calendar_delete needs eventId.",
                        "missing_event_id"
                    )
                val plan = EverydayAppsLogic.deleteEventPlan(
                    eventId, arg(call, "title"),
                    explicitUserRequest = explicit
                )
                if (plan.isBlocked) {
                    return confirmReceipt(
                        call,
                        plan.blockedReason ?: plan.summary,
                        plan.choices
                    )
                }
                val outcome = executeActionPlan(
                    call,
                    plan.copy(requiresConfirmation = false)
                )
                if (!outcome.result.contains("VERIFIED_SUCCESS")) {
                    return outcome
                }
                // Delete usually asks in a dialog: tap the
                // dialog's Delete/OK only because the user
                // explicitly confirmed this delete.
                val service = ShadowAccessibilityService.instance
                if (service != null) {
                    val labels = screenLabels(service)
                    if (labels.any {
                            it.equals(
                                "Delete", ignoreCase = true
                            ) || it.contains(
                                "delete this event",
                                ignoreCase = true
                            )
                        }
                    ) {
                        tapLabelVerified(
                            call, service,
                            listOf("Delete", "OK")
                        )
                        delay(600L)
                    }
                }
                receiptOutcome(
                    call, ReceiptStatus.VERIFIED_SUCCESS,
                    "Done: calendar event delete flow " +
                        "completed (event opened, Delete " +
                        "tapped with explicit confirmation). " +
                        "Verify in the calendar list before " +
                        "claiming it is gone for good.",
                    screenChanged = true,
                    route = Route.ACCESSIBILITY
                )
            }
            "note_draft" -> {
                safetyCheck(
                    call, SafetyActionKind.SHARE_EXTERNAL,
                    targetLabel = "note draft"
                )?.let { return it }
                val plan = EverydayAppsLogic.noteDraftPlan(
                    arg(call, "title"), arg(call, "body")
                )
                if (plan.isBlocked) {
                    return blockedReceipt(
                        call, plan.blockedReason ?: plan.summary
                    )
                }
                if (!explicit) {
                    return confirmReceipt(
                        call,
                        plan.summary + ": a notes/share " +
                            "chooser will open; user saves. " +
                            "Ask, then retry confirmed=true.",
                        plan.choices
                    )
                }
                executeActionPlan(
                    call,
                    plan.copy(requiresConfirmation = false)
                )
            }
            "file" -> {
                val fileActionRaw = arg(call, "fileAction")
                    .lowercase()
                val fileAction = when (fileActionRaw) {
                    "open" -> EverydayAppsLogic.FileAction.OPEN
                    "share" -> EverydayAppsLogic.FileAction.SHARE
                    "delete" -> EverydayAppsLogic
                        .FileAction.DELETE
                    "rename" -> EverydayAppsLogic
                        .FileAction.RENAME
                    else -> return failedReceipt(
                        call,
                        "file needs fileAction open, " +
                            "share, delete or rename.",
                        "unknown_file_action"
                    )
                }
                safetyCheck(
                    call,
                    when (fileAction) {
                        EverydayAppsLogic.FileAction.DELETE ->
                            SafetyActionKind.DELETE_ITEM
                        EverydayAppsLogic.FileAction.SHARE ->
                            SafetyActionKind.SHARE_EXTERNAL
                        else -> SafetyActionKind.NAVIGATE
                    },
                    targetLabel = "file $fileActionRaw " +
                        arg(call, "fileName")
                )?.let { return it }
                val plan = EverydayAppsLogic.filePlan(
                    fileAction, arg(call, "fileName"),
                    explicitUserRequest = explicit
                )
                if (plan.isBlocked) {
                    return blockedReceipt(
                        call, plan.blockedReason ?: plan.summary
                    )
                }
                if (plan.requiresConfirmation && !explicit) {
                    return confirmReceipt(
                        call,
                        plan.summary + " Ask the user, " +
                            "then retry confirmed=true.",
                        plan.choices
                    )
                }
                everydayFileAction(
                    call, fileAction, arg(call, "fileName")
                )
            }
            "shopping_search" -> {
                safetyCheck(
                    call, SafetyActionKind.SEARCH,
                    targetLabel = "shopping search $query"
                )?.let { return it }
                val appPackage = arg(call, "appPackage")
                if (appPackage.isBlank()) {
                    return failedReceipt(
                        call,
                        "shopping_search needs appPackage " +
                            "(e.g. Amazon/Flipkart package) " +
                            "or use browser_control search. " +
                            "Search/read only; checkout is " +
                            "always the user's tap.",
                        "missing_shopping_app"
                    )
                }
                executeActionPlan(
                    call,
                    EverydayAppsLogic.shoppingSearchPlan(
                        appPackage, query
                    ),
                    guardShopping = true
                )
            }
            "shopping_guard" -> {
                safetyCheck(
                    call, SafetyActionKind.NAVIGATE,
                    targetLabel = "shopping guard"
                )?.let { return it }
                val service = ShadowAccessibilityService.instance
                    ?: return accessibilityOffReceipt(
                        call, "the shopping guard"
                    )
                val labels = screenLabels(service)
                val stage = EverydayAppsLogic
                    .detectShoppingStage(labels)
                val plan = EverydayAppsLogic.shoppingGuardPlan(
                    labels, arg(call, "query")
                )
                if (plan.isBlocked) {
                    blockedReceipt(
                        call,
                        plan.blockedReason ?: plan.summary
                    )
                } else {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Shopping stage: ${stage.name} " +
                            "(before checkout). Search/cart " +
                            "help is fine; checkout, " +
                            "payment, OTP and place-order " +
                            "taps are always the user's.",
                        route = Route.ACCESSIBILITY
                    )
                }
            }
            else -> failedReceipt(
                call,
                "everyday_control action must be " +
                    "youtube_search, youtube_play, " +
                    "music_play, playback, maps_navigate, " +
                    "maps_search, calendar_create, " +
                    "calendar_edit, calendar_delete, " +
                    "note_draft, file, shopping_search or " +
                    "shopping_guard.",
                "unknown_everyday_action"
            )
        }
    }

    /** Real file open/share/delete/rename on accessible paths. */
    private suspend fun everydayFileAction(
        call: ToolCall,
        fileAction: EverydayAppsLogic.FileAction,
        fileName: String
    ): ToolOutcome {
        val file = java.io.File(fileName.trim())
        if (!file.isAbsolute || !file.exists()) {
            return failedReceipt(
                call,
                "Failed: \"$fileName\" is not an accessible " +
                    "file path Nova can reach. Ask the " +
                    "user for the exact path or to pick " +
                    "the file; do not claim the file " +
                    "action happened.",
                "file_not_accessible"
            )
        }
        return when (fileAction) {
            EverydayAppsLogic.FileAction.DELETE -> {
                if (!file.canWrite()) {
                    failedReceipt(
                        call,
                        "Failed: ${file.name} is not " +
                            "writable; nothing deleted.",
                        "file_not_writable"
                    )
                } else if (file.delete() && !file.exists()) {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: ${file.name} deleted " +
                            "(verified gone).",
                        screenChanged = true, route = Route.INTENT
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: ${file.name} did not " +
                            "verify as deleted.",
                        "file_delete_not_verified"
                    )
                }
            }
            EverydayAppsLogic.FileAction.RENAME -> {
                val newName = arg(call, "title")
                    .ifBlank { arg(call, "query") }
                if (newName.isBlank() ||
                    newName.contains("/")
                ) {
                    return failedReceipt(
                        call,
                        "file rename needs the new name " +
                            "in title (no path separators).",
                        "missing_new_file_name"
                    )
                }
                val target = java.io.File(file.parent, newName)
                if (target.exists()) {
                    return failedReceipt(
                        call,
                        "Failed: $newName already exists; " +
                            "nothing renamed.",
                        "file_rename_target_exists"
                    )
                }
                if (file.renameTo(target) && target.exists() &&
                    !file.exists()
                ) {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: renamed to $newName " +
                            "(verified on disk).",
                        screenChanged = true, route = Route.INTENT
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: rename did not verify " +
                            "on disk.",
                        "file_rename_not_verified"
                    )
                }
            }
            EverydayAppsLogic.FileAction.OPEN,
            EverydayAppsLogic.FileAction.SHARE -> {
                val uri = runCatching {
                    androidx.core.content.FileProvider
                        .getUriForFile(
                            appContext,
                            appContext.packageName +
                                ".fileprovider",
                            file
                        )
                }.getOrNull() ?: return failedReceipt(
                    call,
                    "Failed: ${file.name} cannot be " +
                        "shared via Nova's FileProvider " +
                        "(outside its roots).",
                    "file_provider_no_root"
                )
                val mime = appContext.contentResolver
                    .getType(uri) ?: "*/*"
                val intent = if (fileAction ==
                    EverydayAppsLogic.FileAction.OPEN
                ) {
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, mime)
                        .addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                } else {
                    Intent(Intent.ACTION_SEND)
                        .setType(mime)
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                }
                launchIntentVerified(
                    call, intent,
                    if (fileAction ==
                        EverydayAppsLogic.FileAction.OPEN
                    ) {
                        "Done: ${file.name} opened " +
                            "(foreground verified)."
                    } else {
                        "Done: share sheet opened for " +
                            "${file.name} (foreground " +
                            "verified). The user picks " +
                            "the app; do not claim it " +
                            "was sent."
                    },
                    "file app",
                    chooserIsSuccess = fileAction ==
                        EverydayAppsLogic.FileAction.SHARE
                )
            }
        }
    }

    // ---- edit_text / select_text --------------------------------

    private fun occurrenceOf(call: ToolCall): WordOccurrence =
        when (arg(call, "occurrence").lowercase()) {
            "last" -> WordOccurrence.LAST
            "all" -> WordOccurrence.ALL
            "index" -> WordOccurrence.INDEX
            else -> WordOccurrence.FIRST
        }

    private fun setClipboardText(text: String) {
        runCatching {
            val manager = appContext.getSystemService(
                Context.CLIPBOARD_SERVICE
            ) as? android.content.ClipboardManager
            manager?.setPrimaryClip(
                android.content.ClipData.newPlainText(
                    "Nova", text
                )
            )
        }
    }

    private suspend fun editTextTool(
        call: ToolCall
    ): ToolOutcome {
        val action = actionOf(call)
        val service = ShadowAccessibilityService.instance
            ?: return accessibilityOffReceipt(
                call, "precision text editing"
            )
        val target = arg(call, "target")
        // index is the occurrence/sentence index; it is a
        // field element index only for read with target=field.
        val fieldIndex = if (action == "read" &&
            target == "field"
        ) {
            intArg(call, "index")
        } else {
            null
        }
        val fieldQuery = target.takeIf {
            it.isNotBlank() && it != "field"
        }
        val before = service.actionExecutor.readFocusedTextState(
            index = fieldIndex, query = fieldQuery
        ) ?: return failedReceipt(
            call,
            "No editable field found on screen. Tap the " +
                "field first, then retry edit_text.",
            "no_editable_field"
        )
        if (before.isPassword) {
            return blockedReceipt(
                call,
                "Password field hai — Nova kabhi password " +
                    "padhti ya edit nahi karti. User khud " +
                    "type karega."
            )
        }
        val safetyKind = when (action) {
            "clear", "cut_all" -> SafetyActionKind.DELETE_ITEM
            "cut_word" -> SafetyActionKind.CUT_TEXT
            else -> SafetyActionKind.EDIT_TEXT
        }
        safetyCheck(
            call, safetyKind,
            targetLabel = "edit_text $action " +
                arg(call, "word"),
            actionText = arg(call, "replacement")
                .ifBlank { arg(call, "text") }
        )?.let { return it }

        if (action == "read") {
            return receiptOutcome(
                call, ReceiptStatus.VERIFIED_SUCCESS,
                "Field text (read live): \"" + before.text +
                    "\" selection=" + before.selectionStart +
                    ".." + before.selectionEnd +
                    " label=\"" + before.label + "\"",
                route = Route.ACCESSIBILITY
            )
        }

        if (action == "undo" || action == "redo") {
            val targetState = if (action == "undo") {
                textEditSession.undo(before)
            } else {
                textEditSession.redo(before)
            } ?: return failedReceipt(
                call,
                "Nothing to $action for this field.",
                "nothing_to_$action"
            )
            val result = TextEditResult(
                status = EditStatus.OK,
                text = targetState.text,
                selectionStart = targetState.selectionStart,
                selectionEnd = targetState.selectionEnd,
                changed = targetState.text != before.text,
                detail = action
            )
            return applyEditResult(
                call, service, before, result,
                fieldIndex, fieldQuery, recordUndo = false
            )
        }

        val occurrence = occurrenceOf(call)
        val occurrenceIndex = intArg(call, "index")
        val result = when (action) {
            "delete_word" -> PrecisionTextEditor.deleteWord(
                before, arg(call, "word"), occurrence,
                occurrenceIndex
            )
            "cut_word" -> PrecisionTextEditor.cutWord(
                before, arg(call, "word"), occurrence,
                occurrenceIndex
            )
            "replace_word" -> PrecisionTextEditor.replaceWord(
                before, arg(call, "word"),
                arg(call, "replacement"), occurrence,
                occurrenceIndex
            )
            "delete_last_words" ->
                PrecisionTextEditor.deleteLastWords(
                    before, intArg(call, "count") ?: 1
                )
            "delete_sentence" ->
                PrecisionTextEditor.deleteSentence(
                    before, occurrenceIndex ?: 1
                )
            "delete_sentence_at_cursor" ->
                PrecisionTextEditor.deleteSentenceAtCursor(
                    before
                )
            "delete_sentence_containing" ->
                PrecisionTextEditor.deleteSentenceContaining(
                    before,
                    arg(call, "phrase").ifBlank {
                        arg(call, "word")
                    }
                )
            "clear" -> PrecisionTextEditor.clear(before)
            "cut_all" -> PrecisionTextEditor.clear(
                before, cut = true
            )
            "insert" -> {
                val position = when (
                    arg(call, "position").lowercase()
                ) {
                    "start" -> InsertPosition.START
                    "end" -> InsertPosition.END
                    "before_anchor" ->
                        InsertPosition.BEFORE_ANCHOR
                    "after_anchor" ->
                        InsertPosition.AFTER_ANCHOR
                    else -> InsertPosition.CURSOR
                }
                PrecisionTextEditor.insert(
                    before, arg(call, "text"), position,
                    anchor = arg(call, "anchor")
                        .ifBlank { null },
                    anchorOccurrence = occurrence,
                    anchorIndex = occurrenceIndex
                )
            }
            "cleanup_spaces" ->
                PrecisionTextEditor.cleanupDoubleSpaces(before)
            else -> return failedReceipt(
                call,
                "edit_text action must be read, " +
                    "delete_word, cut_word, replace_word, " +
                    "delete_last_words, delete_sentence, " +
                    "delete_sentence_at_cursor, " +
                    "delete_sentence_containing, clear, " +
                    "cut_all, insert, cleanup_spaces, " +
                    "undo or redo.",
                "unknown_edit_action"
            )
        }
        return applyEditResult(
            call, service, before, result,
            fieldIndex, fieldQuery, recordUndo = true
        )
    }

    private suspend fun applyEditResult(
        call: ToolCall,
        service: ShadowAccessibilityService,
        before: FocusedTextState,
        result: TextEditResult,
        fieldIndex: Int?,
        fieldQuery: String?,
        recordUndo: Boolean
    ): ToolOutcome {
        when (result.status) {
            EditStatus.NO_CHANGE -> return receiptOutcome(
                call, ReceiptStatus.ALREADY_IN_DESIRED_STATE,
                "No change needed: " + result.detail +
                    " Field already reads: \"" + before.text +
                    "\"",
                screenChanged = false,
                route = Route.ACCESSIBILITY
            )
            EditStatus.PASSWORD_FIELD -> return blockedReceipt(
                call, result.detail
            )
            EditStatus.OK -> Unit
            else -> return failedReceipt(
                call,
                "Edit not applied (${result.status}): " +
                    result.detail,
                "edit_" + result.status.name.lowercase()
            )
        }
        if (recordUndo) {
            textEditSession.applyAndRecord(before, result)
        }
        val steps = PrecisionAccessibilityPlanner.planApplyEdit(
            before, result
        )
        val (applied, applyNote) = service.actionExecutor
            .applyPrecisionSteps(steps, fieldIndex, fieldQuery)
        delay(350L)
        val observed = service.actionExecutor
            .readFocusedTextState(fieldIndex, fieldQuery)
        val verify = PrecisionTextEditor.verifyEdit(
            result, observed?.text
        )
        if (applied && verify.verified) {
            result.clipboardText?.let { setClipboardText(it) }
            return receiptOutcome(
                call, ReceiptStatus.VERIFIED_SUCCESS,
                "Done: " + result.detail +
                    " (verified by re-read). Field now: \"" +
                    (observed?.text ?: result.text) + "\"" +
                    (result.clipboardText?.let {
                        " Clipboard updated with the cut text."
                    } ?: "") +
                    " Undo is available (edit_text undo).",
                screenChanged = result.changed,
                route = Route.ACCESSIBILITY
            )
        }
        return failedReceipt(
            call,
            "Failed: edit did not verify by re-read " +
                "($applyNote; ${verify.detail}). Field " +
                "reads: \"" + (observed?.text ?: "?") +
                "\". Do not claim the edit happened.",
            "edit_readback_mismatch"
        )
    }

    private suspend fun selectTextTool(
        call: ToolCall
    ): ToolOutcome {
        val action = actionOf(call)
        val service = ShadowAccessibilityService.instance
            ?: return accessibilityOffReceipt(
                call, "text selection"
            )
        val safetyKind = when (action) {
            "copy_selection" -> SafetyActionKind.COPY_TEXT
            "cut_selection" -> SafetyActionKind.CUT_TEXT
            else -> SafetyActionKind.SELECT_TEXT
        }
        safetyCheck(
            call, safetyKind,
            targetLabel = "select_text $action " +
                arg(call, "word").ifBlank {
                    arg(call, "phrase")
                }
        )?.let { return it }

        if (action == "multi_select" ||
            action == "deselect_all" ||
            action == "long_press_select"
        ) {
            return selectItemsTool(call, service, action)
        }

        val target = arg(call, "target")
        val fieldQuery = target.takeIf {
            it.isNotBlank() && it != "field"
        }
        val state = service.actionExecutor.readFocusedTextState(
            query = fieldQuery
        ) ?: return failedReceipt(
            call,
            "No text field found on screen. Tap the " +
                "field first, then retry select_text.",
            "no_text_field"
        )
        if (state.isPassword) {
            return blockedReceipt(
                call,
                "Password field hai — Nova kabhi password " +
                    "select ya copy nahi karti."
            )
        }
        val occurrence = occurrenceOf(call)
        val occurrenceIndex = intArg(call, "index")
        val spec: SelectionSpec? = when (action) {
            "select_word" -> SelectionSpec.Word(
                arg(call, "word"), occurrence, occurrenceIndex
            )
            "select_phrase" -> SelectionSpec.Phrase(
                arg(call, "phrase").ifBlank {
                    arg(call, "word")
                },
                occurrence, occurrenceIndex
            )
            "select_from_to" -> SelectionSpec.FromTo(
                arg(call, "from"), arg(call, "to")
            )
            "select_all" -> SelectionSpec.All
            "word_at_cursor" -> SelectionSpec.WordAtCursor
            "sentence_at_cursor" ->
                SelectionSpec.SentenceAtCursor
            "copy_selection", "cut_selection" -> when {
                arg(call, "word").isNotBlank() ->
                    SelectionSpec.Word(
                        arg(call, "word"), occurrence,
                        occurrenceIndex
                    )
                arg(call, "phrase").isNotBlank() ->
                    SelectionSpec.Phrase(
                        arg(call, "phrase"), occurrence,
                        occurrenceIndex
                    )
                else -> null // use existing selection
            }
            else -> return failedReceipt(
                call,
                "select_text action must be select_word, " +
                    "select_phrase, select_from_to, " +
                    "select_all, word_at_cursor, " +
                    "sentence_at_cursor, copy_selection, " +
                    "cut_selection, long_press_select, " +
                    "multi_select or deselect_all.",
                "unknown_select_action"
            )
        }

        // Resolve the span (or reuse the live selection).
        val span: TextSpan
        val selectedText: String
        if (spec == null) {
            if (!state.hasSelection) {
                return failedReceipt(
                    call,
                    "Nothing is selected yet. Select a " +
                        "word/phrase first, or pass word/" +
                        "phrase with copy_selection.",
                    "no_selection"
                )
            }
            span = TextSpan(
                state.selectionStart, state.selectionEnd
            )
            selectedText = state.selectedText
        } else {
            val outcome = PrecisionTextEditor.selectionRange(
                state, spec
            )
            if (!outcome.ok || outcome.span == null) {
                return if (outcome.status ==
                    EditStatus.PASSWORD_FIELD
                ) {
                    blockedReceipt(call, outcome.detail)
                } else {
                    failedReceipt(
                        call,
                        "Selection not made " +
                            "(${outcome.status}): " +
                            outcome.detail,
                        "selection_" +
                            outcome.status.name.lowercase()
                    )
                }
            }
            span = outcome.span
            selectedText = outcome.selectedText
        }

        val thenCopy = boolArg(call, "thenCopy") ||
            action == "copy_selection"
        if (state.selectionStart == span.start &&
            state.selectionEnd == span.end &&
            !thenCopy && action != "cut_selection"
        ) {
            return receiptOutcome(
                call, ReceiptStatus.ALREADY_IN_DESIRED_STATE,
                "Already selected: \"$selectedText\" " +
                    "(${span.start}..${span.end}).",
                screenChanged = false,
                route = Route.ACCESSIBILITY
            )
        }

        if (action == "cut_selection") {
            if (!state.isEditable) {
                return failedReceipt(
                    call,
                    "Field is not editable; cut is not " +
                        "possible. Copy instead.",
                    "field_not_editable"
                )
            }
            val selectedState = state.withSelection(
                span.start, span.end
            )
            val steps = PrecisionAccessibilityPlanner
                .planCutSelection(selectedState)
            val (applied, note) = service.actionExecutor
                .applyPrecisionSteps(steps, query = fieldQuery)
            delay(350L)
            val observed = service.actionExecutor
                .readFocusedTextState(query = fieldQuery)
            val expected = state.text.removeRange(
                span.start, span.end
            )
            val verify = PrecisionTextEditor.verifyReread(
                expected, observed?.text
            )
            return if (applied && verify.verified) {
                setClipboardText(selectedText)
                receiptOutcome(
                    call, ReceiptStatus.VERIFIED_SUCCESS,
                    "Done: cut \"$selectedText\" " +
                        "(verified by re-read; clipboard " +
                        "updated). Field now: \"" +
                        (observed?.text ?: expected) + "\"",
                    screenChanged = true,
                    route = Route.ACCESSIBILITY
                )
            } else {
                failedReceipt(
                    call,
                    "Failed: cut did not verify by " +
                        "re-read ($note; ${verify.detail}). " +
                        "Do not claim text was cut.",
                    "cut_readback_mismatch"
                )
            }
        }

        val steps = PrecisionAccessibilityPlanner.planSelection(
            state, span, thenCopy = thenCopy
        )
        if (steps.isEmpty()) {
            return failedReceipt(
                call,
                "This field does not support text " +
                    "selection. Try long_press_select.",
                "selection_not_supported"
            )
        }
        val (applied, note) = service.actionExecutor
            .applyPrecisionSteps(steps, query = fieldQuery)
        delay(300L)
        val observed = service.actionExecutor
            .readFocusedTextState(query = fieldQuery)
        val verified = observed != null &&
            PrecisionTextEditor.verifySelection(
                span, observed.selectionStart,
                observed.selectionEnd
            )
        if (applied && verified) {
            if (thenCopy) setClipboardText(selectedText)
            return receiptOutcome(
                call, ReceiptStatus.VERIFIED_SUCCESS,
                "Done: selected \"$selectedText\" " +
                    "(${span.start}..${span.end}, verified " +
                    "by re-read)" +
                    if (thenCopy) {
                        "; copied to clipboard."
                    } else {
                        "."
                    },
                screenChanged = true,
                route = Route.ACCESSIBILITY
            )
        }
        return failedReceipt(
            call,
            "Failed: selection did not verify by re-read " +
                "($note; observed " +
                "${observed?.selectionStart}.." +
                "${observed?.selectionEnd}, wanted " +
                "${span.start}..${span.end}). Do not " +
                "claim it is selected.",
            "selection_readback_mismatch"
        )
    }

    /** long_press_select / multi_select / deselect_all. */
    private suspend fun selectItemsTool(
        call: ToolCall,
        service: ShadowAccessibilityService,
        action: String
    ): ToolOutcome {
        val snap = service.captureSnapshot()
        service.rememberSnapshot(snap)
        val items = snap.elements.map { element ->
            SelectableItem(
                id = element.id.toString(),
                label = element.contentDesc.ifBlank {
                    element.text
                },
                text = element.text,
                isEditable = element.isEditable,
                isLongClickable = element.isLongClickable,
                isClickable = element.isClickable,
                isCheckable = element.isCheckable,
                isChecked = element.isChecked == true,
                isPassword = element.isPassword,
                isSelectable = element.isEditable
            )
        }
        val plan = when (action) {
            "long_press_select" -> {
                val query = arg(call, "query")
                    .ifBlank { arg(call, "phrase") }
                val index = intArg(call, "index")
                val item = when {
                    index != null -> items.firstOrNull {
                        it.id == index.toString()
                    }
                    query.isNotBlank() -> items.firstOrNull {
                        it.text.contains(
                            query, ignoreCase = true
                        ) || it.label.contains(
                            query, ignoreCase = true
                        )
                    }
                    else -> null
                } ?: return failedReceipt(
                    call,
                    "long_press_select needs index or " +
                        "query matching a visible item. " +
                        "Read the screen first.",
                    "select_item_not_found"
                )
                TextSelectionPlanner.planLongPressSelection(
                    item,
                    phrase = arg(call, "phrase")
                        .ifBlank { null },
                    thenCopy = boolArg(call, "thenCopy")
                )
            }
            "multi_select" -> {
                val wanted = arg(call, "indexes")
                    .split(",").map { it.trim() }
                    .filter { it.isNotEmpty() }
                if (wanted.isEmpty()) {
                    return failedReceipt(
                        call,
                        "multi_select needs indexes " +
                            "(comma-separated element ids " +
                            "from get_screen_elements).",
                        "missing_indexes"
                    )
                }
                TextSelectionPlanner.planMultiSelect(
                    items, wanted,
                    selectionModeActive = items.any {
                        it.isChecked
                    }
                )
            }
            else -> TextSelectionPlanner.planDeselectAll(
                items,
                selectionModeActive = items.any { it.isChecked }
            )
        }
        when (plan.status) {
            SelectionPlanStatus.NO_CHANGE ->
                return receiptOutcome(
                    call,
                    ReceiptStatus.ALREADY_IN_DESIRED_STATE,
                    plan.detail,
                    screenChanged = false,
                    route = Route.ACCESSIBILITY
                )
            SelectionPlanStatus.PASSWORD_FIELD ->
                return blockedReceipt(call, plan.detail)
            SelectionPlanStatus.OK -> Unit
            else -> return failedReceipt(
                call,
                "Selection not made (${plan.status}): " +
                    plan.detail,
                "selection_plan_" +
                    plan.status.name.lowercase()
            )
        }
        val (applied, note) = service.actionExecutor
            .applyPrecisionSteps(plan.steps)
        delay(500L)
        val after = service.actionExecutor.waitForSettle()
        return when (action) {
            "multi_select" -> {
                val checkedIds = after.elements
                    .filter { it.isChecked == true }
                    .map { it.id.toString() }
                val verify = TextSelectionPlanner
                    .verifyMultiSelect(
                        checkedIds, plan.targetIds
                    )
                if (applied && verify.exact) {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: ${plan.targetIds.size} " +
                            "item(s) selected (verified " +
                            "checked set). ${plan.detail}",
                        screenChanged = true,
                        route = Route.ACCESSIBILITY
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: multi-select did not " +
                            "verify ($note; ${verify.detail}; " +
                            "missing=${verify.missingIds}, " +
                            "extra=${verify.extraIds}). Do " +
                            "not run a follow-up action on " +
                            "this selection.",
                        "multi_select_not_verified"
                    )
                }
            }
            "deselect_all" -> {
                val stillChecked = after.elements
                    .count { it.isChecked == true }
                if (applied && stillChecked == 0) {
                    receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: all items deselected " +
                            "(verified: none checked).",
                        screenChanged = true,
                        route = Route.ACCESSIBILITY
                    )
                } else {
                    failedReceipt(
                        call,
                        "Failed: $stillChecked item(s) " +
                            "still checked. Do not claim " +
                            "all are deselected.",
                        "deselect_not_verified"
                    )
                }
            }
            else -> {
                // Long-press: selection UI must be visible;
                // copy only via a freshly resolved Copy label.
                val labels = screenLabels(service)
                val selectionUi = labels.any {
                    it.equals("Copy", ignoreCase = true) ||
                        it.equals(
                            "Select all", ignoreCase = true
                        ) || it.equals(
                            "Cut", ignoreCase = true
                        )
                }
                if (!applied || !selectionUi) {
                    return failedReceipt(
                        call,
                        "Failed: long-press did not open " +
                            "selection UI ($note). Do not " +
                            "claim text is selected.",
                        "long_press_no_selection_ui"
                    )
                }
                if (boolArg(call, "thenCopy")) {
                    val (copied, copyNote) = tapLabelVerified(
                        call, service, listOf("Copy")
                    )
                    if (!copied) {
                        return failedReceipt(
                            call,
                            "Selection UI is open but " +
                                "Copy could not be tapped " +
                                "($copyNote). Do not claim " +
                                "it was copied.",
                            "copy_label_not_tapped"
                        )
                    }
                    return receiptOutcome(
                        call, ReceiptStatus.VERIFIED_SUCCESS,
                        "Done: long-press selection UI " +
                            "opened and Copy tapped " +
                            "(verified screen change). " +
                            plan.detail,
                        screenChanged = true,
                        route = Route.ACCESSIBILITY
                    )
                }
                receiptOutcome(
                    call, ReceiptStatus.VERIFIED_SUCCESS,
                    "Done: long-press selection UI opened " +
                        "(verified Copy/Select-all " +
                        "visible). " + plan.detail,
                    screenChanged = true,
                    route = Route.ACCESSIBILITY
                )
            }
        }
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
        "global_action" ->
            "did global ${call.args["action"].orEmpty()}"
        "element_action" ->
            "did ${call.args["action"].orEmpty()} on element"
        "gesture" -> "did ${call.args["action"].orEmpty()} gesture"
        "device_control" ->
            "did device ${call.args["action"].orEmpty()}"
        "toggle_connectivity" ->
            "toggled ${call.args["kind"].orEmpty()}"
        "prepare_email" -> "prepared email draft"
        "create_calendar_event" -> "prepared calendar draft"
        "lock_phone" -> "locked the phone"
        "unlock_phone" -> "unlocked the phone"
        "nova_sleep" -> "went to standby"
        "switch_persona_mode" -> "switched persona mode"
        "device_settings" ->
            "did device settings ${call.args["action"].orEmpty()}"
        "alarm_control" ->
            "did alarm ${call.args["action"].orEmpty()}"
        "contacts_comms" ->
            "did contacts ${call.args["action"].orEmpty()}"
        "notification_control" ->
            "did notifications ${call.args["action"].orEmpty()}"
        "social_control" ->
            "did social ${call.args["action"].orEmpty()}"
        "browser_control" ->
            "did browser ${call.args["action"].orEmpty()}"
        "everyday_control" ->
            "did everyday ${call.args["action"].orEmpty()}"
        "edit_text" -> "edited text ${call.args["action"].orEmpty()}"
        "select_text" ->
            "selected text ${call.args["action"].orEmpty()}"
        else -> call.name
    }
}


private const val OPEN_APP_WAIT_MS = 3_000L
private const val OPEN_APP_SETTLE_MS = 800L

/** open_url foreground settle cap (PART2: up to 1800 ms). */
private const val OPEN_URL_SETTLE_MS = 1_800L
private const val FOREGROUND_POLL_MS = 150L

/**
 * PART2 hash-verified tools: VERIFIED_SUCCESS only when the
 * screen hash changed (tap/long-press/type/scroll family,
 * globals, element/gesture actions).
 */
private val HASH_TOOLS = setOf(
    "tap_element", "long_press", "tap_coordinates",
    "swipe_gesture", "scroll", "scroll_and_find",
    "type_text", "type_and_submit", "press_enter",
    "submit_active_input", "go_home", "go_back",
    "global_action", "element_action", "gesture"
)

/**
 * PART2 foreground-verified intent tools: VERIFIED_SUCCESS
 * only when package/hash changed after launch (open_url and
 * open_app verify themselves with a poll, direct contract).
 */
private val FOREGROUND_TOOLS = setOf(
    "web_search", "youtube_search", "maps_navigate",
    "prepare_call", "prepare_sms", "prepare_whatsapp",
    "open_system_panel", "set_alarm", "set_timer",
    "open_settings", "prepare_email", "create_calendar_event"
)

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
    "get_device_context", "read_clipboard_for_user",
    // v1.5.18 PART4: SafetyGate pre-check, then routing;
    // global/element/gesture check accessibility inside and
    // return PERMISSION_MISSING when it is off.
    "global_action", "element_action", "gesture",
    "device_control", "toggle_connectivity",
    "prepare_email", "create_calendar_event",
    // v1.5.19: dispatched early above with their own
    // SafetyGate check; listed here for completeness.
    "lock_phone", "unlock_phone", "nova_sleep",
    // v1.5.20: dispatched early above with SafetyMatrix.
    "device_settings", "alarm_control", "contacts_comms",
    "notification_control", "social_control", "browser_control",
    "everyday_control", "edit_text", "select_text"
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
    "pomodoro_timer",
    // v1.5.19: sleep is a stop command, never budget-blocked.
    // lock/unlock stay guarded (one step each).
    "nova_sleep",
    // v1.5.27: persona switch is local, never budget-blocked.
    "switch_persona_mode"
)

/** Screen-changing tools watched by the stuck-loop detector. */
private val SCREEN_TOOLS = setOf(
    "open_app", "open_app_and_wait", "go_home", "go_back",
    "scroll", "tap_element", "type_text", "type_and_submit",
    "press_enter", "scroll_and_find", "web_search",
    "tap_coordinates", "long_press", "swipe_gesture", "open_url",
    "toggle_mobile_data", "toggle_hotspot", "youtube_search",
    "maps_navigate", "open_system_panel",
    "global_action", "element_action", "gesture",
    "toggle_connectivity", "prepare_email",
    "create_calendar_event",
    // v1.5.19: lock/unlock change the screen (stuck-loop
    // watch); nova_sleep ends the session instead.
    "lock_phone", "unlock_phone",
    // v1.5.20 screen-changing tools (stuck-loop watch).
    "device_settings", "alarm_control", "social_control",
    "browser_control", "everyday_control", "edit_text",
    "select_text"
)

/** Early/local tools that must pass SafetyGate (v1.5.22). */
private val EARLY_GATED_TOOLS = setOf(
    "open_settings", "web_search", "save_study_profile",
    "save_study_flashcard", "start_revision_quiz",
    "extract_text_from_image", "get_focus_stats",
    "set_nova_language", "set_study_dnd", "pomodoro_timer",
    "scan_qr_code"
)

private val LOCK_SLEEP_TOOLS = setOf(
    "lock_phone", "unlock_phone", "nova_sleep"
)

/** v1.5.20 tools (56 -> 65), dispatched via v1520Tool. */
private val V1520_TOOLS = setOf(
    "device_settings", "alarm_control", "contacts_comms",
    "notification_control", "social_control", "browser_control",
    "everyday_control", "edit_text", "select_text"
)
