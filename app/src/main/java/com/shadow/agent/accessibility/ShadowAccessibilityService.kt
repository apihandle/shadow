package com.shadow.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.shadow.agent.ShadowApplication
import com.shadow.agent.overlay.CursorOverlayManager
import com.shadow.agent.safety.ConfirmationOverlay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shadow's accessibility service: screen snapshots, gesture execution,
 * the micro-pointer overlay, the confirmation card, and the hardware
 * kill switch.
 *
 * A double Volume-Down press is the instant stop: it fires
 * [killSwitchCallback] (the agent orchestrator registers in Phase 6),
 * cancels native generation, and stops voice listening. All overlay
 * windows are removed in both [onUnbind] and [onDestroy].
 */
class ShadowAccessibilityService : AccessibilityService() {

    lateinit var cursorOverlayManager: CursorOverlayManager
        private set
    lateinit var confirmationOverlay: ConfirmationOverlay
        private set
    lateinit var actionExecutor: ActionExecutor
        private set

    private val uiTreeSerializer = UiTreeSerializer()
    private var lastVolumeDownAtMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        val container = (application as ShadowApplication).container
        cursorOverlayManager = CursorOverlayManager(this)
        confirmationOverlay = ConfirmationOverlay(this)
        actionExecutor = ActionExecutor(
            service = this,
            cursorOverlayManager = cursorOverlayManager,
            safetyGate = container.safetyGate,
            confirmationOverlay = confirmationOverlay,
            appLauncherResolver = container.appLauncherResolver
        )
        cursorOverlayManager.onStopRequested = { triggerKillSwitch() }
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            _lastWindowChangeAtMs.value = System.currentTimeMillis()
            event.packageName?.toString()?.let { packageName ->
                _foregroundPackage.value = packageName
            }
        }
    }

    override fun onInterrupt() {
        // The system interrupted feedback; overlays stay until unbind.
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0
        ) {
            val now = System.currentTimeMillis()
            if (now - lastVolumeDownAtMs <= DOUBLE_PRESS_WINDOW_MS) {
                lastVolumeDownAtMs = 0L
                triggerKillSwitch()
                return true
            }
            lastVolumeDownAtMs = now
        }
        return super.onKeyEvent(event)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanup()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    /** Current screen as a privacy-redacted snapshot for the local LLM. */
    fun captureSnapshot(): ScreenSnapshot {
        val metrics = resources.displayMetrics
        return uiTreeSerializer.serialize(
            rootInActiveWindow,
            metrics.widthPixels,
            metrics.heightPixels
        )
    }

    /**
     * Finds the live editable node at a screen point, for ACTION_SET_TEXT.
     * The caller owns the returned node and must recycle it.
     */
    fun findEditableNodeAt(x: Int, y: Int): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return findEditableNode(root, x, y, isRoot = true)
    }

    private fun findEditableNode(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        isRoot: Boolean = false
    ): AccessibilityNodeInfo? {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (node.isEditable && node.isVisibleToUser && bounds.contains(x, y)) {
            return AccessibilityNodeInfo.obtain(node)
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = findEditableNode(child, x, y)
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

    private fun triggerKillSwitch() {
        killSwitchCallback?.invoke()
        val container = (application as ShadowApplication).container
        container.llamaBridge.cancel()
        container.wakeWordDetector.stop()
        if (::cursorOverlayManager.isInitialized) {
            cursorOverlayManager.hideStopPill()
            cursorOverlayManager.setThinking(false)
        }
    }

    private fun cleanup() {
        if (::cursorOverlayManager.isInitialized) {
            cursorOverlayManager.removeAll()
        }
        if (::confirmationOverlay.isInitialized) {
            confirmationOverlay.dismiss()
        }
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
    }

    companion object {
        private const val DOUBLE_PRESS_WINDOW_MS = 600L

        @Volatile
        var instance: ShadowAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _lastWindowChangeAtMs = MutableStateFlow(0L)
        val lastWindowChangeAtMs: StateFlow<Long> =
            _lastWindowChangeAtMs.asStateFlow()

        private val _foregroundPackage = MutableStateFlow("")
        val foregroundPackage: StateFlow<String> = _foregroundPackage.asStateFlow()

        /** Registered by the agent orchestrator in Phase 6. */
        @Volatile
        var killSwitchCallback: (() -> Unit)? = null
    }
}
