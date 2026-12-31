package com.shadow.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.shadow.agent.ShadowApplication
import com.shadow.agent.overlay.CursorOverlayManager
import com.shadow.agent.safety.ConfirmationOverlay
import com.shadow.agent.safety.SafetyGate
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shadow's accessibility service: screen snapshots, gesture execution,
 * the micro-pointer overlay, the confirmation card, and the hardware
 * kill switch.
 *
 * A double Volume-Down press is the instant stop: it fires
 * [killSwitchCallback] (the agent orchestrator registers in Phase 6),
 * disconnects the Gemini Live session. All overlay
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

    /**
     * Indexed element map of the last snapshot shown to the model
     * ([1], [2], ...). tap_element/type_text resolve index here.
     */
    val indexedCache = IndexedElementCache()

    /** Volume-Down x2 emergency stop (600 ms window, pure logic). */
    private val volumeDownStop = DoublePressDetector()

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
        // Health checker (v1.5.19): live instance now exists;
        // re-evaluate all three checks against reality.
        AccessibilityHealthChecker.onServiceConnected(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Event-driven settle feed (v1.5.16): window-state and
        // window-content changes are the two event types the
        // service config subscribes to; ActionExecutor debounces
        // on this timestamp instead of sleeping a fixed delay.
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val now = System.currentTimeMillis()
                _lastWindowChangeAtMs.value = now
                _lastUiEventAtMs.value = now
                event.packageName?.toString()?.let { packageName ->
                    _foregroundPackage.value = packageName
                    // Stale-screen guard (v1.5.22): a different
                    // app is now foreground — possibly opened
                    // by the user himself, without Nova — so
                    // the snapshot last shown to the model no
                    // longer exists. Invalidate its indexes at
                    // once; the next screen answer must come
                    // from a fresh capture of THIS package.
                    // Nova's own overlays and the keyboard do
                    // not invalidate (same app underneath).
                    indexedCache.onWindowStateChanged(
                        eventPackage = packageName,
                        ownPackage = this.packageName
                    )
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                _lastUiEventAtMs.value = System.currentTimeMillis()
            }
        }
    }

    override fun onInterrupt() {
        // Lifecycle cleanup (v1.5.19): the system interrupted
        // feedback, so transient overlays come down now instead
        // of lingering over whatever interrupted us. The
        // service stays bound (instance kept); full teardown
        // is onUnbind/onDestroy.
        if (::cursorOverlayManager.isInitialized) {
            cursorOverlayManager.hideStopPill()
            cursorOverlayManager.setThinking(false)
        }
        if (::confirmationOverlay.isInitialized) {
            confirmationOverlay.dismiss()
        }
        AccessibilityHealthChecker.check(this)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        // Emergency stop, preserved: Volume-Down twice within
        // 600 ms (auto-repeat never counts) kills the session.
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.action == KeyEvent.ACTION_DOWN &&
            volumeDownStop.onPress(
                System.currentTimeMillis(), event.repeatCount
            )
        ) {
            triggerKillSwitch()
            return true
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

    /**
     * Live roots across windows: active window + TYPE_APPLICATION /
     * TYPE_SYSTEM windows (popup/comment dialogs). Caller must
     * recycle every returned root. IME roots are excluded here;
     * keyboard bounds come from [keyboardTopPx].
     */
    fun liveRoots(): List<Pair<String, AccessibilityNodeInfo>> {
        val roots = mutableListOf<Pair<String, AccessibilityNodeInfo>>()
        rootInActiveWindow?.let { roots += "APPLICATION" to it }
        runCatching {
            for (window in windows.orEmpty()) {
                val type = when (window.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION ->
                        "APPLICATION"
                    AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
                    else -> null
                } ?: continue
                window.root?.let { roots += type to it }
            }
        }
        return roots
    }

    /**
     * Bounds of the IME (TYPE_INPUT_METHOD) window in screen px,
     * or null when the keyboard is closed (v1.5.16). Gesture taps
     * verify their point is outside this rectangle so a tap can
     * never land on the keyboard instead of the target.
     */
    fun imeWindowBounds(): PxRect? {
        val height = resources.displayMetrics.heightPixels
        return runCatching {
            windows.orEmpty()
                .firstOrNull {
                    it.type ==
                        AccessibilityWindowInfo.TYPE_INPUT_METHOD
                }?.let { window ->
                    val bounds = Rect()
                    window.getBoundsInScreen(bounds)
                    PxRect(
                        bounds.left, bounds.top,
                        bounds.right, bounds.bottom
                    ).takeIf {
                        it.height > 0 && it.top < height
                    }
                }
        }.getOrNull()
    }

    /** Top of the IME window in px, or null when keyboard closed. */
    fun keyboardTopPx(): Int? = imeWindowBounds()?.top

    /**
     * Current screen as a privacy-redacted multi-window snapshot.
     * Never hides the keyboard (no SHOW_MODE_HIDDEN).
     */
    fun captureSnapshot(): ScreenSnapshot {
        val metrics = resources.displayMetrics
        val roots = liveRoots()
        try {
            return uiTreeSerializer.serializeWindows(
                roots = roots,
                keyboardTopPx = keyboardTopPx(),
                screenWidth = metrics.widthPixels,
                screenHeight = metrics.heightPixels
            )
        } finally {
            roots.forEach { (_, root) ->
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }
    }

    /**
     * v1.5.18 PART2 contract evidence: (activePackage,
     * activeWindowTitle, verifiedScreenSnippet) read live from
     * the active window + snapshot labels. Title prefers the
     * window/pane title, snippet is real on-screen label text
     * (secrets redacted, capped). Password/OTP-focused and
     * banking/UPI/payment screens contribute NO text: title
     * falls back to the package and the snippet is the
     * redacted placeholder, so a contract can never leak them.
     */
    fun activeWindowInfo(): Triple<String, String, String> {
        val snap = captureSnapshot()
        val sensitive = AgentLogic.isPaymentPackage(
            snap.packageName
        ) || snap.elements.any { element ->
            element.isFocused && (element.isPassword ||
                (element.isEditable &&
                    ScreenLogic.isSensitiveLabel(
                        element.toRawNode()
                    )))
        }
        if (sensitive) {
            return Triple(
                snap.packageName,
                snap.packageName,
                VerifiedContract.snippetFrom(
                    emptyList(), sensitive = true
                )
            )
        }
        val windowTitles = runCatching {
            windows.orEmpty().mapNotNull { window ->
                runCatching { window.title?.toString() }
                    .getOrNull()
            }
        }.getOrDefault(emptyList())
        val paneTitles = windowTitles +
            snap.elements.map { it.paneTitle }
        val labels = snap.elements.flatMap { element ->
            listOf(
                element.text, element.contentDesc,
                element.aggregatedLabel
            )
        }.map { SafetyGate.redactSensitiveText(it) }
        val title = SafetyGate.redactSensitiveText(
            VerifiedContract.titleFrom(
                paneTitles.map {
                    SafetyGate.redactSensitiveText(it)
                },
                labels,
                snap.packageName
            )
        )
        val snippet = VerifiedContract.snippetFrom(
            labels, sensitive = false
        )
        return Triple(snap.packageName, title, snippet)
    }

    /** Caches a snapshot that was shown to the model by index. */
    fun rememberSnapshot(snapshot: ScreenSnapshot) {
        indexedCache.update(
            snapshot.packageName,
            snapshot.elements.map { it.toRawNode() }
        )
    }

    /**
     * On-demand screen vision (v1.5.0): one screenshot via
     * AccessibilityService.takeScreenshot (API 30+, no
     * MediaProjection popup), downscaled to max 720px height,
     * JPEG quality 60. Null on API 26-29 or capture failure.
     * Callers MUST run the SafetyGate privacy guard first.
     */
    suspend fun takeScreenshotJpeg(): ByteArray? {
        val bitmap = takeScreenshotBitmap() ?: return null
        return try {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 60, out)
            out.toByteArray()
        } catch (error: Exception) {
            null
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Same capture as [takeScreenshotJpeg] but returns the
     * downscaled bitmap itself (v1.5.7 screen OCR). The CALLER
     * owns the bitmap and must recycle it. Callers MUST run the
     * SafetyGate privacy guard first.
     */
    suspend fun takeScreenshotBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        // Defense in depth (v1.5.16): callers already run the
        // SafetyGate vision guard, but the capture itself now
        // also refuses banking/UPI/payment apps and focused
        // password/OTP fields, so no future caller can screenshot
        // them by forgetting the guard.
        val snapshot = runCatching { captureSnapshot() }.getOrNull()
        if (snapshot != null) {
            val focused = snapshot.elements.firstOrNull {
                it.isEditable && it.isFocused
            }
            val blocked = SafetyGate().visionBlockReason(
                packageName = snapshot.packageName,
                focusedIsPassword = focused?.isPassword == true,
                focusedSensitiveLabel = focused != null &&
                    ScreenLogic.isSensitiveLabel(focused.toRawNode())
            )
            if (blocked != null) return null
        }
        val result = withTimeoutOrNull(5_000L) {
            suspendCancellableCoroutine<ScreenshotResult?> { cont ->
                val executor = Executor { runnable ->
                    Handler(Looper.getMainLooper()).post(runnable)
                }
                runCatching {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        executor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(
                                screenshot: ScreenshotResult
                            ) {
                                if (cont.isActive) {
                                    cont.resume(screenshot)
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        } ?: return null
        val buffer = result.hardwareBuffer
        return try {
            val bitmap = Bitmap.wrapHardwareBuffer(
                buffer, result.colorSpace
            ) ?: return null
            val software = bitmap.copy(Bitmap.Config.ARGB_8888, false)
            bitmap.recycle()
            if (software == null) return null
            // Thermal cap (v1.5.11): 720px normally, 480px
            // when the phone is warm (moderate+ thermal tier).
            val maxHeight = runCatching {
                (application as?
                    com.shadow.agent.ShadowApplication)
                    ?.thermalGuard?.policy?.maxVisionPx
            }.getOrNull() ?: MAX_SCREENSHOT_HEIGHT
            val scaled = if (software.height > maxHeight) {
                val ratio = maxHeight.toFloat() /
                    software.height
                Bitmap.createScaledBitmap(
                    software,
                    (software.width * ratio).toInt().coerceAtLeast(1),
                    maxHeight,
                    true
                )
            } else {
                software
            }
            if (scaled !== software) software.recycle()
            scaled
        } catch (error: Exception) {
            null
        } finally {
            runCatching { buffer.close() }
        }
    }

    /**
     * Finds the live editable node at a screen point, for ACTION_SET_TEXT.
     * The caller owns the returned node and must recycle it.
     */
    fun findEditableNodeAt(x: Int, y: Int): AccessibilityNodeInfo? {
        val roots = liveRoots()
        try {
            for ((_, root) in roots) {
                findEditableNode(root, x, y, isRoot = true)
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

    /**
     * Close external overlays now (sleep/standby, v1.5.19):
     * confirmation card, Stop pill, thinking cursor. The
     * service stays bound; this is not a teardown.
     */
    fun closeOverlays() {
        if (::confirmationOverlay.isInitialized) {
            confirmationOverlay.dismiss()
        }
        if (::cursorOverlayManager.isInitialized) {
            cursorOverlayManager.hideStopPill()
            cursorOverlayManager.setThinking(false)
            cursorOverlayManager.removeAll()
        }
    }

    private fun triggerKillSwitch() {
        killSwitchCallback?.invoke()
        val container = (application as ShadowApplication).container
        container.geminiLiveClient.disconnect()
        if (::cursorOverlayManager.isInitialized) {
            cursorOverlayManager.hideStopPill()
            cursorOverlayManager.setThinking(false)
        }
    }

    private fun cleanup() {
        volumeDownStop.reset()
        indexedCache.clear()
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
        // Health checker (v1.5.19): no live instance anymore;
        // Home/Control must stop showing "Active" at once.
        AccessibilityHealthChecker.onServiceDisconnected(this)
    }

    companion object {
        private const val MAX_SCREENSHOT_HEIGHT = 720

        @Volatile
        var instance: ShadowAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _lastWindowChangeAtMs = MutableStateFlow(0L)
        val lastWindowChangeAtMs: StateFlow<Long> =
            _lastWindowChangeAtMs.asStateFlow()

        /**
         * Last TYPE_WINDOW_STATE_CHANGED /
         * TYPE_WINDOW_CONTENT_CHANGED event time (v1.5.16);
         * the event-driven settle wait debounces on this.
         */
        private val _lastUiEventAtMs = MutableStateFlow(0L)
        val lastUiEventAtMs: StateFlow<Long> =
            _lastUiEventAtMs.asStateFlow()

        private val _foregroundPackage = MutableStateFlow("")
        val foregroundPackage: StateFlow<String> = _foregroundPackage.asStateFlow()

        /** Registered by the agent orchestrator in Phase 6. */
        @Volatile
        var killSwitchCallback: (() -> Unit)? = null
    }
}
