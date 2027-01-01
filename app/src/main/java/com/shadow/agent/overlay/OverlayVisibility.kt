package com.shadow.agent.overlay

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure external-overlay-sheet decision (v1.5.18).
 *
 * The confirmation sheet (and any external overlay sheet) is
 * shown only when MainActivity is NOT in the foreground —
 * inside the app the in-app UI owns the interaction, and an
 * external sheet over Nova herself caused stacking/loops —
 * and only when no sheet is already visible (single instance,
 * never stacked). Pure and unit-tested.
 */
object OverlaySheetLogic {
    enum class Decision {
        SHOW,
        BLOCKED_MAIN_FOREGROUND,
        BLOCKED_ALREADY_VISIBLE
    }

    fun decide(
        mainActivityForeground: Boolean,
        sheetAlreadyVisible: Boolean
    ): Decision = when {
        mainActivityForeground ->
            Decision.BLOCKED_MAIN_FOREGROUND
        sheetAlreadyVisible ->
            Decision.BLOCKED_ALREADY_VISIBLE
        else -> Decision.SHOW
    }
}

/**
 * Pure MainActivity-foreground decision (v1.5.26).
 *
 * "Foreground" for the external-overlay hard guard is
 * resumed OR started (visible), not resumed alone: Android
 * pauses MainActivity BEFORE creating a translucent overlay
 * activity over it, so a resumed-only flag reads false in
 * NovaAssistActivity.onCreate exactly when the dark Mini Orb
 * sheet is about to cover Nova herself. A started-but-paused
 * MainActivity is still on screen (translucent sheet, system
 * dialog, split-screen); only onStop (backgrounded, covered
 * by an opaque activity, screen off) clears it.
 */
object MainForegroundLogic {
    fun isForeground(
        mainResumed: Boolean,
        mainStarted: Boolean
    ): Boolean = mainResumed || mainStarted

    /** External dark overlay may show only when not blocked. */
    fun overlayHardBlocked(
        mainResumed: Boolean,
        mainStarted: Boolean
    ): Boolean = isForeground(mainResumed, mainStarted)
}

/**
 * Process-wide overlay visibility + MainActivity foreground
 * registry (v1.5.18, token leases v1.5.24).
 *
 * - [mainActivityForeground] is the combined resumed-OR-
 *   started state ([MainForegroundLogic], v1.5.26), fed by
 *   MainActivity onResume/onPause + onStart/onStop as
 *   balanced counters, and gates every external overlay
 *   (confirmation sheet, Mini Orb dark sheet, wake dispatch).
 * - [visible] is true while any external overlay window
 *   (confirmation sheet, cursor, Stop pill, Mini Orb) is on
 *   screen; the wake-word service hard-pauses listening
 *   while it is.
 * - [acquire]/[release] are the single-instance lock: each
 *   token can be held once, so overlays can never stack or
 *   re-show in a loop. Transient tap pulses are deliberately
 *   not registered (250-450 ms; pausing wake for them would
 *   churn the mic on every agent tap).
 *
 * Token leases (v1.5.24): every acquire carries an expiry
 * ([ttlFor]). A leaked token — owner died, dismiss raced, a
 * release was skipped — used to keep [visible] true and
 * pause wake FOREVER, because the service only mirrored
 * [visible] and never re-checked the real held set. Now:
 * [isAnyHeld]/[isHeld] reap expired leases against the real
 * held map (the service must call these, not mirror
 * [visible]), and a daemon timer reaps at the earliest
 * expiry so [visible] falls — resuming wake — even when no
 * other refresh trigger fires. Owners that legitimately
 * stay up (Mini Orb, cursor during a long agent run)
 * [renew] their lease; expiry only ever reaps a token
 * nobody renewed.
 */
object OverlayVisibility {
    const val TOKEN_CONFIRMATION = "confirmation_sheet"
    const val TOKEN_CURSOR = "cursor"
    const val TOKEN_STOP_PILL = "stop_pill"
    const val TOKEN_MINI_ORB = "mini_orb"

    /**
     * Lease per token. Confirmation auto-cancels at 60 s, so
     * 75 s only ever reaps a leak. Cursor/Stop pill span an
     * agent run and renew on activity; 10 min unrenewed is
     * a leak, not a run. Mini Orb renews on a heartbeat
     * while resumed; 2 min unrenewed means it is gone.
     */
    fun ttlFor(token: String): Long = when (token) {
        TOKEN_CONFIRMATION -> 75_000L
        TOKEN_MINI_ORB -> 120_000L
        else -> 600_000L
    }

    private val _mainActivityForeground =
        MutableStateFlow(false)
    val mainActivityForeground: StateFlow<Boolean> =
        _mainActivityForeground.asStateFlow()

    // Balanced lifecycle counters (v1.5.26): a recreate or a
    // second MainActivity instance can never clear the flag
    // for the instance still on screen, and an unbalanced
    // pause/stop clamps at zero instead of going negative.
    private var mainResumedCount = 0
    private var mainStartedCount = 0

    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    /** token -> lease expiry (epoch ms). The REAL held set. */
    private val heldUntilMs = mutableMapOf<String, Long>()

