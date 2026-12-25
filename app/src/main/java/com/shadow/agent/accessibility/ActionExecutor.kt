package com.shadow.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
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
        private const val GESTURE_TIMEOUT_MS = 3000L
        private const val SWIPE_FRACTION = 0.6f
    }
}
