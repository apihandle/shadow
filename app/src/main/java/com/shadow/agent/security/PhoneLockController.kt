package com.shadow.agent.security

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.shadow.agent.accessibility.ShadowAccessibilityService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Voice phone lock/unlock execution (v1.5.19), local only.
 *
 * Lock: GLOBAL_ACTION_LOCK_SCREEN (API 28+) via the
 * accessibility service, verified with
 * [KeyguardManager.isKeyguardLocked].
 *
 * Unlock: wake the screen, swipe up to reveal the credential
 * prompt, then enter the LOCALLY stored credential — pattern
 * as one multi-point stroke through the dot centres, PIN as
 * taps on the keypad nodes the lock screen exposes — and
 * verify with KeyguardManager. The credential is read from
 * [LockCredentialStore] inside this class and goes straight
 * into the gesture; it is never logged, never returned, and
 * never reaches the LLM/Brain/backend (the unlock tool takes
 * no arguments at all).
 *
 * Honest limits (Zero-Harm): many OEMs block accessibility
 * gestures/nodes on the secure keyguard, and a wrong entry
 * counts toward the OS lockout. So: ONE attempt per command,
 * [UnlockAttemptLimiter] cooldown/cap, and a still-locked
 * phone reports BLOCKED_BY_OS_SECURITY instead of retrying
 * or claiming success.
 */