    private val reaper by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "overlay-token-reaper").apply {
                isDaemon = true
            }
        }
    }
    private var reapFuture: ScheduledFuture<*>? = null

    /**
     * MainActivity onResume (true) / onPause (false). Pausing
     * alone does NOT clear foreground while MainActivity is
     * still started/visible — that is the translucent-overlay
     * launch ordering the hard guard exists for (v1.5.26).
     */
    @Synchronized
    fun setMainActivityForeground(foreground: Boolean) {
        mainResumedCount = if (foreground) {
            mainResumedCount + 1
        } else {
            (mainResumedCount - 1).coerceAtLeast(0)
        }
        publishMainForegroundLocked()
    }

    /** MainActivity onStart (true) / onStop (false). */
    @Synchronized
    fun setMainActivityStarted(started: Boolean) {
        mainStartedCount = if (started) {
            mainStartedCount + 1
        } else {
            (mainStartedCount - 1).coerceAtLeast(0)
        }
        publishMainForegroundLocked()
    }

    /** Caller holds the monitor. */
    private fun publishMainForegroundLocked() {
        _mainActivityForeground.value =
            MainForegroundLogic.isForeground(
                mainResumed = mainResumedCount > 0,
                mainStarted = mainStartedCount > 0
            )
    }

    /**
     * Synchronous hard-guard read for overlay launchers
     * (wake dispatch, NovaAssistActivity): true while
     * MainActivity is resumed OR started/visible, so the
     * external dark overlay is never shown over Nova.
     */
    @Synchronized
    fun isMainActivityForeground(): Boolean =
        MainForegroundLogic.isForeground(
            mainResumed = mainResumedCount > 0,
            mainStarted = mainStartedCount > 0
        )

    /**
     * Take the single-instance lock for [token]. Returns false
     * (and changes nothing) when it is already held and its
     * lease has not expired; an expired lease is reaped
     * first, so a leaked token can never block a new sheet.
     */
    @Synchronized
    fun acquire(
        token: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        reapExpiredLocked(nowMs)
        if (token in heldUntilMs) return false
        heldUntilMs[token] = nowMs + ttlFor(token)
        _visible.value = true
        scheduleReapLocked(nowMs)
        return true
    }

    /**
     * Extend [token]'s lease. False when not held (already
     * released/reaped) — the owner must re-acquire instead
     * of assuming it still pauses wake.
     */
    @Synchronized
    fun renew(
        token: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        reapExpiredLocked(nowMs)
        if (token !in heldUntilMs) return false
        heldUntilMs[token] = nowMs + ttlFor(token)
        scheduleReapLocked(nowMs)
        return true
    }

    @Synchronized
    fun release(token: String) {
        heldUntilMs.remove(token)
        _visible.value = heldUntilMs.isNotEmpty()
        scheduleReapLocked(System.currentTimeMillis())
    }

    /** Real held check for one token (reaps expired first). */
    @Synchronized
    fun isHeld(
        token: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        reapExpiredLocked(nowMs)
        return token in heldUntilMs
    }

    /**
     * Real "any overlay token held" check (v1.5.24) — the
     * service's pause input. Unlike mirroring [visible],
     * this consults the actual held set and reaps leaks, so
     * a restart that cleared its mirror still sees a real
     * overlay (inverse leak), and a leaked token stops
     * pausing wake once its lease expires.
     */
    @Synchronized
    fun isAnyHeld(
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        reapExpiredLocked(nowMs)
        return heldUntilMs.isNotEmpty()
    }

    /** Snapshot of really-held tokens (diagnostics/tests). */
    @Synchronized
    fun heldTokens(
        nowMs: Long = System.currentTimeMillis()
    ): Set<String> {
        reapExpiredLocked(nowMs)
        return heldUntilMs.keys.toSet()
    }

    /** Caller holds the monitor. Publishes [visible] changes. */
    private fun reapExpiredLocked(nowMs: Long) {
        val expired = heldUntilMs.entries
            .filter { it.value <= nowMs }
            .map { it.key }
        if (expired.isEmpty()) return
        expired.forEach { heldUntilMs.remove(it) }
        _visible.value = heldUntilMs.isNotEmpty()
    }

    /**
     * Arm the daemon reaper for the earliest lease expiry so
     * [visible] falls on its own. Caller holds the monitor.
     */
    private fun scheduleReapLocked(nowMs: Long) {
        reapFuture?.cancel(false)
        reapFuture = null
        val earliest = heldUntilMs.values.minOrNull() ?: return
        val delayMs = (earliest - nowMs).coerceAtLeast(1L)
        reapFuture = runCatching {
            reaper.schedule(
                {
                    synchronized(this@OverlayVisibility) {
                        val now = System.currentTimeMillis()
                        reapExpiredLocked(now)
                        scheduleReapLocked(now)
                    }
                },
                delayMs, TimeUnit.MILLISECONDS
            )
        }.getOrNull()
    }
}
