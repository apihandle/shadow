package com.shadow.agent.accessibility

/**
 * Pure v1.5.0 agent-control logic (no Android APIs, JVM unit-tested):
 * indexed element resolution, normalized 0..1000 coordinates,
 * screenshot privacy guard, step budget / stuck-loop guard, and
 * native-tool argument validation.
 */

/** One element of the indexed map shown to the model as [index]. */
data class IndexedElement(
    val index: Int,
    val label: String,
    val centerX: Int,
    val centerY: Int,
    val boundsLeft: Int,
    val boundsTop: Int,
    val boundsRight: Int,
    val boundsBottom: Int,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isPassword: Boolean
)

/**
 * Cache of the last snapshot actually shown to the model, keyed by
 * the sequential index (1..60) printed in that snapshot. Bounds are
 * cached; the live node is re-resolved at tap time (holding raw
 * AccessibilityNodeInfo references across snapshots goes stale).
 */
class IndexedElementCache {
    @Volatile
    private var elements: Map<Int, IndexedElement> = emptyMap()

    @Volatile
    var packageName: String = ""
        private set

    /**
     * When the cached snapshot was captured (v1.5.22 stale-
     * screen guard): the cache carries package + timestamp and
     * is rejected when the foreground package differs or the
     * stamp is stale — see [SnapshotFreshness].
     */
    @Volatile
    var capturedAtMs: Long = 0L
        private set

    fun update(
        packageName: String,
        nodes: List<RawNode>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        capturedAtMs = nowMs
        val filtered = ScreenLogic.filterElements(nodes)
        this.packageName = packageName
        elements = filtered.associate { node ->
            node.id to IndexedElement(
                index = node.id,
                label = ReliabilityLogic.labelOf(node),
                centerX = node.centerX,
                centerY = node.centerY,
                boundsLeft = node.boundsLeft,
                boundsTop = node.boundsTop,
                boundsRight = node.boundsRight,
                boundsBottom = node.boundsBottom,
                isClickable = node.isClickable,
                isEditable = node.isEditable,
                isPassword = node.isPassword
            )
        }
    }

    fun resolve(index: Int?): IndexedElement? =
        index?.let { elements[it] }

    fun size(): Int = elements.size

    fun clear() {
        elements = emptyMap()
        packageName = ""
        capturedAtMs = 0L
    }

    /**
     * True only while this cache still describes the screen in
     * front of the user ([foregroundPackage] at [nowMs]).
     * A screen-question turn is never served from cache.
     */
    fun isUsableFor(
        foregroundPackage: String,
        nowMs: Long = System.currentTimeMillis(),
        screenQuestion: Boolean = false
    ): Boolean = SnapshotFreshness.isUsable(
        cachedPackage = packageName,
        capturedAtMs = capturedAtMs,
        foregroundPackage = foregroundPackage,
        nowMs = nowMs,
        screenQuestion = screenQuestion
    )

    /**
     * Window-state change (v1.5.22): a different app came to
     * the foreground — possibly opened by the user himself —
     * so the cached snapshot no longer exists. Clears the
     * cache and returns true when it invalidated something.
     */
    fun onWindowStateChanged(
        eventPackage: String?,
        ownPackage: String
    ): Boolean {
        if (!SnapshotFreshness.windowChangeInvalidates(
                packageName, eventPackage, ownPackage
            )
        ) return false
        clear()
        return true
    }
}

object AgentLogic {

    const val MAX_INDEX = 60
    const val MAX_STEPS_PER_REQUEST = 12

    /**
     * Separate, higher per-request budget for scroll tools
     * (v1.5.2): scrolling to find content must not eat the
     * 12-step action budget. Stuck-loop guard still applies.
     */
    const val MAX_SCROLL_STEPS_PER_REQUEST = 30

    /** Tools charged to the scroll budget, not the step budget. */
    val SCROLL_TOOLS = setOf("scroll", "scroll_and_find")

    fun isScrollTool(toolName: String?): Boolean =
        toolName?.lowercase()?.trim() in SCROLL_TOOLS

    /** Per-request cap for [toolName]: scroll 30, other 12. */
    fun stepCapFor(toolName: String?): Int =
        if (isScrollTool(toolName)) {
            MAX_SCROLL_STEPS_PER_REQUEST
        } else {
            MAX_STEPS_PER_REQUEST
        }

    /** Parses an index arg ("3", "[3]", 3.0 from JSON) or null. */
    fun parseIndex(value: String?): Int? {
        val cleaned = value?.trim()
            ?.removeSurrounding("[", "]")?.trim().orEmpty()
        val parsed = cleaned.toIntOrNull()
            ?: cleaned.toDoubleOrNull()?.toInt()
        return parsed?.takeIf { it in 1..MAX_INDEX }
    }