class PhoneLockController(
    private val context: Context,
    val store: LockCredentialStore = LockCredentialStore(context)
) {

    private val keyguard: KeyguardManager?
        get() = context.getSystemService(KeyguardManager::class.java)

    fun isLocked(): Boolean =
        keyguard?.isKeyguardLocked == true

    fun isDeviceSecure(): Boolean =
        keyguard?.isDeviceSecure == true

    /** Lock now and verify. API 26-27 has no global lock action. */
    suspend fun lock(): LockResult {
        if (isLocked()) {
            return LockResult(
                LockStatus.ALREADY_LOCKED,
                "Phone pehle se locked hai."
            )
        }
        if (Build.VERSION.SDK_INT < 28) {
            return LockResult(
                LockStatus.UNSUPPORTED_API,
                "Is Android version (API ${Build.VERSION.SDK_INT}) " +
                    "par voice lock supported nahi hai " +
                    "(Android 9+ chahiye). Power button se lock karo."
            )
        }
        val service = ShadowAccessibilityService.instance
            ?: return accessibilityOff()
        val performed = runCatching {
            service.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            )
        }.getOrDefault(false)
        if (!performed) {
            return LockResult(
                LockStatus.BLOCKED_BY_OS_SECURITY,
                "Phone ne lock action refuse kar diya " +
                    "(BLOCKED_BY_OS_SECURITY)."
            )
        }
        // Screen-off + keyguard engage takes a beat.
        repeat(6) {
            delay(250L)
            if (isLocked()) {
                return LockResult(
                    LockStatus.LOCKED_VERIFIED,
                    "Phone lock kar diya."
                )
            }
        }
        return LockResult(
            LockStatus.FAILED_NO_EFFECT,
            "Lock action chala par phone locked verify nahi hua."
        )
    }

    /**
     * One local unlock attempt; see class doc for the rules.
     *
     * Owner gate (v1.5.22, CRITICAL): [ownerGate] is a real
     * biometric / device-credential prompt. It runs BEFORE
     * the stored credential is even read, let alone entered:
     * a spoken phrase alone (anyone within earshot, a
     * recording, the model itself) can never unlock the
     * phone. There is deliberately no default value, so no
     * caller can forget the gate.
     */
    suspend fun unlock(
        ownerGate: suspend () -> Boolean
    ): LockResult {
        if (!isLocked()) {
            return LockResult(
                LockStatus.ALREADY_UNLOCKED,
                "Phone pehle se unlocked hai."
            )
        }
        val ownerVerified = runCatching { ownerGate() }
            .getOrDefault(false)
        if (!ownerVerified) {
            return LockResult(
                LockStatus.OWNER_AUTH_REQUIRED,
                "Unlock ke liye pehle fingerprint/face ya " +
                    "device PIN se owner confirm karo — sirf " +
                    "bolne se phone unlock nahi hoga."
            )
        }
        if (!isLocked()) return unlockVerified()
        val service = ShadowAccessibilityService.instance
            ?: return accessibilityOff()
        val credential = store.readCredential()
            ?: return LockResult(
                LockStatus.NO_CREDENTIAL,
                "Unlock ke liye pehle Settings me apna PIN ya " +
                    "pattern save karo (wo sirf phone me encrypted " +
                    "rehta hai), phir \"phone unlock karo\" bolo."
            )
        val now = System.currentTimeMillis()
        when (
            val decision = UnlockAttemptLimiter.decision(
                store.attemptState(), now
            )
        ) {
            is UnlockAttemptLimiter.Decision.Wait ->
                return LockResult(
                    LockStatus.RATE_LIMITED,
                    decision.reason + " (" +
                        (decision.waitMs / 1000L).coerceAtLeast(1) +
                        " second baad try karo)."
                )
            UnlockAttemptLimiter.Decision.Allowed -> Unit
        }
        store.saveAttemptState(
            UnlockAttemptLimiter.recordAttempt(
                store.attemptState(), now
            )
        )

        wakeScreen()
        delay(WAKE_SETTLE_MS)
        if (!isLocked()) return unlockVerified()

        // Reveal the PIN/pattern prompt.
        val metrics = service.resources.displayMetrics
        val (from, to) = LockGeometry.swipeUpPoints(
            metrics.widthPixels, metrics.heightPixels
        )
        dispatchPath(
            service,
            Path().apply {
                moveTo(from.first, from.second)
                lineTo(to.first, to.second)
            },
            SWIPE_UP_MS
        )
        delay(PROMPT_SETTLE_MS)
        if (!isLocked()) return unlockVerified()

        val entered = when (credential.first) {
            LockCredentialType.PATTERN -> enterPattern(
                service, credential.second,
                metrics.widthPixels, metrics.heightPixels
            )
            LockCredentialType.PIN -> enterPin(
                service, credential.second
            )
        }
        if (!entered) {
            recordFailure()
            return LockResult(
                LockStatus.BLOCKED_BY_OS_SECURITY,
                "Lock screen par credential enter nahi ho paya — " +
                    "phone ka security system accessibility ko " +
                    "rok raha hai (BLOCKED_BY_OS_SECURITY). " +
                    "Phone khud unlock karo."
            )
        }
        repeat(6) {
            delay(300L)
            if (!isLocked()) return unlockVerified()
        }
        recordFailure()
        Log.i(TAG, "unlock attempt finished: still locked")
        return LockResult(
            LockStatus.BLOCKED_BY_OS_SECURITY,
            "Unlock try kiya par phone locked raha — credential " +
                "galat ho sakta hai ya phone ka security system " +
                "rok raha hai (BLOCKED_BY_OS_SECURITY). " +
                "Dobara try nahi karungi taaki phone lockout na " +
                "ho; phone khud unlock karo aur Settings me " +
                "credential check karo."
        )
    }

    private fun unlockVerified(): LockResult {
        store.saveAttemptState(
            UnlockAttemptLimiter.recordSuccess(
                store.attemptState(), System.currentTimeMillis()
            )
        )
        return LockResult(
            LockStatus.UNLOCKED_VERIFIED,
            "Phone unlock kar diya."
        )
    }

    private fun recordFailure() {
        store.saveAttemptState(
            UnlockAttemptLimiter.recordFailure(
                store.attemptState(), System.currentTimeMillis()
            )
        )
    }

    private fun accessibilityOff(): LockResult = LockResult(
        LockStatus.ACCESSIBILITY_OFF,
        "Nova Accessibility off hai, isliye lock/unlock nahi " +
            "chal sakta. Settings se Accessibility on karo."
    )

    /**
     * Wake the display so the keyguard prompt can appear.
     * Short wake lock with ACQUIRE_CAUSES_WAKEUP; released
     * immediately after the settle delay by timeout.
     */
    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        val power = context.getSystemService(PowerManager::class.java)
            ?: return
        if (power.isInteractive) return
        runCatching {
            val lock = power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                WAKE_TAG
            )
            lock.acquire(WAKE_HOLD_MS)
        }.onFailure {
            Log.w(TAG, "wakeScreen failed: ${it.javaClass.simpleName}")
        }
    }

    /**
     * Pattern entry: one continuous multi-point stroke through
     * the dot centres (pattern view bounds when the OEM
     * exposes them, geometry fallback otherwise).
     */
    private suspend fun enterPattern(
        service: ShadowAccessibilityService,
        encoded: String,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val points = LockCredentialLogic.decodePattern(encoded)
            ?: return false
        val centers = patternViewCenters(service)
            ?: LockGeometry.defaultPatternCenters(
                screenWidth, screenHeight
            )
        val path = Path()
        points.forEachIndexed { index, dot ->
            val (x, y) = centers[dot]
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        val duration = (points.size * PATTERN_MS_PER_DOT)
            .coerceIn(350L, 1_500L)
        return dispatchPath(service, path, duration)
    }

    /** Pattern view bounds from the node tree, when exposed. */
    private fun patternViewCenters(
        service: ShadowAccessibilityService
    ): List<Pair<Float, Float>>? {
        val roots = service.liveRoots()
        try {
            for ((_, root) in roots) {
                findPatternView(root)?.let { bounds ->
                    return LockGeometry.patternCentersInBounds(
                        bounds.left.toFloat(), bounds.top.toFloat(),
                        bounds.right.toFloat(), bounds.bottom.toFloat()
                    )
                }
            }
            return null
        } finally {
            roots.forEach { (_, root) ->
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }
    }

    private fun findPatternView(
        node: AccessibilityNodeInfo
    ): Rect? {
        val className = node.className?.toString().orEmpty()
        if (className.contains("LockPattern", ignoreCase = true) ||
            className.contains("PatternView", ignoreCase = true)
        ) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (bounds.width() > 0 && bounds.height() > 0) {
                return bounds
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findPatternView(child)
            @Suppress("DEPRECATION")
            runCatching { child.recycle() }
            if (found != null) return found
        }
        return null
    }

    /**
     * PIN entry: tap the keypad digit nodes the lock screen
     * exposes, in order, then an OK/Enter node when present
     * (many OEMs auto-submit). All digits must be found BEFORE
     * the first tap, so a partial PIN is never entered.
     * Digit values are never logged.
     */
    private suspend fun enterPin(
        service: ShadowAccessibilityService,
        pin: String
    ): Boolean {
        val keypad = collectKeypad(service)
        val centers = pin.map { digit ->
            keypad[digit.toString()] ?: return false
        }
        for ((x, y) in centers) {
            if (!tapAt(service, x, y)) return false
            delay(PIN_TAP_GAP_MS)
        }
        // Optional confirm key; absence is normal (auto-submit).
        val enter = collectKeypad(service)[ENTER_KEY]
        if (enter != null && isLocked()) {
            tapAt(service, enter.first, enter.second)
        }
        return true
    }

    /**
     * Digit/enter node centres from every live window root.
     * A node counts when its text or content description is
     * exactly the digit (or digit + label, e.g. "1" / "1,").
     */
    private fun collectKeypad(
        service: ShadowAccessibilityService
    ): Map<String, Pair<Float, Float>> {
        val found = mutableMapOf<String, Pair<Float, Float>>()
        val roots = service.liveRoots()
        try {
            for ((_, root) in roots) {
                collectKeypadNode(root, found)
            }
        } finally {
            roots.forEach { (_, root) ->
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }
        return found
    }

    private fun collectKeypadNode(
        node: AccessibilityNodeInfo,
        found: MutableMap<String, Pair<Float, Float>>
    ) {
        val labels = listOfNotNull(
            node.text?.toString(), node.contentDescription?.toString()
        ).map { it.trim() }
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (node.isVisibleToUser && bounds.width() > 0 &&
            bounds.height() > 0
        ) {
            val center = bounds.exactCenterX() to bounds.exactCenterY()
            for (label in labels) {
                val digit = label.takeIf {
                    it.length == 1 && it[0].isDigit()
                } ?: label.takeIf {
                    it.length >= 2 && it[0].isDigit() &&
                        !it[1].isLetterOrDigit()
                }?.substring(0, 1)
                if (digit != null && digit !in found) {
                    found[digit] = center
                }
                if (label.lowercase() in ENTER_LABELS &&
                    ENTER_KEY !in found
                ) {
                    found[ENTER_KEY] = center
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectKeypadNode(child, found)
            @Suppress("DEPRECATION")
            runCatching { child.recycle() }
        }
    }

    private suspend fun tapAt(
        service: ShadowAccessibilityService,
        x: Float,
        y: Float
    ): Boolean = dispatchPath(
        service,
        Path().apply { moveTo(x, y); lineTo(x, y) },
        TAP_MS
    )

    /** Dispatch one stroke and await completion (bounded). */
    private suspend fun dispatchPath(
        service: ShadowAccessibilityService,
        path: Path,
        durationMs: Long
    ): Boolean {
        val done = CompletableDeferred<Boolean>()
        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(
                    path, 0L, durationMs
                )
            )
            .build()
        val accepted = runCatching {
            service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(
                        gestureDescription: GestureDescription?
                    ) {
                        if (!done.isCompleted) done.complete(true)
                    }

                    override fun onCancelled(
                        gestureDescription: GestureDescription?
                    ) {
                        if (!done.isCompleted) done.complete(false)
                    }
                },
                null
            )
        }.getOrDefault(false)
        if (!accepted) return false
        return withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
            done.await()
        } ?: false
    }

    companion object {
        private const val TAG = "NovaPhoneLock"
        private const val WAKE_TAG = "nova:unlock-wake"
        private const val WAKE_HOLD_MS = 3_000L
        private const val WAKE_SETTLE_MS = 600L
        private const val SWIPE_UP_MS = 350L
        private const val PROMPT_SETTLE_MS = 700L
        private const val PATTERN_MS_PER_DOT = 140L
        private const val PIN_TAP_GAP_MS = 220L
        private const val TAP_MS = 80L
        private const val GESTURE_TIMEOUT_MS = 3_000L
        private const val ENTER_KEY = "enter"
        private val ENTER_LABELS = setOf(
            "ok", "enter", "done", "confirm", "✓", "✔"
        )
    }
}
