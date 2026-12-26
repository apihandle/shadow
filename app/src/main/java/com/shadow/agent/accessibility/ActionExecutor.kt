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

    private suspend fun dispatchGesture(path: Path, durationMs: Long): Boolean {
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

    /** Tap by label/id: clickable ancestor ACTION_CLICK, else gesture. */
    suspend fun tapByQuery(query: String): Boolean {
        val snapshot = service.captureSnapshot()
        val raw = snapshot.elements.map { it.toRawNode() }
        val match = ScreenLogic.matchTapTarget(raw, query) ?: return false
        val element = snapshot.elementById(match.id) ?: return false
        return tapElement(element, raw)
    }

    /** Tap a snapshot element reliably (parent click -> gesture). */
    suspend fun tapElement(element: UiElement, raw: List<RawNode>): Boolean {
        cursorOverlayManager.moveTo(element.centerX, element.centerY)
        cursorOverlayManager.showPulse(element.centerX, element.centerY)
        delay(CURSOR_SETTLE_MS)
        cursorOverlayManager.triggerRipple()
        val ancestor = ScreenLogic.clickableAncestor(
            raw, element.toRawNode()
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
            moveTo(element.centerX.toFloat(), element.centerY.toFloat())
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
        index: Int? = null
    ): Boolean {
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
        } ?: return false
        if (editable.isPassword) return false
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
        } ?: return false
        var typed = false
        try {
            if (node.isPassword) return false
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
        if (!typed) return false
        if (submit) {
            delay(SUBMIT_WAIT_MS)
            return pressEnter(text)
        }
        return true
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
        val snapshot = service.captureSnapshot()
        val raw = snapshot.elements.map { it.toRawNode() }
        val target = ScreenLogic.matchSubmitTarget(raw, typedText)
            ?: return false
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
     */
    suspend fun scrollReliable(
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
                        val element = snapshot.elementById(match.id)
                        if (element != null) {
                            tapped = tapElement(element, raw)
                        }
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
     * Tap the exact indexed element from the last shown snapshot:
     * ACTION_CLICK on it or nearest clickable parent, else gesture
     * at the exact bounds center. Long-press variant included.
     */
    suspend fun tapIndexed(
        index: Int?,
        query: String?,
        longPress: Boolean = false
    ): Boolean {
        val snapshot = service.captureSnapshot()
        val raw = snapshot.elements.map { it.toRawNode() }
        val target = AgentLogic.resolveIndexedOrQuery(
            service.indexedCache, raw, index, query
        ) ?: return false
        if (target.isPassword) return false
        cursorOverlayManager.moveTo(target.centerX, target.centerY)
        cursorOverlayManager.showPulse(target.centerX, target.centerY)
        delay(CURSOR_SETTLE_MS)
        cursorOverlayManager.triggerRipple()
        if (!longPress) {
            val rawMatch = raw.firstOrNull { it.id == target.index }
            val ancestor = rawMatch?.let {
                ScreenLogic.clickableAncestor(raw, it)
            }
            val clickX = ancestor?.centerX ?: target.centerX
            val clickY = ancestor?.centerY ?: target.centerY
            val node = findLiveNodeAt(clickX, clickY) { it.isClickable }
            if (node != null) {
                val clicked = runCatching {
                    node.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK
                    )
                }.getOrDefault(false)
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
                if (clicked) return true
            }
        } else {
            val node = findLiveNodeAt(
                target.centerX, target.centerY
            ) { it.isLongClickable }
            if (node != null) {
                val pressed = runCatching {
                    node.performAction(
                        AccessibilityNodeInfo.ACTION_LONG_CLICK
                    )
                }.getOrDefault(false)
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
                if (pressed) return true
            }
        }
        val path = Path().apply {
            moveTo(target.centerX.toFloat(), target.centerY.toFloat())
        }
        return dispatchGesture(
            path, if (longPress) LONG_PRESS_MS else TAP_MS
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
        val root = service.rootInActiveWindow ?: return null
        return searchNode(root, predicate, isRoot = true)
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
    }
}