    /**
     * Resolves a tap/type target: explicit index first (from the
     * cached indexed map), then query matching on the fresh nodes.
     */
    fun resolveIndexedOrQuery(
        cache: IndexedElementCache,
        freshNodes: List<RawNode>,
        index: Int?,
        query: String?,
        freshPackageName: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): IndexedElement? {
        // Stale-screen guard (v1.5.22): when the caller knows
        // the CURRENT foreground package, a cache stamped for a
        // different package (or too old) is rejected outright —
        // its indexes belong to a screen that is gone. The
        // fresh-node index/query fallback below still applies.
        val cacheUsable = freshPackageName == null ||
            cache.isUsableFor(freshPackageName, nowMs)
        if (cacheUsable) {
            cache.resolve(index)?.let { return it }
        }
        if (index != null) {
            // Cache miss (stale snapshot): same index on fresh screen.
            ScreenLogic.filterElements(freshNodes)
                .firstOrNull { it.id == index }
                ?.let { node ->
                    return IndexedElement(
                        index = node.id,
                        label = ReliabilityLogic.labelOf(node),
                        centerX = node.centerX,
                        centerY = node.centerY,
                        boundsLeft = node.boundsLeft,
                        boundsTop = node.boundsTop,
                        boundsRight = node.boundsRight,
                        boundsBottom = node.boundsBottom,
                        isClickable = node.isClickable,
                        isEditable = node.isEditable,
                        isPassword = node.isPassword
                    )
                }
        }
        if (!query.isNullOrBlank()) {
            val match = ScreenLogic.matchTapTarget(freshNodes, query)
                ?: return null
            return IndexedElement(
                index = match.id,
                label = ReliabilityLogic.labelOf(match),
                centerX = match.centerX,
                centerY = match.centerY,
                boundsLeft = match.boundsLeft,
                boundsTop = match.boundsTop,
                boundsRight = match.boundsRight,
                boundsBottom = match.boundsBottom,
                isClickable = match.isClickable,
                isEditable = match.isEditable,
                isPassword = match.isPassword
            )
        }
        return null
    }

    // ---- Normalized 0..1000 coordinates -----------------------------

    /** 0..1000 normalized -> pixels, clamped inside the screen. */
    fun normToPx(norm: Double, sizePx: Int): Int {
        if (sizePx <= 0) return 0
        val clamped = norm.coerceIn(0.0, 1000.0)
        return (clamped / 1000.0 * sizePx).toInt()
            .coerceIn(0, sizePx - 1)
    }

    fun parseNorm(value: String?): Double? =
        value?.trim()?.toDoubleOrNull()?.takeIf { it in 0.0..1000.0 }

    /** Swipe plan from normalized endpoints + real screen size. */
    fun swipeGesturePlan(
        x1: Double, y1: Double, x2: Double, y2: Double,
        durationMs: Long,
        widthPx: Int, heightPx: Int
    ): SwipePlan = SwipePlan(
        startX = normToPx(x1, widthPx).toFloat(),
        startY = normToPx(y1, heightPx).toFloat(),
        endX = normToPx(x2, widthPx).toFloat(),
        endY = normToPx(y2, heightPx).toFloat(),
        durationMs = durationMs.coerceIn(50L, 3_000L)
    )

    // ---- Screenshot privacy guard -----------------------------------

    private val PAYMENT_PACKAGE_MARKERS = listOf(
        "paytm", "phonepe", "bhim", "mobikwik", "freecharge",
        "razorpay", "nbu.paisa", "googlepay", "amazonpay",
        "cred.club", "upi", "bank", "wallet"
    )

    fun isPaymentPackage(packageName: String): Boolean {
        val pkg = packageName.lowercase()
        return PAYMENT_PACKAGE_MARKERS.any { pkg.contains(it) }
    }

    /**
     * True when see_screen must be blocked: banking/UPI/payment app
     * in foreground, or a password/OTP/PIN field is focused/visible
     * as the focused editable.
     */
    fun screenshotBlocked(
        packageName: String,
        nodes: List<RawNode>
    ): Boolean {
        if (isPaymentPackage(packageName)) return true
        return nodes.any { node ->
            node.isFocused && (node.isPassword ||
                (node.isEditable &&
                    ScreenLogic.isSensitiveLabel(node)))
        }
    }

    const val SCREENSHOT_BLOCKED_MESSAGE =
        "Blocked by SafetyGate for privacy"

    // ---- Native tool validation -------------------------------------

    val SYSTEM_ACTIONS = setOf(
        "flashlight_on", "flashlight_off",
        "volume_up", "volume_down", "mute",
        "notifications", "quick_settings", "recents", "lock_screen"
    )

    fun parseSystemAction(value: String?): String? =
        value?.lowercase()?.trim()
            ?.replace(' ', '_')?.replace('-', '_')
            ?.takeIf { it in SYSTEM_ACTIONS }

