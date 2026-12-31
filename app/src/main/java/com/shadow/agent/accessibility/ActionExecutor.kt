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

/**
 * Verified tap outcome (zero-guessing, v1.5.1). [screenChanged]
 * is the post-action screen-hash verdict (true = SCREEN_CHANGED,
 * false = NO_EFFECT_SCREEN_UNCHANGED, null = not hash-verified,
 * e.g. long-press); [tier] names the click tier that landed
 * (NODE / ANCESTOR / GESTURE, v1.5.16).
 */
data class TapResult(
    val status: String,
    val detail: String = "",
    val screenChanged: Boolean? = null,
    val tier: String = ""
) {
    val succeeded: Boolean
        get() = status == "CLICK_OK_CHANGED" ||
            status == "GESTURE_OK_CHANGED" ||
            status == "LONG_PRESS_OK" ||
            status == "DOUBLE_TAP_OK" ||
            status == "SET_PROGRESS_OK" ||
            status == "EXPAND_OK" || status == "COLLAPSE_OK" ||
            status == "DISMISS_OK" ||
            status == "SHOW_ON_SCREEN_OK" ||
            status == "DRAG_OK" || status == "PINCH_OK" ||
            status == "SWIPE_OK"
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
        // v1.5.22: pre-approval NEVER skips re-evaluation in
        // a banking/UPI/payment package (hard stop there).
        val verdict = if (safetyPreApproved &&
            !AgentLogic.isPaymentPackage(snapshot.packageName)
        ) {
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

        // TOCTOU (v1.5.22): a confirmation can sit for up to
        // 60 s while the screen changes underneath. Re-resolve
        // the target on a FRESH snapshot and verify identity
        // (package + label + bounds) + SafetyGate immediately
        // before dispatch; abort on any change instead of
        // tapping stale coordinates.
        var effectiveTarget = target
        if (action.type in TARGETED_ACTIONS && target != null) {
            val fresh = reverifyTarget(snapshot, target)
                ?: return ExecutionResult.Failed(
                    "Target changed while waiting for " +
                        "confirmation; action aborted, " +
                        "nothing was tapped."
                )
            val freshVerdict = safetyGate.evaluate(
                action = action,
                target = fresh,
                packageName =
                    ShadowAccessibilityService
                        .foregroundPackage.value,
                screenText = "",
                strictMode = strictMode
            )
            if (freshVerdict.level == RiskLevel.BLOCKED) {
                return ExecutionResult.Blocked(
                    freshVerdict.reason
                )
            }
            effectiveTarget = fresh
        }

        return try {
            val succeeded = when (action.type) {
                AgentActionType.TAP ->
                    tap(effectiveTarget!!, longPress = false)
                AgentActionType.LONG_PRESS ->
                    tap(effectiveTarget!!, longPress = true)
                AgentActionType.TYPE ->
                    typeText(effectiveTarget!!, action.text)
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

    /**
     * Fresh-snapshot identity check for [target] (TOCTOU):
     * same package, same label, bounds centre within
     * tolerance. Returns the FRESH element to act on, or
     * null when the screen moved on.
     */
    private fun reverifyTarget(
        snapshot: ScreenSnapshot,
        target: UiElement
    ): UiElement? {
        val freshSnap = runCatching {
            service.captureSnapshot()
        }.getOrNull() ?: return null
        if (freshSnap.packageName != snapshot.packageName) {
            return null
        }
        val expected = identityOf(snapshot.packageName, target)
        val candidates = listOfNotNull(
            freshSnap.elementById(target.id)
        ) + freshSnap.elements
        return candidates.firstOrNull { candidate ->
            com.shadow.agent.safety.TapIdentityLogic.stillSame(
                expected,
                freshSnap.packageName,
                identityOf(freshSnap.packageName, candidate)
            )
        }
    }

    private fun identityOf(
        packageName: String,
        element: UiElement
    ): com.shadow.agent.safety.TapIdentityLogic.Identity =
        com.shadow.agent.safety.TapIdentityLogic.Identity(
            packageName = packageName,
            label = element.text.ifBlank {
                element.contentDesc
            }.ifBlank { element.aggregatedLabel },
            centerX = element.centerX,
            centerY = element.centerY,
            boundsLeft = element.bounds.left,
            boundsTop = element.bounds.top,
            boundsRight = element.bounds.right,
            boundsBottom = element.bounds.bottom
        )

    private suspend fun tap(target: UiElement, longPress: Boolean): Boolean {
        if (target.isPassword) return false
        // Hard block applies to this gesture too (payment
        // package / OTP-PIN label), not only blind tiers.
        val hardBlock = safetyGate.hardBlockReason(
            packageName =
                ShadowAccessibilityService
                    .foregroundPackage.value,
            targetLabel = target.text.ifBlank {
                target.contentDesc
            },
            targetIsPassword = target.isPassword
        )
        if (hardBlock != null) return false
        // Never gesture-tap through the keyboard: if the point is
        // inside the live IME window the tap would hit Gboard,
        // not the target.
        val metrics = service.resources.displayMetrics
        val verdict = ClickTierLogic.gesturePointVerdict(
            target.centerX, target.centerY,
            imeBounds = service.imeWindowBounds(),
            safetyBlocked = hardBlock != null,
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels
        )
        if (verdict != "OK") return false
        cursorOverlayManager.moveTo(target.centerX, target.centerY)
        cursorOverlayManager.showTapIndicator(
            target.centerX, target.centerY
        )
        delay(CURSOR_SETTLE_MS)
        cursorOverlayManager.triggerRipple()
        val path = Path().apply {
            moveTo(target.centerX.toFloat(), target.centerY.toFloat())
        }
        val duration = if (longPress) LONG_PRESS_MS else TAP_MS
        return dispatchGesture(path, duration)
    }

    private suspend fun typeText(target: UiElement, text: String): Boolean {
        if (target.isPassword) return false
        tap(target, longPress = false)
        // Event-driven focus/IME settle (was a fixed delay).
        waitForUiQuiet(maxMs = 600L, debounceMs = 120L)
        val node = service.findEditableNodeAt(target.centerX, target.centerY)
            ?: return false
        try {
            return injectText(node, text)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    /**
     * Text injection (v1.5.16): ACTION_SET_TEXT, then VERIFY by
     * re-reading the field (the performAction return value alone
     * is not trusted). Only when verification fails, fall back to
     * focus + select-all + ACTION_PASTE, then verify again. The
     * user's clipboard is saved in RAM before the paste and
     * restored in `finally` — on success, failure, and exception
     * alike — and clip contents are never logged. When the
     * original clip cannot be read (Android 10+ restricts
     * clipboard reads for non-focused apps), the clip is cleared
     * after the paste instead of leaving the injected text
     * behind; the original was already overwritten by then.
     * Password fields are never injected into.
     */
    private fun injectText(
        node: AccessibilityNodeInfo,
        text: String
    ): Boolean {
        if (node.isPassword) return false
        runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val arguments = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo
                    .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        runCatching {
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT, arguments
            )
        }
        val observedAfterSet = readNodeText(node)
        if (TextInjectionLogic.step(
                observedAfterSet, text, pasteTried = false
            ) == "VERIFIED"
        ) {
            return true
        }
        val clipboard = service.getSystemService(
            Context.CLIPBOARD_SERVICE
        ) as? ClipboardManager ?: return false
        val savedClip = runCatching { clipboard.primaryClip }
            .getOrNull()
        try {
            runCatching {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            }
            // Select existing content so paste replaces it instead
            // of appending to whatever SET_TEXT left behind.
            val existingLength = readNodeText(node)?.length ?: 0
            if (existingLength > 0) {
                val selection = Bundle().apply {
                    putInt(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SELECTION_START_INT,
                        0
                    )
                    putInt(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SELECTION_END_INT,
                        existingLength
                    )
                }
                runCatching {
                    node.performAction(
                        AccessibilityNodeInfo.ACTION_SET_SELECTION,
                        selection
                    )
                }
            }
            clipboard.setPrimaryClip(
                ClipData.newPlainText("shadow", text)
            )
            runCatching {
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            return TextInjectionLogic.step(
                observedAfterSet, text, pasteTried = true,
                observedAfterPaste = readNodeText(node)
            ) == "VERIFIED"
        } finally {
            // Restore even on failure; never log clip contents.
            runCatching {
                if (savedClip != null) {
                    clipboard.setPrimaryClip(savedClip)
                } else {
                    clipboard.setPrimaryClip(
                        ClipData.newPlainText("", "")
                    )
                }
            }
        }
    }

    /** Current field text after a refresh; null when unreadable. */
    private fun readNodeText(node: AccessibilityNodeInfo): String? =
        runCatching {
            node.refresh()
            node.text?.toString()
        }.getOrNull()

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
     * Waits (up to 1.2 s) for the screen hash to change after a
     * tap. Event-driven first (v1.5.16): a window-state/content
     * event triggers an immediate hash check; the 150 ms poll
     * tick remains only as a fallback for changes that fire no
     * content event. True as soon as the hash changes.
     */
    private suspend fun waitHashChange(
        beforeHash: String,
        maxWaitMs: Long = TAP_VERIFY_WAIT_MS
    ): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var lastEventSeen =
            ShadowAccessibilityService.lastUiEventAtMs.value
        var lastCheckAtMs = 0L
        while (true) {
            val now = System.currentTimeMillis()
            val eventAt =
                ShadowAccessibilityService.lastUiEventAtMs.value
            if (eventAt != lastEventSeen ||
                now - lastCheckAtMs >= TAP_VERIFY_POLL_MS
            ) {
                lastEventSeen = eventAt
                lastCheckAtMs = now
                if (hashOf(service.captureSnapshot()) != beforeHash) {
                    return true
                }
            }
            if (now >= deadline) {
                return hashOf(service.captureSnapshot()) != beforeHash
            }
            delay(EVENT_TICK_MS)
        }
    }

    /**
     * ACTION_SHOW_ON_SCREEN before tapping a clipped / partially
     * offscreen target (v1.5.2, e.g. a comment row half under
     * the keyboard or a chip cut off at the screen edge), with an
     * event-driven settle, then re-resolves the target by label
     * on the fresh snapshot. Returns (target, rawNodes,
     * freshSnapshot); the inputs unchanged when no show was
     * needed/performed.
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
        // Event-driven settle for the scroll-into-view animation
        // (was a fixed 200 ms delay).
        waitForUiQuiet(maxMs = 600L, debounceMs = 120L)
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

    /**
     * 3-tier verified click (v1.5.16, zero-guessing preserved):
     * tier 1 ACTION_CLICK on the node itself, tier 2 ACTION_CLICK
     * on the nearest clickable ancestor, tier 3 dispatchGesture
     * at the exact bounds centre. A tier that returns false falls
     * through immediately; a tier that returns true must change
     * the post-action screen hash (SCREEN_CHANGED) or the next
     * tier runs. The gesture tier is pre-verified: its point must
     * be outside the live IME (TYPE_INPUT_METHOD) window and
     * outside every SafetyGate hard-blocked region (password /
     * OTP-PIN target, banking/UPI/payment app), otherwise it is
     * skipped and the result says why. Still unchanged after all
     * tiers -> NO_EFFECT_SCREEN_UNCHANGED, never claimed success.
     */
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
        val beforeSnapshot = shownSnapshot ?: before
        val beforeHash = hashOf(beforeSnapshot)
        cursorOverlayManager.moveTo(
            effectiveTarget.centerX, effectiveTarget.centerY
        )
        cursorOverlayManager.showTapIndicator(
            effectiveTarget.centerX, effectiveTarget.centerY
        )
        delay(CURSOR_SETTLE_MS)
        cursorOverlayManager.triggerRipple()
        val ancestor = ScreenLogic.clickableAncestor(
            shownRaw, effectiveTarget
        )
        val label = ReliabilityLogic.labelOf(effectiveTarget)
            .ifBlank {
                ancestor?.let { ReliabilityLogic.labelOf(it) }
                    .orEmpty()
            }
        val hardBlock = safetyGate.hardBlockReason(
            packageName = beforeSnapshot.packageName,
            targetLabel = label,
            targetIsPassword = effectiveTarget.isPassword,
            screenText = beforeSnapshot.compactPromptText
        )
        // v1.5.22: hard block stops EVERY tier (NODE and
        // ANCESTOR ACTION_CLICK included), not only the
        // gesture tier — a precise tap inside a banking/UPI
        // app or on an OTP/PIN target never runs.
        if (hardBlock != null) {
            return TapResult("BLOCKED", hardBlock)
        }
        val metrics = service.resources.displayMetrics
        val gestureVerdict = ClickTierLogic.gesturePointVerdict(
            effectiveTarget.centerX, effectiveTarget.centerY,
            imeBounds = service.imeWindowBounds(),
            safetyBlocked = hardBlock != null,
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels
        )
        val plan = ClickTierLogic.plan(
            hasClickableAncestor = ancestor != null,
            ancestorIsTarget = ancestor?.id == effectiveTarget.id,
            gesturePointAllowed = gestureVerdict == "OK"
        )
        var lastTier = ""
        for (tier in plan) {
            val performed = when (tier) {
                ClickTier.NODE ->
                    clickLiveNodeFor(effectiveTarget) { true }
                ClickTier.ANCESTOR -> ancestor?.let {
                    clickLiveNodeFor(it) { node -> node.isClickable }
                } ?: false
                ClickTier.GESTURE -> {
                    cursorOverlayManager.showTapIndicator(
                        effectiveTarget.centerX,
                        effectiveTarget.centerY
                    )
                    val path = Path().apply {
                        moveTo(
                            effectiveTarget.centerX.toFloat(),
                            effectiveTarget.centerY.toFloat()
                        )
                    }
                    dispatchGesture(path, TAP_MS)
                }
            }
            if (!performed) continue
            lastTier = tier.name
            if (waitHashChange(beforeHash)) {
                return TapResult(
                    status = ClickTierLogic.successStatus(tier),
                    detail = "${ClickTierLogic.SCREEN_CHANGED} " +
                        "via ${tier.name} tier",
                    screenChanged = true,
                    tier = tier.name
                )
            }
            // Performed but no visible change: next tier.
        }
        val detail = when (gestureVerdict) {
            "IN_IME" ->
                "${ReliabilityLogic.NO_EFFECT}: gesture tier " +
                    "skipped, tap point is inside the keyboard " +
                    "(IME) window. Scroll or close the keyboard " +
                    "first. " + ReliabilityLogic.NO_EFFECT_GUIDANCE
            "BLOCKED_REGION" ->
                "${ReliabilityLogic.NO_EFFECT}: gesture tier " +
                    "skipped, SafetyGate hard block ($hardBlock). " +
                    "Do NOT retry with tap_coordinates."
            "OFF_SCREEN" ->
                "${ReliabilityLogic.NO_EFFECT}: gesture tier " +
                    "skipped, tap point is off screen. " +
                    ReliabilityLogic.NO_EFFECT_GUIDANCE
            else -> ReliabilityLogic.NO_EFFECT_GUIDANCE
        }
        return TapResult(
            status = ReliabilityLogic.NO_EFFECT,
            detail = detail,
            screenChanged = false,
            tier = lastTier
        )
    }

    /**
     * ACTION_CLICK on the live node for [rawNode]: exact-bounds
     * match first, else the smallest node matching [predicate]
     * that contains the centre (never a big container that merely
     * contains the point). True only when ACTION_CLICK returned
     * true.
     */
    private fun clickLiveNodeFor(
        rawNode: RawNode,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): Boolean {
        val node = findLiveNodeFor(rawNode, predicate) ?: return false
        val clicked = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        @Suppress("DEPRECATION")
        runCatching { node.recycle() }
        return clicked
    }

    /**
     * Tap a snapshot element reliably (node -> clickable ancestor
     * -> gesture, v1.5.16). Password elements are refused; the
     * gesture tier verifies its point is outside the IME window
     * and outside SafetyGate hard-blocked regions. Callers that
     * need proof of effect hash-verify themselves (submit path).
     */
    suspend fun tapElement(element: UiElement, raw: List<RawNode>): Boolean {
        if (element.isPassword) return false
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
        cursorOverlayManager.showTapIndicator(
            effective.centerX, effective.centerY
        )
        delay(CURSOR_SETTLE_MS)
        cursorOverlayManager.triggerRipple()
        val effectiveRaw = effective.toRawNode()
        val ancestor = ScreenLogic.clickableAncestor(
            shownRaw, effectiveRaw
        )
        val label = ReliabilityLogic.labelOf(effectiveRaw).ifBlank {
            ancestor?.let { ReliabilityLogic.labelOf(it) }.orEmpty()
        }
        val hardBlock = safetyGate.hardBlockReason(
            packageName =
                ShadowAccessibilityService.foregroundPackage.value,
            targetLabel = label,
            targetIsPassword = effective.isPassword
        )
        if (hardBlock != null) return false
        val metrics = service.resources.displayMetrics
        val gestureVerdict = ClickTierLogic.gesturePointVerdict(
            effective.centerX, effective.centerY,
            imeBounds = service.imeWindowBounds(),
            safetyBlocked = hardBlock != null,
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels
        )
        val plan = ClickTierLogic.plan(
            hasClickableAncestor = ancestor != null,
            ancestorIsTarget = ancestor?.id == effectiveRaw.id,
            gesturePointAllowed = gestureVerdict == "OK"
        )
        for (tier in plan) {
            val performed = when (tier) {
                ClickTier.NODE ->
                    clickLiveNodeFor(effectiveRaw) { true }
                ClickTier.ANCESTOR -> ancestor?.let {
                    clickLiveNodeFor(it) { node -> node.isClickable }
                } ?: false
                ClickTier.GESTURE -> {
                    val path = Path().apply {
                        moveTo(
                            effective.centerX.toFloat(),
                            effective.centerY.toFloat()
                        )
                    }
                    dispatchGesture(path, TAP_MS)
                }
            }
            if (performed) return true
        }
        return false
    }

    /**
     * Type with auto-focus + optional submit (Enter/Search).
     * Injection is verified (SET_TEXT -> re-read -> paste
     * fallback with clipboard save/restore, see [injectText]);
     * password/OTP/PIN fields are hard-blocked by SafetyGate.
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
        // SafetyGate hard block: never type into OTP/PIN/CVV/
        // UPI-PIN fields or on such screens (defense in depth;
        // the tool path already gate-evaluates TYPE).
        val typeBlock = safetyGate.typeBlockReason(
            packageName = snapshot.packageName,
            targetLabel = ReliabilityLogic.labelOf(editable),
            targetIsPassword = editable.isPassword,
            screenText = snapshot.compactPromptText
        )
        if (typeBlock != null) {
            return TypeResult(false, false, "blocked: $typeBlock")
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
            // Event-driven focus/IME settle (was a fixed delay).
            waitForUiQuiet(maxMs = 600L, debounceMs = 120L)
        }
        val node = findLiveNodeAt(element.centerX, element.centerY) {
            it.isEditable
        } ?: return TypeResult(false, false, "editable node vanished")
        var typed = false
        try {
            if (node.isPassword) {
                return TypeResult(false, false, "password field")
            }
            typed = injectText(node, text)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
        if (!typed) {
            return TypeResult(
                false, false,
                "typing failed (field text did not verify)"
            )
        }
        if (submit || sendIntent) {
            // Let the Send/Search control enable after typing:
            // event-driven quiet wait (was a fixed delay).
            waitForUiQuiet(maxMs = 800L, debounceMs = 150L)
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
     * Event-driven UI-quiet wait (v1.5.16): returns once no
     * TYPE_WINDOW_STATE_CHANGED / TYPE_WINDOW_CONTENT_CHANGED
     * event has arrived for [debounceMs] (default 180 ms), or at
     * the [maxMs] cap (default 1000 ms), whichever comes first.
     * Replaces the fixed settle delays in the control path; the
     * pure decision lives in [EventSettleLogic].
     */
    suspend fun waitForUiQuiet(
        maxMs: Long = EventSettleLogic.MAX_WAIT_MS,
        debounceMs: Long = EventSettleLogic.DEBOUNCE_MS
    ) {
        val startedAtMs = System.currentTimeMillis()
        while (true) {
            val nowMs = System.currentTimeMillis()
            val lastEventMs =
                ShadowAccessibilityService.lastUiEventAtMs.value
            when (EventSettleLogic.decision(
                startedAtMs, lastEventMs, nowMs, debounceMs, maxMs
            )) {
                "WAITING" -> delay(
                    EventSettleLogic.waitMs(
                        startedAtMs, lastEventMs, nowMs,
                        debounceMs, maxMs
                    ).coerceIn(1L, EVENT_TICK_MS)
                )
                else -> return
            }
        }
    }

    /**
     * Event-driven settle (v1.5.16): debounce 180 ms of UI-event
     * quiet, hard cap 1000 ms, plus a content-hash stability
     * check — if the hash moved during the quiet window without
     * (or after) an event, that counts as activity and the
     * debounce restarts inside the same cap. Returns the settled
     * snapshot. (Was: 175 ms hash polling, 2 stable checks,
     * ~2.8 s cap.)
     */
    suspend fun waitForSettle(
        maxWaitMs: Long = EventSettleLogic.MAX_WAIT_MS,
        debounceMs: Long = EventSettleLogic.DEBOUNCE_MS
    ): ScreenSnapshot {
        val startedAtMs = System.currentTimeMillis()
        var lastHash = hashOf(service.captureSnapshot())
        var hashActivityAtMs = 0L
        while (true) {
            val nowMs = System.currentTimeMillis()
            val lastEventMs = maxOf(
                ShadowAccessibilityService.lastUiEventAtMs.value,
                hashActivityAtMs
            )
            when (EventSettleLogic.decision(
                startedAtMs, lastEventMs, nowMs,
                debounceMs, maxWaitMs
            )) {
                "WAITING" -> delay(
                    EventSettleLogic.waitMs(
                        startedAtMs, lastEventMs, nowMs,
                        debounceMs, maxWaitMs
                    ).coerceIn(1L, EVENT_TICK_MS)
                )
                "TIMEOUT" -> return service.captureSnapshot()
                else -> {
                    val fresh = service.captureSnapshot()
                    val freshHash = hashOf(fresh)
                    if (freshHash == lastHash) return fresh
                    lastHash = freshHash
                    hashActivityAtMs = System.currentTimeMillis()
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
                // scrollOnce already event-settles; no extra
                // fixed delay between batched scrolls.
                "CONTINUE" -> Unit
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
            // Largest scrollable containing the centre: the
            // container the snapshot picked, not an inner list.
            val node = findLiveNodeAt(
                container.centerX, container.centerY,
                smallest = false
            ) {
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
            performed = gestureSwipe(dir, amount)
            if (performed) method = "gesture"
        }
        var after = waitForSettle()
        var afterHash = hashOf(after)
        if (performed && method == "node" &&
            afterHash == beforeHash && dir != "up"
        ) {
            // Node claimed the scroll but nothing moved (nested
            // scroller / already at the end): one gesture try.
            // Never for "up": that gesture drags down and would
            // trigger pull-to-refresh at the top of a feed.
            if (gestureSwipe(dir, amount)) {
                method = "node+gesture"
                after = waitForSettle()
                afterHash = hashOf(after)
            }
        }
        return ScrollOutcome(
            performed = performed,
            contentChanged = ScrollLogic.contentChanged(
                beforeHash, afterHash
            ),
            method = method
        )
    }

    /** Gesture swipe for [dir]/[amount] from display metrics. */
    private suspend fun gestureSwipe(
        dir: String,
        amount: ScrollAmount
    ): Boolean {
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
        val performed = dispatchGesture(path, plan.durationMs)
        cursorOverlayManager.moveTo(
            plan.endX.toInt(), plan.endY.toInt()
        )
        return performed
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
        // Duplicate-hash stop (v1.5.16): a screen hash already
        // seen in this search means scrolling is cycling
        // (carousel / recycling feed) or stuck at the end.
        val seenHashes = mutableSetOf<String>()
        while (true) {
            val snapshot = waitForSettle()
            val raw = snapshot.elements.map { it.toRawNode() }
            val match = ScreenLogic.matchTapTarget(raw, query)
            val hash = hashOf(snapshot)
            val duplicateHash = hash in seenHashes
            seenHashes += hash
            when (ScrollLogic.findStep(
                match != null, scrolls, maxScrolls, lastChanged,
                duplicateHash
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
        val (shownFresh, _, shownSnapshot) =
            showOnScreenIfClipped(fresh, raw)
        cursorOverlayManager.moveTo(shownFresh.centerX, shownFresh.centerY)
        cursorOverlayManager.showTapIndicator(
            shownFresh.centerX, shownFresh.centerY
        )
        delay(CURSOR_SETTLE_MS)
        cursorOverlayManager.triggerRipple()
        // PART2: long-press is hash-verified like tap. A
        // performed long-click with an unchanged screen is
        // NO_EFFECT_SCREEN_UNCHANGED, never claimed success
        // (e.g. text-selection handles the tree cannot see).
        val longPressBeforeHash = hashOf(shownSnapshot ?: snapshot)
        val longPressBlock = safetyGate.hardBlockReason(
            packageName = (shownSnapshot ?: snapshot).packageName,
            targetLabel = ReliabilityLogic.labelOf(shownFresh),
            targetIsPassword = shownFresh.isPassword,
            screenText =
                (shownSnapshot ?: snapshot).compactPromptText
        )
        if (longPressBlock != null) {
            return TapResult("BLOCKED", longPressBlock)
        }
        val node = findLiveNodeFor(shownFresh) {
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
            if (pressed) {
                return if (waitHashChange(longPressBeforeHash)) {
                    TapResult(
                        "LONG_PRESS_OK",
                        "SCREEN_CHANGED via NODE tier",
                        screenChanged = true,
                        tier = ClickTier.NODE.name
                    )
                } else {
                    TapResult(
                        ReliabilityLogic.NO_EFFECT,
                        ReliabilityLogic.NO_EFFECT_GUIDANCE,
                        screenChanged = false,
                        tier = ClickTier.NODE.name
                    )
                }
            }
        }
        // Gesture long-press: same point verification as the
        // tap gesture tier (outside IME, no hard-blocked region).
        val beforeSnapshot = shownSnapshot ?: snapshot
        val hardBlock = safetyGate.hardBlockReason(
            packageName = beforeSnapshot.packageName,
            targetLabel = ReliabilityLogic.labelOf(shownFresh),
            targetIsPassword = shownFresh.isPassword,
            screenText = beforeSnapshot.compactPromptText
        )
        val metrics = service.resources.displayMetrics
        val verdict = ClickTierLogic.gesturePointVerdict(
            shownFresh.centerX, shownFresh.centerY,
            imeBounds = service.imeWindowBounds(),
            safetyBlocked = hardBlock != null,
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels
        )
        if (verdict != "OK") {
            return TapResult(
                "FAILED",
                "long-press gesture skipped: $verdict" +
                    (hardBlock?.let { " ($it)" } ?: "")
            )
        }
        val path = Path().apply {
            moveTo(shownFresh.centerX.toFloat(), shownFresh.centerY.toFloat())
        }
        val done = dispatchGesture(path, LONG_PRESS_MS)
        if (!done) {
            return TapResult(
                "FAILED", "long-press gesture",
                screenChanged = false, tier = ClickTier.GESTURE.name
            )
        }
        return if (waitHashChange(longPressBeforeHash)) {
            TapResult(
                "LONG_PRESS_OK",
                "SCREEN_CHANGED via GESTURE tier",
                screenChanged = true, tier = ClickTier.GESTURE.name
            )
        } else {
            TapResult(
                ReliabilityLogic.NO_EFFECT,
                ReliabilityLogic.NO_EFFECT_GUIDANCE,
                screenChanged = false, tier = ClickTier.GESTURE.name
            )
        }
    }

    /**
     * Tap normalized 0..1000 coordinates (vision fallback).
     * Blind point tap, so it is hard-verified first (v1.5.16):
     * the point must be outside the IME window, and the element
     * under the point must not be a password/OTP/PIN target or a
     * payment control, nor the foreground app a banking/UPI/
     * payment app — coordinate taps have no confirmation card,
     * so those go through tap_element + SafetyGate confirmation
     * instead. Returns false when refused.
     */
    suspend fun tapCoordinates(xNorm: Double, yNorm: Double): Boolean {
        val metrics = service.resources.displayMetrics
        val x = AgentLogic.normToPx(xNorm, metrics.widthPixels)
        val y = AgentLogic.normToPx(yNorm, metrics.heightPixels)
        val snapshot = service.captureSnapshot()
        val atPoint = snapshot.elements
            .filter { it.bounds.contains(x, y) }
            .minByOrNull {
                it.bounds.width().toLong() * it.bounds.height()
            }
        val label = atPoint?.let {
            ReliabilityLogic.labelOf(it.toRawNode())
        }.orEmpty()
        val hardBlock = safetyGate.hardBlockReason(
            packageName = snapshot.packageName,
            targetLabel = label,
            targetIsPassword = atPoint?.isPassword == true,
            screenText = snapshot.compactPromptText,
            includePaymentLabel = true
        )
        val verdict = ClickTierLogic.gesturePointVerdict(
            x, y,
            imeBounds = service.imeWindowBounds(),
            safetyBlocked = hardBlock != null,
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels
        )
        if (verdict != "OK") return false
        cursorOverlayManager.moveTo(x, y)
        cursorOverlayManager.showTapIndicator(x, y)
        delay(CURSOR_SETTLE_MS)
        // TOCTOU re-verify immediately before dispatch: same
        // package, same element identity under the point,
        // still no hard block. Changed screen = no tap.
        val freshSnap = service.captureSnapshot()
        if (freshSnap.packageName != snapshot.packageName) {
            return false
        }
        val freshAtPoint = freshSnap.elements
            .filter { it.bounds.contains(x, y) }
            .minByOrNull {
                it.bounds.width().toLong() * it.bounds.height()
            }
        val freshLabel = freshAtPoint?.let {
            ReliabilityLogic.labelOf(it.toRawNode())
        }.orEmpty()
        if (freshLabel != label ||
            freshAtPoint?.isPassword == true ||
            safetyGate.hardBlockReason(
                packageName = freshSnap.packageName,
                targetLabel = freshLabel,
                targetIsPassword =
                    freshAtPoint?.isPassword == true,
                screenText = freshSnap.compactPromptText,
                includePaymentLabel = true
            ) != null
        ) {
            return false
        }
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatchGesture(path, TAP_MS)
    }

    /** Swipe between normalized 0..1000 endpoints. */
    suspend fun swipeGesture(
        x1: Double, y1: Double, x2: Double, y2: Double,
        durationMs: Long
    ): Boolean {
        // Blind swipe never runs inside a payment app.
        if (AgentLogic.isPaymentPackage(
                ShadowAccessibilityService
                    .foregroundPackage.value
            )
        ) {
            return false
        }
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
    fun globalSystemAction(action: String): Boolean =
        globalAction(action)

    /**
     * v1.5.18 PART4 global_action: recents, notification shade
     * open/dismiss (dismiss API 31+), quick settings, lock
     * (API 28+), power dialog, split-screen toggle, home, back.
     * False = unknown action, API too old, or the system
     * refused; the caller hash/foreground-verifies the effect
     * and reports FAILED_NO_EFFECT when nothing changed.
     */
    fun globalAction(action: String): Boolean {
        val parsed = VerifiedContract.parseGlobalAction(action)
            ?: return false
        val minSdk = VerifiedContract.globalActionMinSdk(parsed)
            ?: return false
        if (Build.VERSION.SDK_INT < minSdk) return false
        val global = when (parsed) {
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" ->
                AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "dismiss_notifications" -> {
                // Inline guard so NewApi lint sees the gate.
                if (Build.VERSION.SDK_INT < 31) return false
                AccessibilityService
                    .GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
            }
            "quick_settings" ->
                AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "lock_screen" -> {
                if (Build.VERSION.SDK_INT < 28) return false
                AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            }
            "power_dialog" ->
                AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            "split_screen" ->
                AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            else -> return false
        }
        return service.performGlobalAction(global)
    }

    /** Fresh (target, raw, snapshot) for element_action. */
    private fun resolveFreshElement(
        index: Int?,
        query: String?
    ): Triple<RawNode, List<RawNode>, ScreenSnapshot>? {
        val snapshot = service.captureSnapshot()
        val raw = snapshot.elements.map { it.toRawNode() }
        val cached = AgentLogic.resolveIndexedOrQuery(
            service.indexedCache, raw, index, query
        ) ?: return null
        val fresh = if (index != null && query.isNullOrBlank()) {
            ReliabilityLogic.freshMatch(cached, raw) ?: return null
        } else {
            raw.firstOrNull { it.id == cached.index } ?: RawNode(
                id = cached.index, text = cached.label,
                isClickable = cached.isClickable,
                isEditable = cached.isEditable,
                isPassword = cached.isPassword,
                boundsLeft = cached.boundsLeft,
                boundsTop = cached.boundsTop,
                boundsRight = cached.boundsRight,
                boundsBottom = cached.boundsBottom
            )
        }
        return Triple(fresh, raw, snapshot)
    }

    /**
     * v1.5.18 PART4 element_action on one indexed/queried
     * element: double_tap (gesture x2), set_progress
     * (ACTION_SET_PROGRESS mapped through the node's
     * RangeInfo, verified by re-reading current value),
     * expand / collapse / dismiss / show_on_screen (node
     * actions). Every path is SafetyGate hard-block checked
     * (password/OTP target, banking/UPI/payment foreground)
     * and hash-verified, except set_progress (value readback)
     * and show_on_screen (fully-on-screen bounds readback),
     * whose effect may legitimately leave the tree hash
     * unchanged. Unchanged = NO_EFFECT_SCREEN_UNCHANGED.
     */
    suspend fun elementAction(
        action: String,
        index: Int?,
        query: String?,
        valuePercent: Int? = null
    ): TapResult {
        val parsed = VerifiedContract.parseElementAction(action)
            ?: return TapResult("FAILED", "unknown element action")
        val (target, raw, snapshot) =
            resolveFreshElement(index, query)
                ?: return TapResult(
                    "NOT_FOUND", query ?: "[$index]"
                )
        if (target.isPassword) {
            return TapResult("BLOCKED", "password field")
        }
        if (target.occludedByKeyboard) {
            return TapResult(
                "OCCLUDED_BY_KEYBOARD",
                "Target is behind the keyboard; scroll or " +
                    "close the keyboard first."
            )
        }
        val ancestor = ScreenLogic.clickableAncestor(raw, target)
        val label = ReliabilityLogic.labelOf(target).ifBlank {
            ancestor?.let { ReliabilityLogic.labelOf(it) }.orEmpty()
        }
        val hardBlock = safetyGate.hardBlockReason(
            packageName = snapshot.packageName,
            targetLabel = label,
            targetIsPassword = target.isPassword,
            screenText = snapshot.compactPromptText
        )
        if (hardBlock != null) {
            return TapResult("BLOCKED", hardBlock)
        }
        val beforeHash = hashOf(snapshot)
        cursorOverlayManager.moveTo(target.centerX, target.centerY)
        cursorOverlayManager.showTapIndicator(
            target.centerX, target.centerY
        )
        delay(CURSOR_SETTLE_MS)
        return when (parsed) {
            "double_tap" -> {
                val metrics = service.resources.displayMetrics
                val verdict = ClickTierLogic.gesturePointVerdict(
                    target.centerX, target.centerY,
                    imeBounds = service.imeWindowBounds(),
                    safetyBlocked = false,
                    screenWidthPx = metrics.widthPixels,
                    screenHeightPx = metrics.heightPixels
                )
                if (verdict != "OK") {
                    TapResult(
                        "FAILED",
                        "double-tap gesture skipped: $verdict"
                    )
                } else {
                    val path = Path().apply {
                        moveTo(
                            target.centerX.toFloat(),
                            target.centerY.toFloat()
                        )
                    }
                    val first = dispatchGesture(path, TAP_MS)
                    delay(DOUBLE_TAP_GAP_MS)
                    val second = first &&
                        dispatchGesture(path, TAP_MS)
                    hashResult(
                        second, beforeHash, "DOUBLE_TAP_OK",
                        "double-tap"
                    )
                }
            }
            "set_progress" -> setProgress(target, valuePercent)
            "show_on_screen" -> {
                val performed = performNodeAction(
                    target,
                    AccessibilityNodeInfo.AccessibilityAction
                        .ACTION_SHOW_ON_SCREEN.id
                )
                if (!performed) {
                    TapResult(
                        "FAILED",
                        "ACTION_SHOW_ON_SCREEN refused"
                    )
                } else {
                    waitForUiQuiet(maxMs = 600L, debounceMs = 120L)
                    val metrics = service.resources.displayMetrics
                    val freshSnap = service.captureSnapshot()
                    val freshRaw = freshSnap.elements
                        .map { it.toRawNode() }
                    val moved = freshRaw.firstOrNull {
                        label.isNotBlank() &&
                            ReliabilityLogic.labelOf(it)
                                .equals(label, ignoreCase = true)
                    }
                    val fullyVisible = moved != null &&
                        moved.boundsLeft >= 0 &&
                        moved.boundsTop >= 0 &&
                        moved.boundsRight <= metrics.widthPixels &&
                        moved.boundsBottom <= metrics.heightPixels &&
                        !moved.occludedByKeyboard
                    val changed =
                        hashOf(freshSnap) != beforeHash
                    if (fullyVisible || changed) {
                        TapResult(
                            "SHOW_ON_SCREEN_OK",
                            "element fully on screen",
                            screenChanged = changed
                        )
                    } else {
                        TapResult(
                            ReliabilityLogic.NO_EFFECT,
                            ReliabilityLogic.NO_EFFECT_GUIDANCE,
                            screenChanged = false
                        )
                    }
                }
            }
            else -> {
                val nodeAction = when (parsed) {
                    "expand" -> AccessibilityNodeInfo.ACTION_EXPAND
                    "collapse" ->
                        AccessibilityNodeInfo.ACTION_COLLAPSE
                    else -> AccessibilityNodeInfo.ACTION_DISMISS
                }
                val performed = performNodeAction(
                    target, nodeAction
                )
                hashResult(
                    performed, beforeHash,
                    parsed.uppercase() + "_OK", parsed
                )
            }
        }
    }

    /** ACTION_SET_PROGRESS + RangeInfo current-value readback. */
    private fun setProgress(
        target: RawNode,
        valuePercent: Int?
    ): TapResult {
        val percent = valuePercent
            ?: return TapResult(
                "FAILED", "set_progress needs valuePercent 0..100"
            )
        val node = findLiveNodeFor(target) { true }
            ?: return TapResult("NOT_FOUND", "progress node gone")
        try {
            val range = node.rangeInfo
                ?: return TapResult(
                    "FAILED",
                    "element has no RangeInfo (not a slider/" +
                        "progress control)"
                )
            val span = range.max - range.min
            if (span <= 0f) {
                return TapResult("FAILED", "invalid progress range")
            }
            val wanted = range.min +
                span * percent.coerceIn(0, 100) / 100f
            val args = Bundle().apply {
                putFloat(
                    AccessibilityNodeInfo
                        .ACTION_ARGUMENT_PROGRESS_VALUE,
                    wanted
                )
            }
            val performed = runCatching {
                node.performAction(
                    AccessibilityNodeInfo.AccessibilityAction
                        .ACTION_SET_PROGRESS.id,
                    args
                )
            }.getOrDefault(false)
            if (!performed) {
                return TapResult(
                    "FAILED", "ACTION_SET_PROGRESS refused"
                )
            }
            runCatching { node.refresh() }
            val current = node.rangeInfo?.current
            val tolerance = span * 0.03f + 0.01f
            return if (current != null &&
                kotlin.math.abs(current - wanted) <= tolerance
            ) {
                TapResult(
                    "SET_PROGRESS_OK",
                    "progress verified at " +
                        "${percent.coerceIn(0, 100)}% " +
                        "(value $current of " +
                        "${range.min}..${range.max})",
                    screenChanged = true
                )
            } else {
                TapResult(
                    ReliabilityLogic.NO_EFFECT,
                    "progress did not verify (wanted $wanted, " +
                        "read $current). " +
                        ReliabilityLogic.NO_EFFECT_GUIDANCE,
                    screenChanged = false
                )
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    private fun performNodeAction(
        target: RawNode,
        actionId: Int
    ): Boolean {
        val node = findLiveNodeFor(target) { true } ?: return false
        val performed = runCatching {
            node.performAction(actionId)
        }.getOrDefault(false)
        @Suppress("DEPRECATION")
        runCatching { node.recycle() }
        return performed
    }

    /** Performed + hash-changed = OK status, else NO_EFFECT. */
    private suspend fun hashResult(
        performed: Boolean,
        beforeHash: String,
        okStatus: String,
        what: String
    ): TapResult {
        if (!performed) {
            return TapResult(
                "FAILED", "$what was refused",
                screenChanged = false
            )
        }
        return if (waitHashChange(beforeHash)) {
            TapResult(
                okStatus, "SCREEN_CHANGED via $what",
                screenChanged = true
            )
        } else {
            TapResult(
                ReliabilityLogic.NO_EFFECT,
                ReliabilityLogic.NO_EFFECT_GUIDANCE,
                screenChanged = false
            )
        }
    }

    /**
     * v1.5.18 PART4 gesture tool (normalized 0..1000):
     * double_tap at (x1,y1), drag (x1,y1)->(x2,y2) with a
     * long stroke so lists/icons actually drag, pinch_in /
     * pinch_out as two simultaneous strokes around (x1,y1)
     * (default centre), swipe (x1,y1)->(x2,y2). Blind
     * gestures get the tap_coordinates hard verification:
     * outside the IME window, no password/OTP/payment
     * control under the start point, never inside a
     * banking/UPI/payment app. Hash-verified like tap.
     */
    suspend fun gestureAction(
        action: String,
        x1: Double?, y1: Double?,
        x2: Double?, y2: Double?,
        durationMs: Long = 400L
    ): TapResult {
        val parsed = VerifiedContract.parseGestureAction(action)
            ?: return TapResult("FAILED", "unknown gesture")
        val metrics = service.resources.displayMetrics
        val startXNorm = x1 ?: 500.0
        val startYNorm = y1 ?: 500.0
        val startX = AgentLogic.normToPx(
            startXNorm, metrics.widthPixels
        )
        val startY = AgentLogic.normToPx(
            startYNorm, metrics.heightPixels
        )
        val snapshot = service.captureSnapshot()
        val atPoint = snapshot.elements
            .filter { it.bounds.contains(startX, startY) }
            .minByOrNull {
                it.bounds.width().toLong() * it.bounds.height()
            }
        val label = atPoint?.let {
            ReliabilityLogic.labelOf(it.toRawNode())
        }.orEmpty()
        val hardBlock = safetyGate.hardBlockReason(
            packageName = snapshot.packageName,
            targetLabel = label,
            targetIsPassword = atPoint?.isPassword == true,
            screenText = snapshot.compactPromptText,
            includePaymentLabel = true
        )
        val verdict = ClickTierLogic.gesturePointVerdict(
            startX, startY,
            imeBounds = service.imeWindowBounds(),
            safetyBlocked = hardBlock != null,
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels
        )
        if (verdict != "OK") {
            return TapResult(
                if (hardBlock != null) "BLOCKED" else "FAILED",
                "gesture skipped: $verdict" +
                    (hardBlock?.let { " ($it)" } ?: "")
            )
        }
        val beforeHash = hashOf(snapshot)
        cursorOverlayManager.moveTo(startX, startY)
        cursorOverlayManager.showTapIndicator(startX, startY)
        delay(CURSOR_SETTLE_MS)
        val performed = when (parsed) {
            "double_tap" -> {
                val path = Path().apply {
                    moveTo(startX.toFloat(), startY.toFloat())
                }
                val first = dispatchGesture(path, TAP_MS)
                delay(DOUBLE_TAP_GAP_MS)
                first && dispatchGesture(path, TAP_MS)
            }
            "drag", "swipe" -> {
                if (x2 == null || y2 == null) {
                    return TapResult(
                        "FAILED", "$parsed needs x2 and y2"
                    )
                }
                val endX = AgentLogic.normToPx(
                    x2, metrics.widthPixels
                )
                val endY = AgentLogic.normToPx(
                    y2, metrics.heightPixels
                )
                val path = Path().apply {
                    moveTo(startX.toFloat(), startY.toFloat())
                    // Midpoint keeps the stroke a drag, not a
                    // fling, on lists that track movement.
                    lineTo(
                        (startX + endX) / 2f,
                        (startY + endY) / 2f
                    )
                    lineTo(endX.toFloat(), endY.toFloat())
                }
                val duration = if (parsed == "drag") {
                    durationMs.coerceIn(600L, 3_000L)
                } else {
                    durationMs.coerceIn(80L, 3_000L)
                }
                val done = dispatchGesture(path, duration)
                cursorOverlayManager.moveTo(endX, endY)
                done
            }
            else -> { // pinch_in / pinch_out: two strokes
                val near = metrics.widthPixels * 0.06f
                val far = metrics.widthPixels * 0.20f
                val (from, to) = if (parsed == "pinch_out") {
                    near to far
                } else {
                    far to near
                }
                val left = Path().apply {
                    moveTo(startX - from, startY.toFloat())
                    lineTo(startX - to, startY.toFloat())
                }
                val right = Path().apply {
                    moveTo(startX + from, startY.toFloat())
                    lineTo(startX + to, startY.toFloat())
                }
                dispatchMultiGesture(
                    listOf(left, right),
                    durationMs.coerceIn(200L, 2_000L)
                )
            }
        }
        val okStatus = when (parsed) {
            "double_tap" -> "DOUBLE_TAP_OK"
            "drag" -> "DRAG_OK"
            "swipe" -> "SWIPE_OK"
            else -> "PINCH_OK"
        }
        return hashResult(performed, beforeHash, okStatus, parsed)
    }

    /** Simultaneous multi-stroke gesture (pinch), serialized. */
    private suspend fun dispatchMultiGesture(
        paths: List<Path>,
        durationMs: Long
    ): Boolean = gestureSerializer.run {
        val builder = GestureDescription.Builder()
        paths.forEach { path ->
            builder.addStroke(
                GestureDescription.StrokeDescription(
                    path, 0L, durationMs
                )
            )
        }
        val completion = CompletableDeferred<Boolean>()
        val accepted = service.dispatchGesture(
            builder.build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(
                    gestureDescription: GestureDescription?
                ) {
                    completion.complete(true)
                }

                override fun onCancelled(
                    gestureDescription: GestureDescription?
                ) {
                    completion.complete(false)
                }
            },
            null
        )
        if (!accepted) {
            false
        } else {
            withTimeoutOrNull(durationMs + GESTURE_TIMEOUT_MS) {
                completion.await()
            } ?: false
        }
    }

    /**
     * Live node matching [predicate] whose bounds contain
     * ([x], [y]): the smallest such node by default (the actual
     * control under the point, not a container that merely
     * contains it — v1.5.16; was first DFS match). Pass
     * [smallest] = false for the largest (scroll containers).
     * Caller owns the returned node and must recycle it.
     */
    private fun findLiveNodeAt(
        x: Int,
        y: Int,
        smallest: Boolean = true,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        val candidates = collectLiveNodes { node ->
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            bounds.contains(x, y) && predicate(node)
        }
        return pickByArea(candidates, smallest)
    }

    /**
     * Live node for a snapshot [rawNode] matching [predicate]:
     * exact-bounds match first (the same node the snapshot saw),
     * else the smallest matching node containing its centre.
     * Caller owns the returned node and must recycle it.
     */
    private fun findLiveNodeFor(
        rawNode: RawNode,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        val candidates = collectLiveNodes(predicate)
        val exact = candidates.filter { node ->
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            kotlin.math.abs(bounds.left - rawNode.boundsLeft) <= 2 &&
                kotlin.math.abs(bounds.top - rawNode.boundsTop) <= 2 &&
                kotlin.math.abs(
                    bounds.right - rawNode.boundsRight
                ) <= 2 &&
                kotlin.math.abs(
                    bounds.bottom - rawNode.boundsBottom
                ) <= 2
        }
        if (exact.isNotEmpty()) {
            val chosen = exact.firstOrNull { it.isClickable }
                ?: exact.first()
            candidates.filter { it !== chosen }.forEach { node ->
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
            }
            return chosen
        }
        val containing = candidates.filter { node ->
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            bounds.contains(rawNode.centerX, rawNode.centerY)
        }
        candidates.filter { it !in containing }.forEach { node ->
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
        return pickByArea(containing, smallest = true)
    }

    /** Picks min/max-area node; recycles every other candidate. */
    private fun pickByArea(
        candidates: List<AccessibilityNodeInfo>,
        smallest: Boolean
    ): AccessibilityNodeInfo? {
        if (candidates.isEmpty()) return null
        fun area(node: AccessibilityNodeInfo): Long {
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            return bounds.width().toLong() * bounds.height()
        }
        val chosen = if (smallest) {
            candidates.minByOrNull { area(it) }
        } else {
            candidates.maxByOrNull { area(it) }
        } ?: return null
        candidates.filter { it !== chosen }.forEach { node ->
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
        return chosen
    }

    /**
     * All visible live nodes matching [predicate] across every
     * window (popup/comment dialogs included), capped so a huge
     * tree cannot flood memory. Caller owns every returned node.
     */
    private fun collectLiveNodes(
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        val roots = service.liveRoots()
        try {
            for ((_, root) in roots) {
                collectNode(root, predicate, out, isRoot = true)
            }
        } finally {
            roots.forEach { (_, root) ->
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }
        return out
    }

    private fun collectNode(
        node: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
        out: MutableList<AccessibilityNodeInfo>,
        isRoot: Boolean = false
    ) {
        if (out.size < MAX_COLLECTED_NODES &&
            node.isVisibleToUser && predicate(node)
        ) {
            out += AccessibilityNodeInfo.obtain(node)
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            collectNode(child, predicate, out)
        }
        if (!isRoot) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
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


    // ---- v1.5.20 precision text editing ---------------------------

    /**
     * Live focused/targeted field as a [FocusedTextState] for
     * PrecisionTextEditor. Resolution order: explicit snapshot
     * [index], editable matching [query] hint, focused editable,
     * first editable. Password fields report isPassword=true
     * with empty text (their content is never read out).
     * Null when no editable/selectable node exists.
     */
    fun readFocusedTextState(
        index: Int? = null,
        query: String? = null
    ): FocusedTextState? {
        val node = resolveTextNode(index, query) ?: return null
        try {
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            val showingHint = Build.VERSION.SDK_INT >= 26 &&
                runCatching { node.isShowingHintText }
                    .getOrDefault(false)
            val text = if (node.isPassword || showingHint) {
                ""
            } else {
                node.text?.toString().orEmpty()
            }
            val selectable = runCatching {
                node.actionList.any {
                    it.id == AccessibilityNodeInfo
                        .ACTION_SET_SELECTION
                }
            }.getOrDefault(node.isEditable)
            val label = listOf(
                runCatching {
                    if (Build.VERSION.SDK_INT >= 26) {
                        node.hintText?.toString().orEmpty()
                    } else {
                        ""
                    }
                }.getOrDefault(""),
                node.contentDescription?.toString().orEmpty(),
                node.viewIdResourceName.orEmpty()
            ).firstOrNull { it.isNotBlank() }.orEmpty()
            val pkg = node.packageName?.toString().orEmpty()
            return FocusedTextState.fromRaw(
                fieldKey = pkg + "|" +
                    node.viewIdResourceName.orEmpty() + "|" +
                    bounds.left + "," + bounds.top + "-" +
                    bounds.right + "," + bounds.bottom,
                text = text,
                rawSelectionStart = runCatching {
                    node.textSelectionStart
                }.getOrDefault(-1),
                rawSelectionEnd = runCatching {
                    node.textSelectionEnd
                }.getOrDefault(-1),
                isEditable = node.isEditable,
                isPassword = node.isPassword,
                isFocused = node.isFocused,
                isSelectable = selectable || node.isEditable,
                label = label,
                packageName = pkg
            )
        } finally {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    /** Live node for readFocusedTextState; caller recycles. */
    private fun resolveTextNode(
        index: Int?,
        query: String?
    ): AccessibilityNodeInfo? {
        val snapshot = service.captureSnapshot()
        val raw = snapshot.elements.map { it.toRawNode() }
        if (index != null) {
            val element = snapshot.elementById(index)
                ?: AgentLogic.resolveIndexedOrQuery(
                    service.indexedCache, raw, index, null
                )?.let { snapshot.elementById(it.index) }
            if (element != null) {
                findLiveNodeFor(element.toRawNode()) { true }
                    ?.let { return it }
            }
        }
        if (!query.isNullOrBlank()) {
            ScreenLogic.matchEditable(raw, query)?.let { match ->
                findLiveNodeFor(match) { true }?.let { return it }
            }
            ScreenLogic.matchTapTarget(raw, query)?.let { match ->
                findLiveNodeFor(match) { true }?.let { return it }
            }
        }
        return findLiveNode { it.isEditable && it.isFocused }
            ?: findLiveNode { it.isEditable }
    }

    /**
     * Executes PrecisionAccessibilityPlanner /
     * TextSelectionPlanner steps on freshly resolved nodes.
     * SET_TEXT goes through the verified injectText path
     * (SET_TEXT -> re-read -> paste fallback); CUT/COPY use the
     * native node actions; LONG_CLICK/CLICK steps with an
     * itemId tap that snapshot element. READ_BACK is a no-op
     * here: the caller re-reads and verifies. Returns
     * (allStepsPerformed, detail); stops at the first failure.
     */
    suspend fun applyPrecisionSteps(
        steps: List<AccessibilityStep>,
        index: Int? = null,
        query: String? = null
    ): Pair<Boolean, String> {
        for (step in steps) {
            val performed = when (step.kind) {
                AccessibilityStepKind.READ_BACK -> true
                AccessibilityStepKind.WAIT_FOR_SELECTION_UI -> {
                    waitForUiQuiet(maxMs = 900L, debounceMs = 150L)
                    true
                }
                AccessibilityStepKind.CLICK,
                AccessibilityStepKind.LONG_CLICK -> {
                    val elementId = step.itemId.toIntOrNull()
                    val snapshot = service.captureSnapshot()
                    val element = elementId?.let {
                        snapshot.elementById(it)
                    }
                    if (element == null || element.isPassword) {
                        false
                    } else if (
                        step.kind ==
                        AccessibilityStepKind.LONG_CLICK
                    ) {
                        tap(element, longPress = true)
                    } else {
                        tapElement(
                            element,
                            snapshot.elements.map {
                                it.toRawNode()
                            }
                        )
                    }
                }
                else -> {
                    val node = resolveTextNode(index, query)
                        ?: return false to
                            "field vanished before ${step.kind}"
                    try {
                        if (node.isPassword) {
                            false
                        } else {
                            when (step.kind) {
                                AccessibilityStepKind.FOCUS ->
                                    runCatching {
                                        node.performAction(
                                            AccessibilityNodeInfo
                                                .ACTION_FOCUS
                                        )
                                    }.getOrDefault(false)
                                AccessibilityStepKind.SET_TEXT ->
                                    injectText(node, step.text)
                                AccessibilityStepKind
                                    .SET_SELECTION -> {
                                    val args = Bundle().apply {
                                        putInt(
                                            AccessibilityNodeInfo
                                                .ACTION_ARGUMENT_SELECTION_START_INT,
                                            step.selectionStart
                                        )
                                        putInt(
                                            AccessibilityNodeInfo
                                                .ACTION_ARGUMENT_SELECTION_END_INT,
                                            step.selectionEnd
                                        )
                                    }
                                    runCatching {
                                        node.performAction(
                                            AccessibilityNodeInfo
                                                .ACTION_SET_SELECTION,
                                            args
                                        )
                                    }.getOrDefault(false)
                                }
                                AccessibilityStepKind.CUT ->
                                    runCatching {
                                        node.performAction(
                                            AccessibilityNodeInfo
                                                .ACTION_CUT
                                        )
                                    }.getOrDefault(false)
                                AccessibilityStepKind.COPY ->
                                    runCatching {
                                        node.performAction(
                                            AccessibilityNodeInfo
                                                .ACTION_COPY
                                        )
                                    }.getOrDefault(false)
                                AccessibilityStepKind.PASTE ->
                                    runCatching {
                                        node.performAction(
                                            AccessibilityNodeInfo
                                                .ACTION_PASTE
                                        )
                                    }.getOrDefault(false)
                                else -> false
                            }
                        }
                    } finally {
                        @Suppress("DEPRECATION")
                        runCatching { node.recycle() }
                    }
                }
            }
            if (!performed) {
                return false to "step ${step.kind} refused" +
                    if (step.detail.isNotBlank()) {
                        " (${step.detail})"
                    } else {
                        ""
                    }
            }
        }
        return true to "all ${steps.size} step(s) performed"
    }

    companion object {
        private val TARGETED_ACTIONS = setOf(
            AgentActionType.TAP,
            AgentActionType.LONG_PRESS,
            AgentActionType.TYPE
        )
        private const val TAP_MS = 80L
        private const val DOUBLE_TAP_GAP_MS = 120L
        private const val LONG_PRESS_MS = 600L
        private const val SWIPE_MS = 350L

        /**
         * Explicit WAIT action duration — the action's own
         * semantics, not a settle guess; kept fixed on purpose.
         * Every settle/focus/submit wait in the control path is
         * event-driven ([waitForUiQuiet] / [waitForSettle]).
         */
        private const val WAIT_MS = 1000L

        /**
         * Cursor spring-animation time before the tap lands, so
         * the user sees where Nova is about to tap. Visual, not
         * a screen-settle wait; kept fixed on purpose.
         */
        private const val CURSOR_SETTLE_MS = 280L
        private const val GESTURE_TIMEOUT_MS = 3000L
        private const val SWIPE_FRACTION = 0.6f

        /** Hash-change verification cap after a tap tier. */
        private const val TAP_VERIFY_WAIT_MS = 1_200L

        /** Fallback hash poll tick when no UI event fires. */
        private const val TAP_VERIFY_POLL_MS = 150L

        /** Re-check tick while waiting on UI events. */
        private const val EVENT_TICK_MS = 50L

        /** Cap for collectLiveNodes candidate lists. */
        private const val MAX_COLLECTED_NODES = 64
    }
}
