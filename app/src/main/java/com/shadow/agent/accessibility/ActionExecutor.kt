package com.shadow.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.shadow.agent.overlay.CursorOverlayManager
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.ConfirmationOverlay
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.safety.ScrollDirection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Outcome of one executed (or refused) agent action. */
sealed interface ExecutionResult {
    data object Success : ExecutionResult
    data class Blocked(val reason: String) : ExecutionResult
    data class Rejected(val reason: String) : ExecutionResult
    data class Failed(val message: String) : ExecutionResult
}

/** Verified tap outcome (zero-guessing, v1.5.1). */
data class TapResult(
    val status: String,
    val detail: String = ""
) {
    val succeeded: Boolean
        get() = status == "CLICK_OK_CHANGED" ||
            status == "GESTURE_OK_CHANGED" ||
            status == "LONG_PRESS_OK"
}

/** Type + submit outcome. */
data class TypeResult(
    val typed: Boolean,
    val submitted: Boolean,
    val detail: String = ""
)

/**
 * Executes planned actions on the real screen through the accessibility
 * service. Every action passes [SafetyGate] first: blocked actions never
 * reach the screen, and confirm-required actions wait for the user's
 * explicit approval on the confirmation card. The micro-pointer glides
 * to the target and ripples before each tap lands.
 */