    /** Only verified http/https URLs may be opened. */
    fun validHttpUrl(value: String?): String? {
        val url = value?.trim().orEmpty()
        val lower = url.lowercase()
        if (!lower.startsWith("https://") &&
            !lower.startsWith("http://")
        ) return null
        val host = url.substringAfter("://")
            .substringBefore('/').substringBefore('?')
        return if (host.contains('.') && !host.contains(' ')) {
            url
        } else {
            null
        }
    }

    fun validAlarm(hour: String?, minute: String?): Pair<Int, Int>? {
        val h = hour?.trim()?.toDoubleOrNull()?.toInt() ?: return null
        val m = minute?.trim()?.toDoubleOrNull()?.toInt() ?: return null
        return if (h in 0..23 && m in 0..59) h to m else null
    }

    fun validTimerSeconds(value: String?): Int? =
        value?.trim()?.toDoubleOrNull()?.toInt()
            ?.takeIf { it in 1..86_400 }
}

/**
 * Per-request autonomous step budget: at most [maxSteps] tool steps,
 * then the model must stop and report/ask instead of looping.
 * A long idle gap starts a fresh request window.
 */
class StepBudget(
    private val maxSteps: Int = AgentLogic.MAX_STEPS_PER_REQUEST,
    private val resetGapMs: Long = 30_000L,
    private val maxScrollSteps: Int =
        AgentLogic.MAX_SCROLL_STEPS_PER_REQUEST
) {
    private var steps = 0
    private var scrollSteps = 0
    private var lastStepAtMs = 0L

    private fun maybeResetWindow(nowMs: Long) {
        if (lastStepAtMs != 0L &&
            nowMs - lastStepAtMs > resetGapMs
        ) {
            steps = 0
            scrollSteps = 0
        }
        lastStepAtMs = nowMs
    }

    /**
     * Records [cost] steps against the scroll budget when
     * [isScroll] (cap [maxScrollSteps], default 30) or the
     * action budget otherwise (cap [maxSteps], default 12).
     * The budgets are independent: scrolls never consume action
     * steps and vice versa. A batched scroll should pass
     * cost = times so one call cannot bypass the scroll cap.
     * False (nothing recorded) when the budget cannot cover it.
     */
    @Synchronized
    fun tryStep(
        nowMs: Long,
        isScroll: Boolean = false,
        cost: Int = 1
    ): Boolean {
        maybeResetWindow(nowMs)
        val charge = cost.coerceAtLeast(1)
        return if (isScroll) {
            if (scrollSteps + charge > maxScrollSteps) {
                false
            } else {
                scrollSteps += charge
                true
            }
        } else {
            if (steps + charge > maxSteps) {
                false
            } else {
                steps += charge
                true
            }
        }
    }

    /** [tryStep] routed by tool name (scroll tools -> scroll cap). */
    @Synchronized
    fun tryStepFor(
        toolName: String?,
        nowMs: Long,
        cost: Int = 1
    ): Boolean = tryStep(
        nowMs,
        isScroll = AgentLogic.isScrollTool(toolName),
        cost = cost
    )

    @Synchronized
    fun stepsUsed(): Int = steps

    @Synchronized
    fun stepsUsed(isScroll: Boolean): Int =
        if (isScroll) scrollSteps else steps

    @Synchronized
    fun scrollStepsUsed(): Int = scrollSteps

    /** Remaining budget, e.g. to clamp a batched scroll `times`. */
    @Synchronized
    fun remaining(isScroll: Boolean): Int = if (isScroll) {
        (maxScrollSteps - scrollSteps).coerceAtLeast(0)
    } else {
        (maxSteps - steps).coerceAtLeast(0)
    }

    @Synchronized
    fun reset() {
        steps = 0
        scrollSteps = 0
        lastStepAtMs = 0L
    }
}

/**
 * Stuck-loop detector: two consecutive actions that leave the screen
 * hash identical mean the strategy is not working.
 */
class StuckLoopDetector {
    private var lastHash: String? = null
    private var identicalStreak = 0

    /** Feed the post-action hash; true when stuck (2 identical). */
    @Synchronized
    fun record(hash: String): Boolean {
        identicalStreak = if (hash == lastHash) {
            identicalStreak + 1
        } else {
            1
        }
        lastHash = hash
        return identicalStreak >= 2
    }

    @Synchronized
    fun reset() {
        lastHash = null
        identicalStreak = 0
    }

    companion object {
        const val STUCK_HINT =
            " | STUCK: the screen did not change after repeated " +
                "actions. Try a different strategy: scroll, " +
                "see_screen to look visually, or tap_coordinates " +
                "on the exact spot. Do not repeat the same tap."
    }
}