class ActionExecutor(
    private val service: ShadowAccessibilityService,
    private val cursorOverlayManager: CursorOverlayManager,
    private val safetyGate: SafetyGate,
    private val confirmationOverlay: ConfirmationOverlay,
    private val appLauncherResolver: AppLauncherResolver
) {

    /** Every dispatchGesture is serialized behind this mutex. */
    val gestureSerializer = GestureSerializer()

    suspend fun execute(
        action: PlannedAction,
        snapshot: ScreenSnapshot,
        strictMode: Boolean = true,
        safetyPreApproved: Boolean = false
    ): ExecutionResult {
        val target = snapshot.elementById(action.targetId)
        if (action.type in TARGETED_ACTIONS && target == null) {
            return ExecutionResult.Failed(
                "Target ${action.targetId} is not on the current screen"
            )
        }
        // The orchestrator evaluates SafetyGate itself so it can publish
        // AwaitingConfirmation state; it passes safetyPreApproved only
        // after that evaluation (and user approval when required). Every
        // other caller gets the full gate here.
        val verdict = if (safetyPreApproved) {
            com.shadow.agent.safety.SafetyVerdict(
                RiskLevel.SAFE,
                "Pre-approved by orchestrator SafetyGate evaluation"
            )
        } else {
            safetyGate.evaluate(
                action = action,
                target = target,
                packageName = snapshot.packageName,
                screenText = snapshot.compactPromptText,
                strictMode = strictMode
            )
        }
        when (verdict.level) {
            RiskLevel.BLOCKED -> return ExecutionResult.Blocked(verdict.reason)
            RiskLevel.CONFIRM_REQUIRED -> {
                val targetLabel = target?.text?.ifBlank { target.contentDesc }
                    ?: target?.contentDesc.orEmpty()
                val approved = confirmationOverlay.requestApproval(
                    actionDescription = action.describe(targetLabel),
                    targetLabel = targetLabel,
                    verdict = verdict
                )
                if (!approved) {
                    return ExecutionResult.Rejected(verdict.reason)
                }
            }
            RiskLevel.SAFE -> Unit
        }

        return try {
            val succeeded = when (action.type) {
                AgentActionType.TAP -> tap(target!!, longPress = false)
                AgentActionType.LONG_PRESS -> tap(target!!, longPress = true)
                AgentActionType.TYPE -> typeText(target!!, action.text)
                AgentActionType.SWIPE,
                AgentActionType.SCROLL -> swipe(action.direction)
                AgentActionType.OPEN_APP -> openApp(action.text)
                AgentActionType.BACK -> service.performGlobalAction(
                    AccessibilityService.GLOBAL_ACTION_BACK
                )
                AgentActionType.HOME -> service.performGlobalAction(
                    AccessibilityService.GLOBAL_ACTION_HOME
                )
                AgentActionType.WAIT -> {
                    delay(WAIT_MS)
                    true
                }
                AgentActionType.DONE -> true
            }
            if (succeeded) {
                ExecutionResult.Success
            } else {
                ExecutionResult.Failed("Action ${action.type} did not complete")
            }
        } catch (error: Exception) {
            ExecutionResult.Failed(error.message ?: "Action failed")
        }
    }

    private suspend fun tap(target: UiElement, longPress: Boolean): Boolean {
        cursorOverlayManager.moveTo(target.centerX, target.centerY)
        delay(CURSOR_SETTLE_MS)
        cursorOverlayManager.triggerRipple()
        val path = Path().apply {
            moveTo(target.centerX.toFloat(), target.centerY.toFloat())
        }
        val duration = if (longPress) LONG_PRESS_MS else TAP_MS
        return dispatchGesture(path, duration)
    }

    private suspend fun typeText(target: UiElement, text: String): Boolean {
        tap(target, longPress = false)
        delay(FOCUS_SETTLE_MS)
        val node = service.findEditableNodeAt(target.centerX, target.centerY)
            ?: return false
        try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val arguments = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text
                )
            }
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                return true
            }
            // Fallback for fields that reject ACTION_SET_TEXT: clipboard
            // paste through the accessibility paste action.
            val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE)
                as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("shadow", text))
            return node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    private suspend fun swipe(direction: ScrollDirection): Boolean {
        val metrics = service.resources.displayMetrics
        val width = metrics.widthPixels.toFloat()
        val height = metrics.heightPixels.toFloat()
        val centerX = width / 2f
        val centerY = height / 2f
        val travelX = width * SWIPE_FRACTION
        val travelY = height * SWIPE_FRACTION
        val (startX, startY, endX, endY) = when (direction) {
            ScrollDirection.UP ->
                listOf(centerX, centerY + travelY / 2, centerX, centerY - travelY / 2)
            ScrollDirection.DOWN ->
                listOf(centerX, centerY - travelY / 2, centerX, centerY + travelY / 2)
            ScrollDirection.LEFT ->
                listOf(centerX + travelX / 2, centerY, centerX - travelX / 2, centerY)
            ScrollDirection.RIGHT ->
                listOf(centerX - travelX / 2, centerY, centerX + travelX / 2, centerY)
            ScrollDirection.NONE -> return false
        }
        cursorOverlayManager.moveTo(startX.toInt(), startY.toInt())
        delay(CURSOR_SETTLE_MS)
        val path = Path().apply {
            moveTo(startX, startY)
            val controlX = (startX + endX) / 2f
            val controlY = (startY + endY) / 2f - height * 0.02f
            quadTo(controlX, controlY, endX, endY)
        }
        val dispatched = dispatchGesture(path, SWIPE_MS)
        cursorOverlayManager.moveTo(endX.toInt(), endY.toInt())
        return dispatched
    }

    private fun openApp(spokenName: String): Boolean {
        val app = appLauncherResolver.resolve(spokenName) ?: return false
        return appLauncherResolver.launch(app)
    }

    private suspend fun dispatchGesture(
        path: Path,
        durationMs: Long
    ): Boolean = gestureSerializer.run {
        dispatchGestureLocked(path, durationMs)
    }

    private suspend fun dispatchGestureLocked(
        path: Path,
        durationMs: Long
    ): Boolean {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        val completion = CompletableDeferred<Boolean>()
        val accepted = service.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    completion.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    completion.complete(false)
                }
            },
            null
        )
        if (!accepted) return false
        return withTimeoutOrNull(durationMs + GESTURE_TIMEOUT_MS) {
            completion.await()
        } ?: false
    }


    // ---- v1.3.1 autonomous screen control ---------------------------

    /** Tap by label/id with zero-guessing verification. */
    suspend fun tapByQuery(query: String): TapResult {
        val snapshot = service.captureSnapshot()
        val raw = snapshot.elements.map { it.toRawNode() }
        val match = ScreenLogic.matchTapTarget(raw, query)
            ?: return TapResult("NOT_FOUND", query)
        if (match.occludedByKeyboard) {
            return TapResult(
                "OCCLUDED_BY_KEYBOARD",
                "Target is behind the keyboard; scroll or close " +
                    "the keyboard first."
            )
        }
        return tapVerified(match, raw, snapshot)
    }

    private fun hashOf(snapshot: ScreenSnapshot): String =
        ScrollLogic.contentHash(
            snapshot.packageName,
            snapshot.elements.map { it.toRawNode() }
        )

    /**
     * Waits adaptively (up to 1.2 s) for the screen hash to change
     * after a tap. True as soon as it changes.
     */
    private suspend fun waitHashChange(
        beforeHash: String,
        maxWaitMs: Long = TAP_VERIFY_WAIT_MS
    ): Boolean {
        var waited = 0L
        while (waited < maxWaitMs) {
            delay(TAP_VERIFY_POLL_MS)
            waited += TAP_VERIFY_POLL_MS
            if (hashOf(service.captureSnapshot()) != beforeHash) {
                return true
            }
        }
        return hashOf(service.captureSnapshot()) != beforeHash
    }

    /**
     * Verified tap (v1.5.1 zero-guessing): ACTION_CLICK on the
     * element/nearest clickable parent, adaptive hash check, then
     * ONE dispatchGesture retry at exact bounds center (Chrome /
     * WebView ACTION_CLICK often no-ops). Still unchanged ->
     * NO_EFFECT_SCREEN_UNCHANGED, never claimed as success.
     */
    /**
     * ACTION_SHOW_ON_SCREEN before tapping a clipped / partially
     * offscreen target (v1.5.2, e.g. a comment row half under
     * the keyboard or a chip cut off at the screen edge), with a
     * 200 ms settle, then re-resolves the target by label on the
     * fresh snapshot. Returns (target, rawNodes, freshSnapshot);
     * the inputs unchanged when no show was needed/performed.
     */
    private suspend fun showOnScreenIfClipped(
        target: RawNode,
        raw: List<RawNode>
    ): Triple<RawNode, List<RawNode>, ScreenSnapshot?> {
        val metrics = service.resources.displayMetrics
        if (!ScreenLogic.needsShowOnScreen(
                target, metrics.widthPixels, metrics.heightPixels
            )
        ) {
            return Triple(target, raw, null)
        }
        val ancestor = ScreenLogic.clickableAncestor(raw, target)
            ?: target
        val node = findLiveNode { live ->
            val bounds = android.graphics.Rect()
            live.getBoundsInScreen(bounds)
            kotlin.math.abs(bounds.left - ancestor.boundsLeft) <= 2 &&
                kotlin.math.abs(bounds.top - ancestor.boundsTop) <= 2 &&
                kotlin.math.abs(bounds.right - ancestor.boundsRight) <= 2 &&
                kotlin.math.abs(
                    bounds.bottom - ancestor.boundsBottom
                ) <= 2
        } ?: findLiveNodeAt(ancestor.centerX, ancestor.centerY) {
            it.isClickable
        } ?: findLiveNodeAt(target.centerX, target.centerY) { true }
            ?: return Triple(target, raw, null)
        val performed = runCatching {
            node.performAction(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id
            )
        }.getOrDefault(false)
        @Suppress("DEPRECATION")
        runCatching { node.recycle() }
        if (!performed) return Triple(target, raw, null)
        delay(SHOW_ON_SCREEN_SETTLE_MS)
        val fresh = service.captureSnapshot()
        val freshRaw = fresh.elements.map { it.toRawNode() }
        val label = ReliabilityLogic.labelOf(target).ifBlank {
            ReliabilityLogic.labelOf(ancestor)
        }
        val moved = freshRaw
            .filter { candidate ->
                label.isNotBlank() &&
                    ReliabilityLogic.labelOf(candidate)
                        .equals(label, ignoreCase = true)
            }
            .minByOrNull { candidate ->
                kotlin.math.abs(candidate.centerX - target.centerX) +
                    kotlin.math.abs(candidate.centerY - target.centerY)
            }
        return if (moved != null) {
            Triple(moved, freshRaw, fresh)
        } else {
            Triple(target, raw, fresh)
        }
    }

    suspend fun tapVerified(
        target: RawNode,
        raw: List<RawNode>,
        before: ScreenSnapshot
    ): TapResult {
        if (target.isPassword) {
            return TapResult("BLOCKED", "password field")
        }
        if (target.occludedByKeyboard) {
            return TapResult(
                "OCCLUDED_BY_KEYBOARD",
                "Target is behind the keyboard (keyboardTopNorm " +
                    "in snapshot); do not tap through Gboard."
            )
        }
        // Clipped target: scroll it fully on screen first; the
        // verify hash is taken AFTER the show so the show itself
        // cannot fake a successful tap.
        val (shownTarget, shownRaw, shownSnapshot) =
            showOnScreenIfClipped(target, raw)
        val effectiveTarget = shownTarget
        val beforeHash = hashOf(shownSnapshot ?: before)
        cursorOverlayManager.moveTo(
            effectiveTarget.centerX, effectiveTarget.centerY
        )
        cursorOverlayManager.showPulse(
            effectiveTarget.centerX, effectiveTarget.centerY
        )
        delay(CURSOR_SETTLE_MS)
        cursorOverlayManager.triggerRipple()
        val ancestor = ScreenLogic.clickableAncestor(
            shownRaw, effectiveTarget
        )
        var clickReturned = false
        if (ancestor != null) {
            val node = findLiveNodeAt(
                ancestor.centerX, ancestor.centerY
            ) { it.isClickable }
            if (node != null) {
                clickReturned = runCatching {
                    node.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK
                    )
                }.getOrDefault(false)
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
            }
        }
        val changedAfterClick = clickReturned &&
            waitHashChange(beforeHash)
        when (ReliabilityLogic.tapVerifyStep(
            clickReturned, changedAfterClick,
            gestureRetried = false, hashChangedAfterGesture = false
        )) {
            "CLICK_OK_CHANGED" -> return TapResult(
                "CLICK_OK_CHANGED", "ACTION_CLICK verified"
            )
        }
        // Retry once with a real gesture at exact bounds center.
        val path = Path().apply {
            moveTo(
                effectiveTarget.centerX.toFloat(),
                effectiveTarget.centerY.toFloat()
            )
        }
        val gestureDone = dispatchGesture(path, TAP_MS)
        val changedAfterGesture = gestureDone &&
            waitHashChange(beforeHash)
        val status = ReliabilityLogic.tapVerifyStep(
            clickReturned, changedAfterClick,
            gestureRetried = true,
            hashChangedAfterGesture = changedAfterGesture
        )
        return TapResult(
            status,
            if (status == ReliabilityLogic.NO_EFFECT) {
                ReliabilityLogic.NO_EFFECT_GUIDANCE
            } else {
                "gesture retry verified"
            }
        )
    }

    /** Tap a snapshot element reliably (parent click -> gesture). */
    suspend fun tapElement(element: UiElement, raw: List<RawNode>): Boolean {
        val targetRaw = element.toRawNode()
        val (shown, shownRaw, _) =
            showOnScreenIfClipped(targetRaw, raw)
        val effective = if (shown === targetRaw) {
            element
        } else {
            element.copy(
                id = shown.id,
                bounds = android.graphics.Rect(
                    shown.boundsLeft, shown.boundsTop,
                    shown.boundsRight, shown.boundsBottom
                ),
                centerX = shown.centerX, centerY = shown.centerY,
                parentId = shown.parentId,
                aggregatedLabel = shown.aggregatedLabel
            )
        }
        cursorOverlayManager.moveTo(effective.centerX, effective.centerY)
        cursorOverlayManager.showPulse(effective.centerX, effective.centerY)
        delay(CURSOR_SETTLE_MS)
        cursorOverlayManager.triggerRipple()
        val ancestor = ScreenLogic.clickableAncestor(
            shownRaw, effective.toRawNode()
        )
        if (ancestor != null) {
            val node = findLiveNodeAt(ancestor.centerX, ancestor.centerY) {
                it.isClickable
            }
            if (node != null) {
                val clicked = runCatching {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
                if (clicked) return true
            }
        }
        // Fallback: real gesture at bounds center.
        val path = Path().apply {
            moveTo(effective.centerX.toFloat(), effective.centerY.toFloat())
        }
        return dispatchGesture(path, TAP_MS)
    }

    /**
     * Type with auto-focus + optional submit (Enter/Search).
     * Clipboard paste fallback only for non-password fields.
     */
    suspend fun typeTextAdvanced(
        text: String,
        targetHint: String?,
        submit: Boolean,
        index: Int? = null,
        sendIntent: Boolean = false
    ): TypeResult {
        val snapshot = service.captureSnapshot()
        val raw = snapshot.elements.map { it.toRawNode() }
        val indexed = AgentLogic.resolveIndexedOrQuery(
            service.indexedCache, raw, index, null
        )?.takeIf { it.isEditable }
        val editable = if (indexed != null) {
            raw.firstOrNull { it.id == indexed.index }
                ?: RawNode(
                    id = indexed.index, isEditable = true,
                    isPassword = indexed.isPassword,
                    boundsLeft = indexed.boundsLeft,
                    boundsTop = indexed.boundsTop,
                    boundsRight = indexed.boundsRight,
                    boundsBottom = indexed.boundsBottom
                )
        } else {
            ScreenLogic.matchEditable(raw, targetHint)
        } ?: return TypeResult(false, false, "no editable field")
        if (editable.isPassword) {
            return TypeResult(false, false, "password field")
        }
        if (editable.occludedByKeyboard && !editable.isFocused) {
            return TypeResult(
                false, false,
                "input box is behind the keyboard"
            )
        }
        val element = snapshot.elementById(editable.id) ?: UiElement(
            id = editable.id, className = "EditText", text = "",
            contentDesc = "",
            bounds = android.graphics.Rect(
                editable.boundsLeft, editable.boundsTop,
                editable.boundsRight, editable.boundsBottom
            ),
            centerX = editable.centerX, centerY = editable.centerY,
            isClickable = editable.isClickable, isEditable = true,
            isScrollable = false, isCheckable = false,
            isPassword = editable.isPassword
        )
        if (!editable.isFocused) {
            tapElement(element, raw)
            delay(FOCUS_WAIT_MS)
        }
        val node = findLiveNodeAt(element.centerX, element.centerY) {
            it.isEditable
        } ?: return TypeResult(false, false, "editable node vanished")
        var typed = false
        try {
            if (node.isPassword) {
                return TypeResult(false, false, "password field")
            }
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo
                        .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text
                )
            }
            typed = node.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT, args
            )
            if (!typed) {
                val clipboard = service.getSystemService(
                    Context.CLIPBOARD_SERVICE
                ) as ClipboardManager
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("shadow", text)
                )
                typed = node.performAction(
                    AccessibilityNodeInfo.ACTION_PASTE
                )
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
        if (!typed) return TypeResult(false, false, "typing failed")
        if (submit || sendIntent) {
            delay(SUBMIT_WAIT_MS)
            val submitted = pressEnterOrSend(text, sendIntent)
            return TypeResult(
                typed = true,
                submitted = submitted,
                detail = if (submitted) {
                    if (sendIntent) "sent/posted" else "submitted"
                } else if (sendIntent) {
                    "typed but Send/Post button not found or had " +
                        "no effect; call see_screen() and " +
                        "tap_coordinates on the send (paper-plane) " +
                        "icon. Do NOT claim it was sent."
                } else {
                    "typed but submit had no effect"
                }
            )
        }
        return TypeResult(typed = true, submitted = false)
    }

    /**
     * submit_active_input (v1.5.2): tap the submit icon resolved
     * next to the focused input (right-adjacent same-row first,
     * then sibling under the same container). Tier-gated: with
     * [sendIntent] only an explicit Tier 2 public
     * send/post/comment/reply control qualifies; without it a
     * public-send control is NEVER tapped (plain submit must
     * not post publicly) — only Tier 1 search or a bare
     * generic submit. Single attempt + hash verification, never a
     * double-send. True only when the screen changed.
     */
    suspend fun submitActiveInput(
        sendIntent: Boolean = false
    ): Boolean = submitActiveInputInternal(sendIntent) ==
        "SUBMITTED"

    /** SUBMITTED / TAPPED_NO_EFFECT / NOT_FOUND / TIER_BLOCKED. */
    private suspend fun submitActiveInputInternal(
        sendIntent: Boolean
    ): String {
        val before = service.captureSnapshot()
        val raw = before.elements.map { it.toRawNode() }
        val resolved = ReliabilityLogic.resolveSubmitActiveInput(
            raw,
            preferredTier = if (sendIntent) {
                SubmitTier.TIER2_PUBLIC_SEND
            } else {
                SubmitTier.TIER1_SEARCH
            }
        ) ?: return "NOT_FOUND"
        // Send intent needs an explicit public send/post/
        // comment/reply control; plain submit may tap Tier 1
        // search or a bare generic submit, never a public-send
        // control.
        val tierOk = if (sendIntent) {
            ReliabilityLogic.isPublicSendControl(resolved.node)
        } else {
            !ReliabilityLogic.isPublicSendControl(resolved.node)
        }
        if (!tierOk) return "TIER_BLOCKED"
        val element = before.elementById(resolved.node.id)
            ?: return "NOT_FOUND"
        val beforeHash = hashOf(before)
        val tapped = tapElement(element, raw)
        if (!tapped) return "NOT_FOUND"
        return if (waitHashChange(beforeHash)) {
            "SUBMITTED"
        } else {
            "TAPPED_NO_EFFECT"
        }
    }

    /**
     * Submit after typing. With explicit send/post intent, first
     * search ALL windows for a Send/Post/Comment button (YouTube
     * paper-plane icon, often in a popup window above keyboard),
     * single attempt + hash verification (never double-send),
     * then IME_ENTER (API 30+), then generic submit button.
     */
    suspend fun pressEnterOrSend(
        typedText: String = "",
        sendIntent: Boolean = false
    ): Boolean {
        if (sendIntent) {
            // Adjacent-icon resolver first (YouTube comment
            // paper-plane next to the focused box).
            when (submitActiveInputInternal(sendIntent = true)) {
                "SUBMITTED" -> return true
                // One attempt only: a second tap could
                // double-post.
                "TAPPED_NO_EFFECT" -> return false
                else -> Unit // NOT_FOUND / TIER_BLOCKED: fall back
            }
            val before = service.captureSnapshot()
            val raw = before.elements.map { it.toRawNode() }
            val send = ReliabilityLogic.matchSendTarget(raw)
            if (send != null) {
                val beforeHash = hashOf(before)
                val element = before.elementById(send.id)
                val tapped = if (element != null) {
                    tapElement(element, raw)
                } else {
                    false
                }
                if (tapped && waitHashChange(beforeHash)) {
                    return true
                }
                // One attempt only: a second tap could double-post.
                if (tapped) return false
            }
        }
        return pressEnter(typedText)
    }

    /** Press Enter/Search: IME_ENTER (API 30+) -> button -> IME tap. */
    suspend fun pressEnter(typedText: String = ""): Boolean {
        for (step in ScreenLogic.submitPlan(Build.VERSION.SDK_INT)) {
            val done = when (step) {
                "IME_ENTER" -> imeEnter()
                "SUBMIT_BUTTON" -> clickSubmitButton(typedText)
                else -> tapImeActionArea()
            }
            if (done) return true
        }
        return false
    }

    private fun imeEnter(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val node = findLiveNode { it.isEditable && it.isFocused }
            ?: findLiveNode { it.isEditable } ?: return false
        val ok = runCatching {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }.getOrDefault(false)
        @Suppress("DEPRECATION")
        runCatching { node.recycle() }
        return ok
    }

    private suspend fun clickSubmitButton(typedText: String): Boolean {
        // Adjacent Tier 1 search icon next to the focused input
        // first; a Tier 2 send/post icon is never tapped here.
        when (submitActiveInputInternal(sendIntent = false)) {
            "SUBMITTED", "TAPPED_NO_EFFECT" -> return true
            else -> Unit
        }
        val snapshot = service.captureSnapshot()
        val raw = snapshot.elements.map { it.toRawNode() }
        val target = ScreenLogic.matchSubmitTarget(raw, typedText)
            ?: return false
        // Generic submit matching must not post publicly either:
        // an explicit Send/Post/Comment/Reply control needs
        // send intent, never plain submit.
        if (ReliabilityLogic.isPublicSendControl(target)) {
            return false
        }
        val element = snapshot.elementById(target.id) ?: return false
        return tapElement(element, raw)
    }

    /** Last resort: tap bottom-right IME action key area. */
    private suspend fun tapImeActionArea(): Boolean {
        val metrics = service.resources.displayMetrics
        val x = metrics.widthPixels * 0.92f
        val y = metrics.heightPixels * 0.96f
        val path = Path().apply { moveTo(x, y) }
        return dispatchGesture(path, TAP_MS)
    }


    // ---- v1.3.2 reliable scroll / search / settle -------------------

    /**
     * Adaptive settle: poll package+content hash every ~175 ms until
     * stable across 2 checks (cap ~2.8 s). Returns settled snapshot.
     */
    suspend fun waitForSettle(): ScreenSnapshot {
        val tracker = SettleTracker()
        var snapshot = service.captureSnapshot()
        while (true) {
            val key = ScrollLogic.contentHash(
                snapshot.packageName,
                snapshot.elements.map { it.toRawNode() }
            )
            when (tracker.poll(key, System.currentTimeMillis())) {
                "SETTLED", "TIMEOUT" -> return snapshot
                else -> {
                    delay(SETTLE_POLL_MS)
                    snapshot = service.captureSnapshot()
                }
            }
        }
    }

    /**
     * Reliable scroll: ACTION_SCROLL_* on largest scrollable node,
     * else gesture swipe from display metrics. Reports whether the
     * screen content actually changed (end-of-page detection).
     *
     * Batched scroll (v1.5.2 `times` param): repeats the single
     * reliable scroll [times] times (clamped 1..30), each with
     * settle + content-hash check, stopping early when the hash
     * stops changing (end of page) or a scroll cannot be
     * performed. [ScrollOutcome.scrollsDone] /
     * [ScrollOutcome.stoppedEarly] report what actually ran;
     * contentChanged is true if any scroll changed the screen.
     */
    suspend fun scrollReliable(
        direction: String,
        amount: ScrollAmount = ScrollAmount.MEDIUM,
        times: Int = 1
    ): ScrollOutcome {
        val wanted = ScrollLogic.clampScrollTimes(times)
        var done = 0
        var anyChanged = false
        var last = ScrollOutcome(
            performed = false, contentChanged = false,
            method = "none", scrollsDone = 0
        )
        while (true) {
            last = scrollOnce(direction, amount)
            done++
            anyChanged = anyChanged || last.contentChanged
            when (ScrollLogic.scrollBatchStep(
                scrollsDone = done, times = wanted,
                lastContentChanged = last.contentChanged,
                lastPerformed = last.performed
            )) {
                "CONTINUE" -> delay(SCROLL_BATCH_SETTLE_MS)
                else -> break
            }
        }
        return last.copy(
            contentChanged = anyChanged,
            scrollsDone = done,
            stoppedEarly = done < wanted
        )
    }

    private suspend fun scrollOnce(
        direction: String,
        amount: ScrollAmount = ScrollAmount.MEDIUM
    ): ScrollOutcome {
        val dir = ScrollLogic.parseDirection(direction)
        val before = service.captureSnapshot()
        val beforeHash = ScrollLogic.contentHash(
            before.packageName, before.elements.map { it.toRawNode() }
        )
        var method = "none"
        var performed = false
        val container = ScrollLogic.largestScrollable(
            before.elements.map { it.toRawNode() }
        )
        if (container != null && (dir == "down" || dir == "up")) {
            val node = findLiveNodeAt(container.centerX, container.centerY) {
                it.isScrollable
            }
            if (node != null) {
                val action = if (dir == "down") {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                performed = runCatching { node.performAction(action) }
                    .getOrDefault(false)
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
                if (performed) method = "node"
            }
        }
        if (!performed) {
            val metrics = service.resources.displayMetrics
            val plan = ScrollLogic.swipePlan(
                dir, amount, metrics.widthPixels, metrics.heightPixels
            )
            cursorOverlayManager.moveTo(
                plan.startX.toInt(), plan.startY.toInt()
            )
            delay(CURSOR_SETTLE_MS)
            val path = Path().apply {
                moveTo(plan.startX, plan.startY)
                lineTo(plan.endX, plan.endY)
            }
            performed = dispatchGesture(path, plan.durationMs)
            if (performed) method = "gesture"
            cursorOverlayManager.moveTo(
                plan.endX.toInt(), plan.endY.toInt()
            )
        }
        val after = waitForSettle()
        val afterHash = ScrollLogic.contentHash(
            after.packageName, after.elements.map { it.toRawNode() }
        )
        return ScrollOutcome(
            performed = performed,
            contentChanged = ScrollLogic.contentChanged(
                beforeHash, afterHash
            ),
            method = method
        )
    }

    /**
     * Scroll until [query] is visible (early stop at page end), then
     * optionally tap it. Returns (found, tapped, scrollsDone).
     */
    suspend fun scrollAndFind(
        query: String,
        direction: String = "down",
        maxScrolls: Int = 6,
        tap: Boolean = false
    ): Triple<Boolean, Boolean, Int> {
        var scrolls = 0
        var lastChanged = true
        while (true) {
            val snapshot = waitForSettle()
            val raw = snapshot.elements.map { it.toRawNode() }
            val match = ScreenLogic.matchTapTarget(raw, query)
            when (ScrollLogic.findStep(
                match != null, scrolls, maxScrolls, lastChanged
            )) {
                "FOUND" -> {
                    var tapped = false
                    if (tap && match != null) {
                        tapped = tapVerified(
                            match, raw, snapshot
                        ).succeeded
                    }
                    return Triple(true, tapped, scrolls)
                }
                "SCROLL_AGAIN" -> {
                    val outcome = scrollReliable(direction)
                    scrolls++
                    lastChanged = outcome.contentChanged
                }
                else -> return Triple(false, false, scrolls)
            }
        }
    }


    // ---- v1.5.0 indexed / coordinate / native control -------------

    /**
     * Tap the exact indexed element from the last shown snapshot
     * with pre-tap freshness + zero-guessing verification.
     * Long-press keeps its own path (no hash retry: a long-press
     * menu may legitimately look unchanged in the tree).
     */
    suspend fun tapIndexed(
        index: Int?,
        query: String?,
        longPress: Boolean = false
    ): TapResult {
        val snapshot = service.captureSnapshot()
        val raw = snapshot.elements.map { it.toRawNode() }
        val cached = AgentLogic.resolveIndexedOrQuery(
            service.indexedCache, raw, index, query
        ) ?: return TapResult("NOT_FOUND", query ?: "[$index]")
        if (cached.isPassword) {
            return TapResult("BLOCKED", "password field")
        }
        // Pre-tap freshness: index targets must still exist on the
        // fresh screen with the same label near the same bounds.
        val fresh: RawNode = if (index != null && query.isNullOrBlank()) {
            ReliabilityLogic.freshMatch(cached, raw)
                ?: return TapResult(
                    "STALE_SNAPSHOT",
                    "Screen changed since that snapshot; use the " +
                        "fresh elements in this result and tap the " +
                        "new index."
                )
        } else {
            raw.firstOrNull { it.id == cached.index }
                ?: RawNode(
                    id = cached.index,
                    text = cached.label,
                    isClickable = cached.isClickable,
                    isEditable = cached.isEditable,
                    isPassword = cached.isPassword,
                    boundsLeft = cached.boundsLeft,
                    boundsTop = cached.boundsTop,
                    boundsRight = cached.boundsRight,
                    boundsBottom = cached.boundsBottom
                )
        }
        if (fresh.occludedByKeyboard) {
            return TapResult(
                "OCCLUDED_BY_KEYBOARD",
                "Target is behind the keyboard; scroll or close " +
                    "the keyboard first."
            )
        }
        if (!longPress) {
            return tapVerified(fresh, raw, snapshot)
        }
        val (shownFresh, _, _) = showOnScreenIfClipped(fresh, raw)
        cursorOverlayManager.moveTo(shownFresh.centerX, shownFresh.centerY)
        cursorOverlayManager.showPulse(shownFresh.centerX, shownFresh.centerY)
        delay(CURSOR_SETTLE_MS)
        cursorOverlayManager.triggerRipple()
        val node = findLiveNodeAt(shownFresh.centerX, shownFresh.centerY) {
            it.isLongClickable
        }
        if (node != null) {
            val pressed = runCatching {
                node.performAction(
                    AccessibilityNodeInfo.ACTION_LONG_CLICK
                )
            }.getOrDefault(false)
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
            if (pressed) return TapResult("LONG_PRESS_OK")
        }
        val path = Path().apply {
            moveTo(shownFresh.centerX.toFloat(), shownFresh.centerY.toFloat())
        }
        val done = dispatchGesture(path, LONG_PRESS_MS)
        return TapResult(
            if (done) "LONG_PRESS_OK" else "FAILED",
            "long-press gesture"
        )
    }

    /** Tap normalized 0..1000 coordinates (vision fallback). */
    suspend fun tapCoordinates(xNorm: Double, yNorm: Double): Boolean {
        val metrics = service.resources.displayMetrics
        val x = AgentLogic.normToPx(xNorm, metrics.widthPixels)
        val y = AgentLogic.normToPx(yNorm, metrics.heightPixels)
        cursorOverlayManager.moveTo(x, y)
        cursorOverlayManager.showPulse(x, y)
        delay(CURSOR_SETTLE_MS)
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatchGesture(path, TAP_MS)
    }

    /** Swipe between normalized 0..1000 endpoints. */
    suspend fun swipeGesture(
        x1: Double, y1: Double, x2: Double, y2: Double,
        durationMs: Long
    ): Boolean {
        val metrics = service.resources.displayMetrics
        val plan = AgentLogic.swipeGesturePlan(
            x1, y1, x2, y2, durationMs,
            metrics.widthPixels, metrics.heightPixels
        )
        cursorOverlayManager.moveTo(
            plan.startX.toInt(), plan.startY.toInt()
        )
        cursorOverlayManager.showPulse(
            plan.startX.toInt(), plan.startY.toInt()
        )
        delay(CURSOR_SETTLE_MS)
        val path = Path().apply {
            moveTo(plan.startX, plan.startY)
            lineTo(plan.endX, plan.endY)
        }
        val done = dispatchGesture(path, plan.durationMs)
        cursorOverlayManager.moveTo(
            plan.endX.toInt(), plan.endY.toInt()
        )
        cursorOverlayManager.showPulse(
            plan.endX.toInt(), plan.endY.toInt()
        )
        return done
    }

    /** Global-action system shortcuts (notifications, recents...). */
    fun globalSystemAction(action: String): Boolean {
        val global = when (action) {
            "notifications" ->
                AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" ->
                AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "lock_screen" -> {
                if (Build.VERSION.SDK_INT < 28) return false
                AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            }
            else -> return false
        }
        return service.performGlobalAction(global)
    }

    private fun findLiveNodeAt(
        x: Int,
        y: Int,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? = findLiveNode { node ->
        val bounds = android.graphics.Rect()
        node.getBoundsInScreen(bounds)
        bounds.contains(x, y) && predicate(node)
    }

    private fun findLiveNode(
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        // Search every window (popup/comment dialogs included).
        val roots = service.liveRoots()
        try {
            for ((_, root) in roots) {
                searchNode(root, predicate, isRoot = true)
                    ?.let { return it }
            }
            return null
        } finally {
            roots.forEach { (_, root) ->
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }
    }

    private fun searchNode(
        node: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
        isRoot: Boolean = false
    ): AccessibilityNodeInfo? {
        if (node.isVisibleToUser && predicate(node)) {
            return AccessibilityNodeInfo.obtain(node)
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = searchNode(child, predicate)
            if (found != null) {
                if (!isRoot) {
                    @Suppress("DEPRECATION")
                    runCatching { node.recycle() }
                }
                return found
            }
        }
        if (!isRoot) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
        return null
    }

    companion object {
        private val TARGETED_ACTIONS = setOf(
            AgentActionType.TAP,
            AgentActionType.LONG_PRESS,
            AgentActionType.TYPE
        )
        private const val TAP_MS = 80L
        private const val LONG_PRESS_MS = 600L
        private const val SWIPE_MS = 350L
        private const val WAIT_MS = 1000L
        private const val CURSOR_SETTLE_MS = 280L
        private const val FOCUS_SETTLE_MS = 250L
        private const val FOCUS_WAIT_MS = 200L
        private const val SUBMIT_WAIT_MS = 300L
        private const val GESTURE_TIMEOUT_MS = 3000L
        private const val SWIPE_FRACTION = 0.6f
        private const val SETTLE_POLL_MS = 175L
        private const val TAP_VERIFY_WAIT_MS = 1_200L
        private const val TAP_VERIFY_POLL_MS = 150L
        private const val SHOW_ON_SCREEN_SETTLE_MS = 200L
        private const val SCROLL_BATCH_SETTLE_MS = 100L
    }
}
