package com.shadow.agent.invocation

import android.Manifest
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.shadow.agent.ShadowApplication
import com.shadow.agent.core.ThermalLogic
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.live.NovaAudioRouter
import com.shadow.agent.overlay.OverlayVisibility
import com.shadow.agent.safety.InternalLaunchTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure restart/retry backoff (v1.5.24), unit-tested. Used for
 * sticky-restart failure, onTaskRemoved re-arm, boot re-arm
 * failure and mic-busy engine retry: short first retry (the
 * common transient), then doubling to a battery-sane cap.
 * Attempts are bounded; a successful listening heartbeat (or
 * an explicit user opt-in) resets the counter, so a healthy
 * service never accumulates penalty.
 */
object WakeRestartBackoff {
    const val MAX_ATTEMPTS = 8
    const val BASE_DELAY_MS = 2_000L
    const val MAX_DELAY_MS = 300_000L

    /** Delay before retry number [attempt] (1-based). */
    fun delayForAttempt(attempt: Int): Long {
        if (attempt <= 1) return BASE_DELAY_MS
        var delay = BASE_DELAY_MS
        repeat(attempt - 1) {
            delay = minOf(delay * 2, MAX_DELAY_MS)
        }
        return delay
    }

    fun shouldRetry(attemptsSoFar: Int): Boolean =
        attemptsSoFar in 0 until MAX_ATTEMPTS

    /** Mic-busy retry is quicker: another app may free the
     * mic within seconds (call ending, recorder closing). */
    fun micBusyDelayForAttempt(attempt: Int): Long =
        minOf(delayForAttempt(attempt) * 2, 60_000L)
}

/**
 * Pure capture-watchdog decision (v1.5.24), unit-tested.
 *
 * The service stamps a heartbeat from the per-frame
 * `onLevel` callback (a frame every ~100 ms while
 * capturing, gate open or closed), cross-checks the
 * engine's own `lastFrameAtMs` heartbeat (v1.5.24) and
 * polls engine/runtime state defensively here:
 * - engine claims running but no frame for [STALE_MS] past
 *   the start grace -> capture is dead, restart it;
 * - engine stopped itself (capture-loop ERROR) while every
 *   guard says it should be listening -> restart it;
 * - intentional pause (session/speaking/overlay/thermal/
 *   test/env guard/opt-out) -> never restart.
 */
object WakeWatchdogLogic {
    const val TICK_MS = 2_000L
    const val START_GRACE_MS = 6_000L
    const val STALE_MS = 6_000L
    const val MAX_CONSECUTIVE_RESTARTS = 5

    enum class Action {
        OK, NOT_EXPECTED, STARTING, RESTART_STALE_CAPTURE,
        RESTART_DEAD_ENGINE, GIVE_UP
    }

    fun decide(
        shouldBeListening: Boolean,
        engineRunning: Boolean,
        engineStartedAtMs: Long?,
        lastFrameAtMs: Long?,
        consecutiveRestarts: Int,
        nowMs: Long
    ): Action {
        if (!shouldBeListening) return Action.NOT_EXPECTED
        val startedAt = engineStartedAtMs
        if (startedAt != null &&
            nowMs - startedAt < START_GRACE_MS
        ) {
            return Action.STARTING
        }
        val dead = if (engineRunning) {
            // Running but silent: no frame ever (past grace)
            // or last frame too old.
            lastFrameAtMs == null ||
                nowMs - lastFrameAtMs > STALE_MS
        } else {
            true
        }
        if (!dead) return Action.OK
        if (consecutiveRestarts >= MAX_CONSECUTIVE_RESTARTS) {
            return Action.GIVE_UP
        }
        return if (engineRunning) {
            Action.RESTART_STALE_CAPTURE
        } else {
            Action.RESTART_DEAD_ENGINE
        }
    }
}

/**
 * Pure session-lockout bound (v1.5.24), unit-tested.
 *
 * Hard-pause while a Live session is active is intentional,
 * but it must not pause wake forever when the wake orb was
 * blocked by background-activity-launch (BAL) rules and the
 * session we started from the service sits CONNECTED with no
 * UI and no mic. The pause stays absolute while the Live mic
 * is actually capturing, Nova is in the foreground, or an
 * overlay is visible; otherwise it expires after
 * [ORB_BLOCKED_BOUND_MS] (known blocked launch) or
 * [IDLE_SESSION_BOUND_MS] (unknown/idle session). Speaking
 * and echo cooldown pause separately either way, so Nova's
 * own voice still cannot re-trigger wake after expiry.
 */
object WakeSessionLockoutLogic {
    const val ORB_BLOCKED_BOUND_MS = 20_000L
    const val IDLE_SESSION_BOUND_MS = 180_000L

    fun effectiveSessionPause(
        sessionActive: Boolean,
        sessionSinceMs: Long?,
        micActive: Boolean,
        mainActivityForeground: Boolean,
        overlayVisible: Boolean,
        orbLaunchBlocked: Boolean,
        nowMs: Long
    ): Boolean {
        if (!sessionActive) return false
        if (micActive || mainActivityForeground ||
            overlayVisible
        ) {
            return true
        }
        // Unknown start: do not unlock instantly; the service
        // stamps sessionSinceMs on first observation, so this
        // only covers a single refresh tick.
        val since = sessionSinceMs ?: return true
        val bound = if (orbLaunchBlocked) {
            ORB_BLOCKED_BOUND_MS
        } else {
            IDLE_SESSION_BOUND_MS
        }
        return nowMs - since < bound
    }
}

/**
 * Pure honest-notification state (v1.5.24), unit-tested. The
 * foreground-service notification must say what is actually
 * true — checking / listening / paused-with-reason / error —
 * never "sun raha hai" before opt-in is even confirmed, and
 * it is re-posted only when the visible text changes.
 */
object WakeNotificationLogic {
    enum class State { STARTING, LISTENING, PAUSED, ERROR }

    data class Content(val title: String, val text: String)

    fun content(state: State, detail: String? = null): Content =
        when (state) {
            State.STARTING -> Content(
                "\"Hey Nova\" wake word",
                "Wake word check ho raha hai…"
            )
            State.LISTENING -> Content(
                "\"Hey Nova\" sun raha hai",
                "Bolne par Nova khul jayega. " +
                    "Band karne ke liye Stop dabao."
            )
            State.PAUSED -> Content(
                "\"Hey Nova\" pause hai",
                detail?.takeIf { it.isNotBlank() }
                    ?: "Wake word abhi pause hai."
            )
            State.ERROR -> Content(
                "\"Hey Nova\" wake word error",
                detail?.takeIf { it.isNotBlank() }
                    ?: "Wake word start nahi ho paya."
            )
        }

    fun shouldUpdate(
        previous: Content?,
        next: Content
    ): Boolean = previous != next
}

/**
 * Pure partial-wake-lock policy (v1.5.24), unit-tested.
 *
 * Screen-off listening needs the CPU awake enough for the
 * capture thread; a microphone FGS alone does not hold it.
 * Battery-sane bounds: hold ONLY while the engine is really
 * listening with the screen off, or briefly while a wake
 * handoff (orb/session start) is in flight so the lockout
 * bound can actually expire; release on pause/stop/screen-on.
 * The lock itself is always acquired with a timeout and
 * renewed by the watchdog, so a stuck state can never hold
 * it forever.
 */
object WakeLockPolicy {
    const val HOLD_TIMEOUT_MS = 10 * 60_000L

    fun shouldHold(
        optedIn: Boolean,
        engineListening: Boolean,
        screenOn: Boolean,
        wakeHandoffPending: Boolean
    ): Boolean {
        if (!optedIn) return false
        if (wakeHandoffPending) return true
        return engineListening && !screenOn
    }
}

/**
 * Pure opt-in prompt policy (v1.5.24), unit-tested: battery
 * whitelist first (OEM killers are the common wake death),
 * then the Android 14 full-screen-intent grant (needed for
 * the screen-off orb fallback). One system dialog at a time,
 * each throttled so app-open auto-start never nags.
 */
object WakePromptLogic {
    enum class Prompt { NONE, BATTERY_WHITELIST, FULL_SCREEN }

    const val BATTERY_REPROMPT_MS = 7L * 24 * 60 * 60_000L
    const val FULL_SCREEN_REPROMPT_MS = 7L * 24 * 60 * 60_000L
    /** Never stack two system dialogs close together. */
    const val MIN_GAP_MS = 24L * 60 * 60_000L

    fun decide(
        sdkInt: Int,
        batteryWhitelisted: Boolean,
        canUseFullScreenIntent: Boolean,
        lastBatteryPromptMs: Long,
        lastFullScreenPromptMs: Long,
        nowMs: Long
    ): Prompt {
        val batteryDue = !batteryWhitelisted &&
            nowMs - lastBatteryPromptMs >= BATTERY_REPROMPT_MS &&
            nowMs - lastFullScreenPromptMs >= MIN_GAP_MS
        if (batteryDue) return Prompt.BATTERY_WHITELIST
        val fullScreenDue = sdkInt >= 34 &&
            !canUseFullScreenIntent &&
            nowMs - lastFullScreenPromptMs >=
                FULL_SCREEN_REPROMPT_MS &&
            nowMs - lastBatteryPromptMs >= MIN_GAP_MS
        if (fullScreenDue) return Prompt.FULL_SCREEN
        return Prompt.NONE
    }
}

/**
 * Pure boot/package-replaced re-arm decision (v1.5.24),
 * unit-tested. Re-arm only on a real system re-arm action,
 * with opt-in on, mic permission granted and no persisted
 * Stop/emergency latch. Anything else is a no-op (the next
 * app open auto-start covers it) — never a surprise mic.
 */
object WakeBootLogic {
    enum class Decision {
        REARM, IGNORED_ACTION, OPTED_OUT, NO_MIC_PERMISSION,
        STOP_LATCHED
    }

    const val ACTION_RESTART_RETRY =
        "com.shadow.agent.action.WAKE_RESTART_RETRY"

    fun isRearmAction(action: String?): Boolean =
        action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == ACTION_RESTART_RETRY

    fun decide(
        action: String?,
        wakeWordOptIn: Boolean,
        recordAudioGranted: Boolean,
        stopLatched: Boolean
    ): Decision = when {
        !isRearmAction(action) -> Decision.IGNORED_ACTION
        stopLatched -> Decision.STOP_LATCHED
        !wakeWordOptIn -> Decision.OPTED_OUT
        !recordAudioGranted -> Decision.NO_MIC_PERMISSION
        else -> Decision.REARM
    }
}

/**
 * Foreground service hosting the "Hey Nova" wake-word engine
 * (v1.5.13, model trained locally from the user's own voice).
 *
 * Started only on explicit opt-in (Settings toggle / app open
 * with opt-in already on / boot re-arm, see
 * [NovaWakeBootReceiver]). The engine itself re-checks every
 * Zero-Harm guard before touching the mic; this service adds
 * the live environment (battery, saver, call, screen), pauses
 * on thermal pressure, and stops immediately on opt-out,
 * emergency stop, or the notification Stop action. Battery
 * guard (v1.5.17): ACTION_BATTERY_CHANGED is registered only
 * while this service lives (i.e. while listening is opted in)
 * and every change re-checks the guards, so dropping to
 * <= 15% pauses listening with the reason surfaced, and
 * rising above 15% resumes it — no polling loop. Wake opens
 * the Mini Orb, queues the trailing <= 3 s PCM into Gemini
 * Live (see [onWake]) and starts the Live session.
 *
 * Hard-pause (v1.5.18): the engine is stopped (mic released)
 * whenever a Gemini Live session is active (CONNECTING or
 * CONNECTED, via GeminiLiveClient.connectionState), Nova is
 * speaking (AudioEngine.isSpeaking for Live playback OR
 * NovaOfflineTtsEngine.isSpeaking for offline TTS — existing
 * flows, read-only here), for 1200 ms after she stops (echo
 * cooldown, v1.5.21), or while an external overlay is visible
 * ([OverlayVisibility.visible]). Collectors resume listening
 * automatically when every pause reason clears — including
 * session end and sleep-command re-arm. v1.5.24 bounds the
 * session pause ([WakeSessionLockoutLogic]) so a BAL-blocked
 * orb can never lock wake out forever.
 *
 * Dispatch (v1.5.21, [WakeDispatchLogic]): MainActivity
 * foreground -> Live session in Home, no external overlay;
 * background/other app -> compact Mini Orb overlay. Screen
 * off/locked keeps listening while this microphone FGS runs;
 * on a match only, a 2 s ACQUIRE_CAUSES_WAKEUP lock turns the
 * display on for the overlay. v1.5.24: the background route
 * also posts a full-screen-intent notification fallback
 * (BAL can silently block a background startActivity), starts
 * the Live mic from the service so the session works even if
 * the orb never appears, and holds a bounded partial wake
 * lock only while really listening screen-off
 * ([WakeLockPolicy]).
 *
 * Reliability (v1.5.24): honest STARTING notification until
 * opt-in + engine start are proven (never false "listening"
 * in onCreate); refresh work runs off the main thread and is
 * conflated; a capture watchdog restarts a dead/stale engine
 * and retries mic-busy with backoff; onTaskRemoved / sticky
 * restart / boot failures schedule a bounded inexact-alarm
 * retry; the Stop/emergency latch is persisted synchronously
 * so process death cannot resurrect listening.
 */
class NovaWakeWordService : Service() {

    /** Flow collectors only; never blocks the main thread. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** Engine start/stop (model load, worker join) off main. */
    private val refreshScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val refreshPending = AtomicBoolean(false)
    private val refreshRunning = AtomicBoolean(false)

    private var engine: NovaWakeWordEngine? = null
    @Volatile private var optedIn = false
    /** False until the first prefs emission proves opt-in. */
    @Volatile private var optInKnown = false
    @Volatile private var thermalPaused = false
    /** Tier-specific thermal pause text (v1.5.24). */
    @Volatile private var thermalPauseReason: String? = null
    @Volatile private var threshold = WakeWordConstants.THRESHOLD
    /** User's hardware AEC/NS preference, for the wake mic. */
    @Volatile private var audioPreProcessingEnabled = true
    /** Soft Voice Boost preset (v1.5.19), mirrored from prefs. */
    @Volatile private var softVoiceBoost = SoftVoiceBoost.DEFAULT
    // Hard-pause inputs (v1.5.18), fed by existing state flows.
    @Volatile private var sessionActive = false
    @Volatile private var sessionSinceMs: Long? = null
    @Volatile private var liveMicActive = false
    @Volatile private var orbLaunchBlocked = false
    @Volatile private var overlayVisible = false
    /**
     * Speaking/echo state (v1.5.24): one synchronized
     * tracker replaces the liveSpeaking/ttsSpeaking/
     * speechEndedAtMs/echoToken mirrors, whose edges could
     * interleave across the two speaking collectors.
     */
    private val echoTracker = EchoCooldownTracker()
    /** Level-publish throttle (100 ms frames, 250 ms UI). */
    @Volatile private var lastLevelPublishMs = 0L
    @Volatile private var lastGateOpen = false
    /**
     * Wake heard: start Live mic once CONNECTED (bug #10).
     * Expiring/retrying request (v1.5.24), not a bare
     * boolean: a stale wake never auto-starts the mic on a
     * much later manual connect, and a refused startMic()
     * retries with backoff instead of being dropped.
     */
    private val pendingWakeMic = PendingWakeMicLogic()
    private val pendingMicAttemptRunning = AtomicBoolean(false)
    /** API 31+ audio-mode listener (unregistered onDestroy). */
    private var audioModeListener: Any? = null
    /** Authoritative Live state name for flag reconcile. */
    @Volatile private var sessionStateName = "DISCONNECTED"
    @Volatile private var connectingSinceMs: Long? = null
    // Watchdog heartbeat (v1.5.24): stamped by onLevel frames.
    @Volatile private var lastFrameAtMs: Long? = null
    @Volatile private var engineStartedAtMs: Long? = null
    private val watchdogRestarts = AtomicInteger(0)
    private val micBusyAttempts = AtomicInteger(0)
    @Volatile private var micBusyRetryAtMs: Long? = null
    @Volatile private var lastNotificationContent:
        WakeNotificationLogic.Content? = null
    @Volatile private var foregroundStarted = false
    @Volatile private var createFailed = false
    @Volatile private var lastEnvRecheckMs = 0L
    private var partialWakeLock: PowerManager.WakeLock? = null
    @Volatile private var partialWakeLockHeld = false
    /** Set when stop is user/emergency driven: no retry. */
    @Volatile private var stoppingIntentionally = false

    private val envReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            requestRefresh()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Fresh service = fresh pause flags (v1.5.22): a
        // restart must never inherit a stuck session/speaking/
        // overlay pause from the previous instance. An
        // ACTIVE test lease survives (v1.5.24): opting in
        // mid-test must not un-pause wake over the meter;
        // an expired lease is cleared here.
        if (!isTestPauseHeld) clearTestPause()
        sessionActive = false
        sessionSinceMs = null
        liveMicActive = false
        orbLaunchBlocked = false
        echoTracker.clearForSleepRearm()
        // Real held-token check, not false (v1.5.24): an
        // overlay already up when this instance starts must
        // pause wake from the first refresh (inverse leak).
        overlayVisible = OverlayVisibility.isAnyHeld()
        pendingWakeMic.clear()
        sessionStateName = "DISCONNECTED"
        connectingSinceMs = null
        lastFrameAtMs = null
        engineStartedAtMs = null
        // Honest STARTING state (v1.5.24): opt-in is not yet
        // proven, so neither the runtime nor the notification
        // may claim listening. The prefs collector below is
        // the first thing that can promote this.
        WakeWordRuntime.update {
            WakeWordRuntime.paused(
                it, "Wake word check ho raha hai…", threshold
            )
        }
        if (!startForegroundCompat(
                WakeNotificationLogic.State.STARTING
            )
        ) {
            // e.g. mic-type FGS without RECORD_AUDIO (API 34+)
            // or a background mic-FGS start the OS refuses:
            // surface the exact reason, schedule a bounded
            // retry, never die silently.
            createFailed = true
            scheduleRestartRetry(this, "startForeground failed")
            stopSelf()
            return
        }
        foregroundStarted = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
            // Periodic battery guard while listening: fires on
            // level changes, unregistered with the service.
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            // Call-end / audio-route resume triggers
            // (v1.5.24): without these, wake stayed paused
            // after a call until an unrelated battery/screen
            // event refreshed it. PHONE_STATE delivery is
            // best-effort (no READ_PHONE_STATE is requested);
            // the mode listener + SCO/headset actions are
            // the permission-free resume path.
            WakeResumeTriggers.ACTIONS.forEach { addAction(it) }
        }
        registerReceiver(envReceiver, filter)
        // Audio-mode changes have no broadcast (v1.5.24):
        // API 31+ listener re-runs the guards the moment a
        // call/VoIP mode ends. Refresh is conflated off-main
        // (requestRefresh), never a blocking refreshEngine()
        // on the main thread.
        if (Build.VERSION.SDK_INT >= 31) {
            runCatching {
                val listener = object :
                    AudioManager.OnModeChangedListener {
                    override fun onModeChanged(mode: Int) {
                        requestRefresh()
                    }
                }
                getSystemService(AudioManager::class.java)
                    ?.addOnModeChangedListener(
                        mainExecutor, listener
                    )
                audioModeListener = listener
            }.onFailure {
                Log.w(TAG, "audio mode listener failed", it)
            }
        }
        val app = application as ShadowApplication
        scope.launch {
            app.container.preferencesStore.preferences.collect { prefs ->
                val wasOptedIn = optedIn
                optedIn = prefs.wakeWordOptIn
                optInKnown = true
                threshold = prefs.wakeThreshold
                audioPreProcessingEnabled =
                    prefs.audioPreProcessingEnabled
                softVoiceBoost = prefs.softVoiceBoost
                engine?.threshold = threshold
                engine?.echoCancelerEnabled =
                    audioPreProcessingEnabled
                engine?.softVoiceBoost = softVoiceBoost
                if (!optedIn) {
                    stoppingIntentionally = true
                    pendingWakeMic.clear()
                    cancelRestartRetry(this@NovaWakeWordService)
                    WakeWordRuntime.update {
                        WakeWordRuntime.stopped(
                            it,
                            "Wake word band hai (Settings se ON karo)",
                            threshold
                        )
                    }
                    stopSelf()
                } else {
                    if (!wasOptedIn) {
                        // Opt-in proven: a pending boot/start
                        // retry is no longer needed.
                        cancelRestartRetry(
                            this@NovaWakeWordService
                        )
                    }
                    requestRefresh()
                }
            }
        }
        scope.launch {
            app.thermalGuard.tier.collect { tier ->
                thermalPaused =
                    ThermalLogic.policyFor(tier).pauseWakeWord
                thermalPauseReason =
                    ThermalLogic.wakePauseReason(tier)
                requestRefresh()
            }
        }
        // Hard-pause wiring (v1.5.18) over EXISTING state
        // flows — read-only, no Gemini/Live files edited:
        // session = GeminiLiveClient.connectionState,
        // speaking = AudioEngine.isSpeaking (Live playback)
        // OR NovaOfflineTtsEngine.isSpeaking (offline TTS),
        // overlay = OverlayVisibility.visible.
        scope.launch {
            app.container.geminiLiveClient.connectionState
                .collect { state ->
                    sessionStateName = state.name
                    connectingSinceMs =
                        if (state ==
                            ConnectionState.CONNECTING
                        ) {
                            connectingSinceMs
                                ?: System.currentTimeMillis()
                        } else {
                            null
                        }
                    val active = state ==
                        ConnectionState.CONNECTING ||
                        state == ConnectionState.CONNECTED
                    if (active && sessionSinceMs == null) {
                        sessionSinceMs =
                            System.currentTimeMillis()
                    }
                    if (!active) {
                        sessionSinceMs = null
                        orbLaunchBlocked = false
                    }
                    // Bug #10: wake trigger queued the mic;
                    // session connected -> startMic() now,
                    // not just an animated orb.
                    if (state == ConnectionState.CONNECTED &&
                        pendingWakeMic.isPending
                    ) {
                        // Expiry/retry inside the attempt:
                        // a stale request clears instead of
                        // starting, a refused mic retries.
                        attemptPendingWakeMic(app)
                    }
                    if (state == ConnectionState.ERROR ||
                        state ==
                            ConnectionState.DISCONNECTED
                    ) {
                        // Live error/end: the Live speaking
                        // mirror cannot outlive its session
                        // (echo tail still runs from the
                        // tracker's stamp if she spoke).
                        handleEchoEdge(
                            echoTracker.clearLive(
                                System.currentTimeMillis()
                            )
                        )
                        pendingWakeMic.clear()
                    }
                    requestRefresh()
                }
        }
        scope.launch {
            // v1.5.24: a capturing Live mic keeps the session
            // hard-pause absolute; an idle session is bounded
            // by WakeSessionLockoutLogic.
            app.container.geminiLiveClient.micActive
                .collect { active ->
                    liveMicActive = active
                    requestRefresh()
                }
        }
        scope.launch {
            app.container.audioEngine.isSpeaking.collect { speaking ->
                if (speaking) unstickLiveSpeaking(app)
                handleEchoEdge(
                    echoTracker.onSpeakingChanged(
                        EchoCooldownTracker.Source.LIVE,
                        speaking,
                        System.currentTimeMillis()
                    )
                )
            }
        }
        scope.launch {
            app.container.offlineTts.isSpeaking.collect { speaking ->
                handleEchoEdge(
                    echoTracker.onSpeakingChanged(
                        EchoCooldownTracker.Source.TTS,
                        speaking,
                        System.currentTimeMillis()
                    )
                )
            }
        }
        scope.launch {
            OverlayVisibility.visible.collect {
                // Consult the real held set (reaps expired
                // leases), never mirror the flow blindly.
                overlayVisible = OverlayVisibility.isAnyHeld()
                requestRefresh()
            }
        }
        startWatchdog()
    }

    /**
     * Capture watchdog (v1.5.24): ticks on the refresh scope
     * (off main), restarts a stale/dead capture with a bounded
     * consecutive-restart budget, fires due mic-busy retries,
     * re-checks environment-paused state (call end has no
     * broadcast), expires the session lockout bound, and
     * renews/releases the partial wake lock. While paused
     * screen-off with no wake lock held the tick may be
     * deferred by Doze — acceptable, except during a wake
     * handoff, where [WakeLockPolicy] keeps the CPU awake
     * until the bound expires.
     */
    private fun startWatchdog() {
        refreshScope.launch {
            while (isActive) {
                delay(WakeWatchdogLogic.TICK_MS)
                runCatching { watchdogTick() }
                    .onFailure {
                        Log.w(TAG, "watchdog tick failed", it)
                    }
            }
        }
    }

    private fun watchdogTick() {
        if (!optInKnown || !optedIn || stoppingIntentionally) {
            updatePartialWakeLock(engineListening = false)
            return
        }
        val now = System.currentTimeMillis()
        // Expired test-pause lease / pending wake mic
        // (v1.5.24): neither may pause or auto-start
        // forever; clearing the lease re-runs the guards.
        if (clearExpiredTestPause(now)) requestRefresh()
        if (pendingWakeMic.isPending) {
            pendingWakeMic.shouldAttempt(now)
        }
        // Mic-busy retry due?
        val retryAt = micBusyRetryAtMs
        if (retryAt != null && now >= retryAt) {
            micBusyRetryAtMs = null
            requestRefresh()
        }
        val shouldListen = shouldBeListening()
        // Cross-check both heartbeats: service onLevel stamp
        // and the engine's own lastFrameAtMs (v1.5.24).
        val effectiveLastFrameMs = maxOf(
            lastFrameAtMs ?: 0L,
            engine?.lastFrameAtMs ?: 0L
        ).takeIf { it > 0L }
        val action = WakeWatchdogLogic.decide(
            shouldBeListening = shouldListen,
            engineRunning = engine?.isRunning == true,
            engineStartedAtMs = engineStartedAtMs,
            lastFrameAtMs = effectiveLastFrameMs,
            consecutiveRestarts = watchdogRestarts.get(),
            nowMs = now
        )
        val retryPending = micBusyRetryAtMs
            ?.let { it > now } == true
        when (if (retryPending) {
            WakeWatchdogLogic.Action.STARTING
        } else {
            action
        }) {
            WakeWatchdogLogic.Action.RESTART_STALE_CAPTURE,
            WakeWatchdogLogic.Action.RESTART_DEAD_ENGINE -> {
                val attempt = watchdogRestarts.incrementAndGet()
                Log.w(
                    TAG,
                    "watchdog $action attempt=$attempt " +
                        "lastFrame=$lastFrameAtMs"
                )
                WakeWordRuntime.update {
                    WakeWordRuntime.error(
                        it,
                        "Wake capture band ho gaya tha — " +
                            "dobara start kar raha hai " +
                            "(try $attempt)",
                        threshold
                    )
                }
                updateNotification(
                    WakeNotificationLogic.State.ERROR,
                    "Mic capture band ho gaya tha — " +
                        "dobara start kar raha hai."
                )
                engine?.stop()
                engineStartedAtMs = null
                lastFrameAtMs = null
                // Small backoff so a flapping mic route is not
                // hammered; refresh re-checks every guard.
                refreshScope.launch {
                    delay(
                        WakeRestartBackoff
                            .micBusyDelayForAttempt(attempt)
                    )
                    requestRefresh()
                }
            }
            WakeWatchdogLogic.Action.GIVE_UP -> {
                Log.e(TAG, "watchdog gave up restarting capture")
                WakeWordRuntime.update {
                    WakeWordRuntime.error(
                        it,
                        "Wake capture baar-baar band ho raha " +
                            "hai — Settings me Restart Wake " +
                            "Word Service dabao",
                        threshold
                    )
                }
                updateNotification(
                    WakeNotificationLogic.State.ERROR,
                    "Mic capture baar-baar band ho raha hai. " +
                        "Nova kholkar Settings se restart karo."
                )
                // Bounded: stop the FGS instead of idling with
                // a false notification; one alarm retry later.
                stoppingIntentionally = true
                scheduleRestartRetry(this, "watchdog give up")
                stopSelf()
            }
            WakeWatchdogLogic.Action.OK -> {
                if (watchdogRestarts.get() != 0 &&
                    effectiveLastFrameMs != null &&
                    now - effectiveLastFrameMs <
                        WakeWatchdogLogic.STALE_MS
                ) {
                    watchdogRestarts.set(0)
                    micBusyAttempts.set(0)
                    resetRestartAttempts(this)
                }
            }
            else -> Unit
        }
        // Environment/lockout re-check: call end, battery
        // recovery and lockout expiry have no reliable
        // broadcast/flow edge, so a paused-but-opted-in
        // service re-evaluates on the tick (cheap, conflated).
        if (!shouldListen &&
            (sessionActive || orbLaunchBlocked ||
                now - lastEnvRecheckMs >= ENV_RECHECK_MS) &&
            pauseReason() == WakePauseLogic.Reason.NONE
        ) {
            lastEnvRecheckMs = now
            requestRefresh()
        }
        updatePartialWakeLock(
            engineListening = engine?.isRunning == true &&
                shouldListen
        )
    }

    /**
     * True when every guard says the engine should be
     * capturing right now. Mirrors [refreshEngine]'s gates
     * without starting anything; used by the watchdog so an
     * intentional pause is never "restarted".
     */
    private fun shouldBeListening(): Boolean {
        if (!optedIn || isTestPauseActive() ||
            thermalPaused
        ) return false
        if (pauseReason() != WakePauseLogic.Reason.NONE) {
            return false
        }
        val decision = InvocationLogic.wakeDecision(
            environment().copy(
                userOptIn = true, modelBundled = true
            )
        )
        return decision ==
            InvocationLogic.WakeDecision.READY ||
            decision ==
                InvocationLogic.WakeDecision.MODEL_NOT_BUNDLED
    }

    private fun isSpeaking(): Boolean = echoTracker.isSpeaking()

    /**
     * AudioEngine.isSpeaking is cleared by
     * refreshSpeakingState() (600 ms after the last playback
     * chunk), which the UI calls periodically — with no UI in
     * the foreground it could stick true and pause wake
     * forever. While Live playback claims speaking, poll that
     * existing public refresh until it clears.
     */
    private fun unstickLiveSpeaking(app: ShadowApplication) {
        scope.launch {
            while (app.container.audioEngine.isSpeaking.value) {
                delay(300L)
                app.container.audioEngine.refreshSpeakingState()
            }
        }
    }

    /**
     * Speaking edge handling (v1.5.24): the tracker has
     * already applied the edge atomically; speech start
     * hard-pauses now, the last source stopping schedules
     * the echo-cooldown resume, token-validated so a stale
     * timer can never fire inside a newer cooldown.
     */
    private fun handleEchoEdge(edge: EchoCooldownTracker.Edge) {
        val resumeAtMs = edge.resumeAtMs
        if (resumeAtMs != null) {
            val token = edge.token
            scope.launch {
                delay(
                    (resumeAtMs - System.currentTimeMillis())
                        .coerceAtLeast(0L)
                )
                if (echoTracker.isTokenCurrent(token)) {
                    requestRefresh()
                }
            }
        }
        requestRefresh()
    }

    /**
     * Pending wake-mic attempts (v1.5.24): runs while the
     * request is inside its expiry window, retries a
     * refused startMic() with backoff, and bounds the
     * session lockout when it finally gives up instead of
     * pausing wake over a mic-less session forever.
     */
    private fun attemptPendingWakeMic(app: ShadowApplication) {
        if (!pendingMicAttemptRunning.compareAndSet(false, true)) {
            return
        }
        scope.launch {
            try {
                while (pendingWakeMic.shouldAttempt(
                        System.currentTimeMillis()
                    )
                ) {
                    if (app.container.geminiLiveClient
                            .connectionState.value !=
                        ConnectionState.CONNECTED
                    ) {
                        break
                    }
                    if (ContextCompat.checkSelfPermission(
                            this@NovaWakeWordService,
                            Manifest.permission.RECORD_AUDIO
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        pendingWakeMic.clear()
                        break
                    }
                    val started = app.container
                        .geminiLiveClient.startMic()
                    Log.i(TAG, "wake startMic=$started")
                    when (pendingWakeMic.onAttemptResult(
                        started, System.currentTimeMillis()
                    )) {
                        PendingWakeMicLogic.AttemptOutcome
                            .RETRY -> delay(
                            PendingWakeMicLogic.retryDelayMs(
                                pendingWakeMic.attemptCount
                            )
                        )
                        PendingWakeMicLogic.AttemptOutcome
                            .GIVE_UP -> {
                            // Session up, mic refused for
                            // good: bound the lockout from
                            // now instead of pausing forever.
                            orbLaunchBlocked = true
                            sessionSinceMs =
                                System.currentTimeMillis()
                            requestRefresh()
                            break
                        }
                        PendingWakeMicLogic.AttemptOutcome
                            .STARTED -> break
                    }
                }
            } finally {
                pendingMicAttemptRunning.set(false)
            }
        }
    }

    /**
     * Test-pause lease check (v1.5.24): an expired lease is
     * cleared on the spot and counts as no pause, so a
     * missed Settings resume can never latch wake off.
     */
    private fun isTestPauseActive(
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (WakeTestPauseLogic.isActive(
                testPausedAtMs, testHeartbeatMs, nowMs
            )
        ) {
            return true
        }
        clearExpiredTestPause(nowMs)
        return false
    }

    /** True when an expired test lease was just cleared. */
    private fun clearExpiredTestPause(nowMs: Long): Boolean {
        if (testPausedAtMs == null && testHeartbeatMs == null) {
            return false
        }
        if (WakeTestPauseLogic.isActive(
                testPausedAtMs, testHeartbeatMs, nowMs
            )
        ) {
            return false
        }
        Log.w(TAG, "test pause lease expired; clearing")
        clearTestPause()
        return true
    }

    private fun pauseReason(): WakePauseLogic.Reason {
        // Reconcile mirrored flags against authoritative
        // state first (v1.5.22): Live ERROR/DISCONNECTED, a
        // stale CONNECTING, or a leaked overlay flag must
        // never pause wake forever.
        val flags = WakePauseRecoveryLogic.reconcile(
            sessionStateName = sessionStateName,
            connectingSinceMs = connectingSinceMs,
            liveSpeaking = echoTracker.isLiveSpeaking(),
            overlayVisible = overlayVisible,
            // Real held-token check (v1.5.24), not the
            // visible mirror: a leaked token reaps on lease
            // expiry, and a held token pauses even when the
            // mirror was cleared by a restart.
            overlayTokenHeld = OverlayVisibility.isAnyHeld(),
            nowMs = System.currentTimeMillis()
        )
        sessionActive = flags.sessionActive
        if (!flags.liveSpeaking &&
            echoTracker.isLiveSpeaking()
        ) {
            // Playback mirror cannot outlive its session.
            handleEchoEdge(
                echoTracker.clearLive(
                    System.currentTimeMillis()
                )
            )
        }
        overlayVisible = flags.overlayVisible
        // v1.5.24: bound the session pause. An idle/orphaned
        // session (orb BAL-blocked, mic never started, Nova
        // not foreground) stops pausing wake after the bound;
        // a capturing mic / foreground / overlay keeps it
        // absolute. Speaking/echo still pause via the logic
        // below regardless.
        val now = System.currentTimeMillis()
        if (sessionActive && sessionSinceMs == null) {
            sessionSinceMs = now
        }
        val effectiveSession = WakeSessionLockoutLogic
            .effectiveSessionPause(
                sessionActive = sessionActive,
                sessionSinceMs = sessionSinceMs,
                micActive = liveMicActive,
                mainActivityForeground = OverlayVisibility
                    .mainActivityForeground.value,
                overlayVisible = overlayVisible,
                orbLaunchBlocked = orbLaunchBlocked,
                nowMs = now
            )
        return WakePauseLogic.reason(
            sessionActive = effectiveSession,
            speaking = isSpeaking(),
            overlayVisible = overlayVisible,
            nowMs = now,
            speechEndedAtMs = echoTracker.speechEndedAtMs()
        )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        if (intent?.action == ACTION_STOP) {
            // Notification Stop = opt out (bug #16): latch
            // FIRST, persisted synchronously (v1.5.24) so a
            // process death before the DataStore write lands
            // still cannot re-arm from boot/app-open, persist
            // the opt-out on the APPLICATION scope (this
            // service's scope is cancelled in onDestroy), and
            // only stopSelf after the opt-out is durable.
            stoppingIntentionally = true
            persistStopLatch(this, true)
            optedIn = false
            pendingWakeMic.clear()
            cancelRestartRetry(this)
            engine?.stop()
            releasePartialWakeLock()
            WakeWordRuntime.update {
                WakeWordRuntime.stopped(
                    it,
                    "Wake word band hai (Settings se ON karo)",
                    threshold
                )
            }
            val container =
                (application as ShadowApplication).container
            container.applicationScope.launch {
                runCatching {
                    container.preferencesStore
                        .setWakeWordOptIn(false)
                }.onFailure {
                    Log.e(TAG, "wake opt-out persist failed", it)
                    // Latch stays either way: Stop stays
                    // stopped until an explicit Settings ON.
                }
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (createFailed) return START_NOT_STICKY
        if (!foregroundStarted &&
            !startForegroundCompat(
                WakeNotificationLogic.State.STARTING
            )
        ) {
            scheduleRestartRetry(this, "startForeground failed")
            stopSelf()
            return START_NOT_STICKY
        }
        foregroundStarted = true
        if (intent == null) {
            // Sticky restart after the OS killed us
            // (v1.5.24): opt-in is re-proven by the prefs
            // collector; if that or the engine start fails,
            // the bounded alarm retry takes over.
            Log.i(TAG, "sticky restart (null intent)")
        }
        requestRefresh()
        return START_STICKY
    }

    /**
     * Swipe-away from Recents (v1.5.24): stopWithTask=false
     * keeps this FGS alive, but some OEMs kill it anyway.
     * If the user still wants wake listening, schedule the
     * bounded re-arm alarm; if we survive, the retry start
     * is a harmless refresh. Never schedule after an
     * intentional Stop/emergency/opt-out.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (optedIn && !stoppingIntentionally &&
            !isStopLatched(this)
        ) {
            scheduleRestartRetry(this, "onTaskRemoved")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        pendingWakeMic.clear()
        runCatching { unregisterReceiver(envReceiver) }
        if (Build.VERSION.SDK_INT >= 31) {
            val listener = audioModeListener as?
                AudioManager.OnModeChangedListener
            if (listener != null) {
                runCatching {
                    getSystemService(AudioManager::class.java)
                        ?.removeOnModeChangedListener(listener)
                }
            }
            audioModeListener = null
        }
        releasePartialWakeLock()
        val dyingEngine = engine
        engine = null
        if (dyingEngine != null) {
            // Engine stop joins its capture worker; keep that
            // off the main thread (v1.5.24). Generation bump
            // inside stop() ends capture immediately.
            Thread({ dyingEngine.destroy() }, "nova-wake-stop")
                .apply { isDaemon = true; start() }
        }
        if (!WakeWordRuntime.status.value.testMode) {
            WakeWordRuntime.update {
                // Preserve an ERROR diagnostic across destroy;
                // otherwise plain STOPPED.
                if (it.engineState == WakeEngineState.ERROR) {
                    it.copy(
                        running = false, rms = 0f,
                        confidence = 0f,
                        serviceState = WakeServiceState.STOPPED,
                        micCaptureActive = false
                    )
                } else {
                    WakeWordRuntime.stopped(
                        it, it.reason, threshold
                    )
                }
            }
        }
        scope.cancel()
        refreshScope.cancel()
        super.onDestroy()
    }

    /**
     * Conflated off-main refresh (v1.5.24): collectors,
     * receivers and the watchdog only request; one refresh
     * runs at a time on [Dispatchers.Default] and a burst
     * (battery-changed storm, flow edges) collapses into at
     * most one extra pass. Engine model load / AudioRecord
     * init / worker join therefore never block the UI.
     */
    fun requestRefresh() {
        refreshPending.set(true)
        if (!refreshRunning.compareAndSet(false, true)) return
        refreshScope.launch {
            try {
                while (refreshPending.getAndSet(false)) {
                    runCatching { refreshEngine() }
                        .onFailure {
                            Log.e(TAG, "refresh failed", it)
                        }
                }
            } finally {
                refreshRunning.set(false)
                // A request that raced the loop exit must not
                // be lost.
                if (refreshPending.get()) requestRefresh()
            }
        }
    }

    @Synchronized
    private fun refreshEngine() {
        if (!optInKnown) {
            // Never touch the mic or claim listening before
            // the first prefs emission (v1.5.24).
            updateNotification(
                WakeNotificationLogic.State.STARTING
            )
            return
        }
        // Lease check clears an expired test pause and
        // falls through to the normal guards (v1.5.24).
        if (isTestPauseActive()) {
            engine?.stop()
            engineStartedAtMs = null
            publishPaused("Wake word test chal raha hai")
            return
        }
        if (!optedIn) {
            engine?.stop()
            engineStartedAtMs = null
            updatePartialWakeLock(engineListening = false)
            return
        }
        if (thermalPaused) {
            engine?.stop()
            engineStartedAtMs = null
            publishPaused(
                thermalPauseReason
                    ?: "Phone garam hai — wake word pause hai"
            )
            return
        }
        // Hard-pause (v1.5.18): live session / Nova speaking /
        // 1200 ms echo tail / overlay visible. Engine stopped
        // = mic released, so her own voice cannot re-trigger
        // wake and the mic never contends with Live. The
        // collectors above request a refresh again the moment
        // every reason clears; the watchdog expires the
        // bounded session lockout (v1.5.24).
        val pause = pauseReason()
        if (pause != WakePauseLogic.Reason.NONE) {
            engine?.stop()
            engineStartedAtMs = null
            publishPaused(WakePauseLogic.statusText(pause))
            return
        }
        // Guards are re-checked on every refresh — including
        // while the engine is already running — so a battery
        // drop to <= 15% (or saver/call/screen-off) actually
        // pauses listening instead of only gating the start.
        val env = environment()
        val decision = InvocationLogic.wakeDecision(
            env.copy(userOptIn = true, modelBundled = true)
        )
        if (decision != InvocationLogic.WakeDecision.READY &&
            decision !=
                InvocationLogic.WakeDecision.MODEL_NOT_BUNDLED
        ) {
            engine?.stop()
            engineStartedAtMs = null
            publishPaused(
                WakeWordRuntime.reasonFor(
                    NovaWakeWordEngine.StartResult.NOT_READY,
                    decision
                )
            )
            return
        }
        val current = engine ?: NovaWakeWordEngine(
            applicationContext,
            onLevel = { level ->
                // Watchdog heartbeat first (v1.5.24): every
                // capture frame stamps it, even when the UI
                // publish below is throttled; the engine's
                // own frame stamp wins when present.
                lastFrameAtMs = maxOf(
                    System.currentTimeMillis(),
                    level.lastFrameAtMs
                )
                val now = lastFrameAtMs ?: 0L
                val throttled = !level.triggered &&
                    level.gateOpen == lastGateOpen &&
                    level.confidence <=
                        WakeWordRuntime.status.value.peakConfidence &&
                    now - lastLevelPublishMs < 250L
                if (!throttled) {
                    lastLevelPublishMs = now
                    lastGateOpen = level.gateOpen
                    WakeWordRuntime.update {
                        it.copy(
                            rms = level.rms,
                            confidence = level.confidence,
                            gateOpen = level.gateOpen,
                            gateFrames = level.gateFrames,
                            gateRequiredFrames =
                                level.gateRequiredFrames,
                            noiseFloor = level.noiseFloor,
                            gateThreshold = level.gateThreshold,
                            normalizedEnergy =
                                level.normalizedEnergy,
                            softVoiceBoost = softVoiceBoost,
                            audioSource = level.audioSource,
                            peakConfidence = maxOf(
                                it.peakConfidence,
                                level.confidence
                            ),
                            micCaptureActive = true,
                            engineState =
                                WakeEngineState.LISTENING,
                            serviceState =
                                WakeServiceState.RUNNING,
                            lastHeartbeatAtMs = now,
                            lastFrameAtMs =
                                level.lastFrameAtMs
                                    .takeIf { it > 0L } ?: now,
                            lastInferenceAtMs =
                                level.lastInferenceAtMs
                        )
                    }
                }
            },
            // Per-frame race guard inside the engine, on top
            // of the hard stop above.
            externalPauseCheck = { pauseReason() },
            // Engine hard-error (v1.5.24): dead capture /
            // inference budget. Restart bounded by the same
            // watchdog budget instead of idling over a dead
            // engine until the next watchdog tick.
            onError = { reason -> onEngineHardError(reason) }
        ) { trailingPcm -> onWake(trailingPcm) }
            .also { engine = it }
        current.threshold = threshold
        current.echoCancelerEnabled = audioPreProcessingEnabled
        current.softVoiceBoost = softVoiceBoost
        if (current.isRunning) {
            if (engineStartedAtMs == null) {
                engineStartedAtMs = System.currentTimeMillis()
            }
            if (WakeWordRuntime.status.value.engineState !=
                WakeEngineState.LISTENING
            ) {
                WakeWordRuntime.update {
                    WakeWordRuntime.listening(
                        it, current.currentAudioSource, threshold
                    )
                }
            }
            updateNotification(
                WakeNotificationLogic.State.LISTENING
            )
            updatePartialWakeLock(engineListening = true)
            return
        }
        // Mic-busy backoff gate (v1.5.24): do not hammer
        // AudioRecord while another app holds the mic; the
        // watchdog fires the retry when it falls due.
        val retryAt = micBusyRetryAtMs
        if (retryAt != null &&
            System.currentTimeMillis() < retryAt
        ) {
            publishPaused(
                "Mic busy hai — thodi der me dobara try " +
                    "hoga"
            )
            return
        }
        engineStartedAtMs = System.currentTimeMillis()
        lastFrameAtMs = null
        val result = current.start(
            listeningModeOn = true,
            environment = env
        )
        Log.i(TAG, "engine start result=$result " +
            "decision=${current.lastDecision} " +
            "detail=${current.lastFailureDetail}")
        val startReason = WakeWordRuntime.reasonFor(
            result, current.lastDecision,
            current.lastFailureDetail
        )
        when (result) {
            NovaWakeWordEngine.StartResult.STARTED,
            NovaWakeWordEngine.StartResult.ALREADY_RUNNING -> {
                micBusyAttempts.set(0)
                micBusyRetryAtMs = null
                WakeWordRuntime.update {
                    WakeWordRuntime.listening(
                        it, current.currentAudioSource,
                        threshold
                    )
                }
                updateNotification(
                    WakeNotificationLogic.State.LISTENING
                )
                updatePartialWakeLock(engineListening = true)
            }
            NovaWakeWordEngine.StartResult.MODEL_MISSING,
            NovaWakeWordEngine.StartResult.MODEL_INVALID -> {
                engineStartedAtMs = null
                WakeWordRuntime.update {
                    WakeWordRuntime.error(
                        it, startReason, threshold,
                        modelError = true
                    )
                }
                updateNotification(
                    WakeNotificationLogic.State.ERROR,
                    startReason
                )
                updatePartialWakeLock(engineListening = false)
                // Nothing to wait for: stop instead of idling.
                // Reason stays published for Home/Settings.
                stoppingIntentionally = true
                stopSelf()
            }
            NovaWakeWordEngine.StartResult.NO_PERMISSION -> {
                engineStartedAtMs = null
                WakeWordRuntime.update {
                    WakeWordRuntime.error(
                        it, startReason, threshold
                    )
                }
                updateNotification(
                    WakeNotificationLogic.State.ERROR,
                    startReason
                )
                updatePartialWakeLock(engineListening = false)
                stoppingIntentionally = true
                stopSelf()
            }
            NovaWakeWordEngine.StartResult.NOT_READY -> {
                engineStartedAtMs = null
                publishPaused(startReason)
            }
            NovaWakeWordEngine.StartResult.MIC_FAILED -> {
                // Mic busy / route failure (v1.5.24): stay
                // foreground with an honest error, retry with
                // backoff; bounded, then one alarm re-arm.
                engineStartedAtMs = null
                val attempt = micBusyAttempts.incrementAndGet()
                WakeWordRuntime.update {
                    WakeWordRuntime.error(
                        it, startReason, threshold
                    )
                }
                if (WakeRestartBackoff.shouldRetry(attempt)) {
                    val delayMs = WakeRestartBackoff
                        .micBusyDelayForAttempt(attempt)
                    micBusyRetryAtMs =
                        System.currentTimeMillis() + delayMs
                    updateNotification(
                        WakeNotificationLogic.State.ERROR,
                        "Mic busy hai — ${delayMs / 1000}s me " +
                            "dobara try hoga. Stop dabakar " +
                            "band kar sakte ho."
                    )
                } else {
                    updateNotification(
                        WakeNotificationLogic.State.ERROR,
                        startReason
                    )
                    stoppingIntentionally = true
                    scheduleRestartRetry(this, "mic busy")
                    stopSelf()
                }
                updatePartialWakeLock(engineListening = false)
            }
        }
    }

    /**
     * Engine stopped itself on a hard error (v1.5.24).
     * Restart through the normal guard path after a backoff,
     * bounded by the watchdog restart budget; beyond it,
     * stop the FGS with one alarm re-arm rather than loop.
     * Intentional pauses never reach here (engine stop() by
     * the service does not fire onError).
     */
    private fun onEngineHardError(reason: String) {
        Log.e(TAG, "engine hard error: $reason")
        engineStartedAtMs = null
        if (!optedIn || stoppingIntentionally ||
            isTestPauseActive()
        ) {
            return
        }
        val attempt = watchdogRestarts.incrementAndGet()
        updateNotification(
            WakeNotificationLogic.State.ERROR,
            "Mic capture band ho gaya — dobara start kar " +
                "raha hai."
        )
        if (attempt >
            WakeWatchdogLogic.MAX_CONSECUTIVE_RESTARTS
        ) {
            stoppingIntentionally = true
            scheduleRestartRetry(this, "engine hard error")
            stopSelf()
            return
        }
        val delayMs = WakeRestartBackoff
            .micBusyDelayForAttempt(attempt)
        micBusyRetryAtMs = System.currentTimeMillis() + delayMs
        refreshScope.launch {
            delay(delayMs)
            requestRefresh()
        }
    }

    /** Runtime PAUSED + honest notification, one place. */
    private fun publishPaused(reason: String) {
        WakeWordRuntime.update {
            WakeWordRuntime.paused(it, reason, threshold)
        }
        updateNotification(
            WakeNotificationLogic.State.PAUSED, reason
        )
        updatePartialWakeLock(engineListening = false)
    }

    /**
     * Wake handoff flow (one-breath command):
     * 1. Engine already stopped (mic released) and hands over
     *    the trailing <= 3 s RAM-only PCM: the wake phrase plus
     *    any command words spoken during detection lag.
     * 2. If an API key exists, the PCM is queued into Gemini
     *    Live via queueWakeAudio BEFORE the orb activity opens:
     *    sent immediately if the session is already connected,
     *    otherwise buffered (capped, 15 s TTL) and flushed on
     *    setupComplete through the same realtimeInput audio
     *    path as live mic frames, ahead of the live mic audio
     *    the orb starts once connected. In Error state the orb
     *    retries the session (existing auto-reconnect), and the
     *    buffered audio flushes on that new setup.
     * 3. Honest limit: speech between engine stop and live-mic
     *    start that was NOT already in the ring buffer is not
     *    captured; the buffer covers what was already spoken.
     * 4. v1.5.24 background route: BAL can silently block the
     *    orb startActivity, so a full-screen-intent
     *    notification is posted as the system-sanctioned
     *    fallback (heads-up + tap when the FSI grant is
     *    missing), and the service itself starts the Live mic
     *    on CONNECTED so the conversation works even if no
     *    orb ever appears. The session lockout bound then
     *    guarantees wake re-arms if that session idles.
     */
    private fun onWake(trailingPcm: ShortArray) {
        // Wake word is the way out of sleep standby (v1.5.19).
        NovaStandby.exit()
        engineStartedAtMs = null
        // Immediate feedback so the user knows it worked:
        // haptic (foreground view if Nova is on screen; the
        // orb activity also fires one), subtle chime, and an
        // orb-pulse timestamp Home/Mini Orb render.
        com.shadow.agent.core.NovaHapticsController.confirm()
        WakeWordRuntime.update {
            it.copy(
                running = false, rms = 0f, confidence = 0f,
                reason = "Hey Nova suna gaya!",
                micCaptureActive = false,
                wakePulseAtMs = System.currentTimeMillis()
            )
        }
        playWakeChime()
        val container = (application as ShadowApplication).container
        if (container.apiKeyStore.hasApiKey() &&
            trailingPcm.isNotEmpty()
        ) {
            val bytes = WakePcm.toLittleEndianBytes(trailingPcm)
            container.geminiLiveClient.queueWakeAudio(bytes)
            Log.i(TAG, "queued ${bytes.size} wake PCM bytes")
        }
        // Engine already stopped itself (mic handoff to Live).
        // Dispatch (v1.5.21, hard guard v1.5.26): foreground
        // Nova (resumed OR started/visible) -> Home + Live,
        // NEVER the external dark overlay over herself;
        // background/other app (incl. screen off/locked) ->
        // compact Mini Orb. Captured once so decision and
        // route cannot disagree across a foreground race.
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        val screenOn = power?.isInteractive == true
        val locked = keyguard?.isKeyguardLocked == true
        val mainForeground =
            OverlayVisibility.isMainActivityForeground()
        val decision = WakeDispatchLogic.decide(
            mainActivityForeground = mainForeground,
            screenOn = screenOn,
            deviceLocked = locked
        )
        // Entry route (v1.5.24): no API key can start
        // neither Live nor the orb voice sheet, so it
        // routes to Nova main / key entry and SAYS why
        // instead of silently opening the app.
        val route = InvocationLogic.wakeEntryRoute(
            hasApiKey = container.apiKeyStore.hasApiKey(),
            mainActivityForeground = mainForeground,
            screenOn = screenOn,
            deviceLocked = locked
        )
        Log.i(TAG, "wake dispatch=$decision route=$route")
        if (decision.acquireWakeLock) {
            acquireWakeScreenLock()
        }
        // Hold the CPU through the handoff (bounded by
        // WakeLockPolicy + lock timeout) so a screen-off
        // session start / lockout expiry is not Doze-deferred.
        updatePartialWakeLock(engineListening = false)
        if (route ==
            InvocationLogic.WakeEntryRoute
                .OPEN_MAIN_ADD_API_KEY
        ) {
            pendingWakeMic.clear()
            WakeWordRuntime.update {
                it.copy(
                    reason = InvocationLogic
                        .NO_API_KEY_WAKE_EXPLANATION
                )
            }
            val mainIntent = Intent().setClassName(
                packageName, "com.shadow.agent.MainActivity"
            ).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            ).putExtra(
                InvocationLogic.EXTRA_WAKE_NO_API_KEY, true
            )
            runCatching { startActivity(mainIntent) }
                .onFailure {
                    Log.w(TAG, "no-key main launch failed", it)
                }
            // Background/screen-off direct launch can be
            // BAL-blocked silently: same FSI fallback as
            // the orb route, carrying the explanation.
            if (!OverlayVisibility
                    .isMainActivityForeground()
            ) {
                postWakeFullScreenNotification(
                    screenOn = screenOn, locked = locked,
                    targetIntent = mainIntent,
                    contentText = InvocationLogic
                        .NO_API_KEY_WAKE_EXPLANATION
                )
            }
        } else if (route ==
            InvocationLogic.WakeEntryRoute.HOME_LIVE
        ) {
            // MainActivity routes to Home; session AND mic
            // start here (bug #10: connect alone left the orb
            // animated with no mic). Already CONNECTED ->
            // attempt now; CONNECTING/new -> the pending
            // request fires on CONNECTED (expiry/retry in
            // attemptPendingWakeMic).
            WakeDispatch.requestHomeLive()
            pendingWakeMic.request(System.currentTimeMillis())
            container.connectLive()
            if (container.geminiLiveClient
                    .connectionState.value ==
                ConnectionState.CONNECTED
            ) {
                attemptPendingWakeMic(
                    application as ShadowApplication
                )
            }
        } else {
            // Start the session AND queue the mic from the
            // service (v1.5.24), so it still connects and
            // listens if the OS blocks the background orb
            // launch; the orb then only adds UI (connect and
            // startMic are idempotent while active).
            pendingWakeMic.request(System.currentTimeMillis())
            sessionSinceMs = System.currentTimeMillis()
            container.connectLive()
            if (container.geminiLiveClient
                    .connectionState.value ==
                ConnectionState.CONNECTED
            ) {
                attemptPendingWakeMic(
                    application as ShadowApplication
                )
            }
            // Last-moment hard guard (v1.5.26): Nova may
            // have come foreground since the dispatch
            // decision; the dark overlay must not launch
            // over her. Session + pending mic above already
            // cover the Home route; just route Home and
            // skip the orb + FSI entirely.
            if (OverlayVisibility
                    .isMainActivityForeground()
            ) {
                WakeDispatch.requestHomeLive()
                Log.i(
                    TAG,
                    "wake overlay suppressed: " +
                        "MainActivity foreground"
                )
            } else {
            val orbIntent = Intent(
                this, NovaAssistActivity::class.java
            ).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            ).putExtra(EXTRA_WAKE, true)
                // One-time internal token (v1.5.22): the
                // exported assist activity honours EXTRA_WAKE
                // (auto mic + over lock screen) only with a
                // fresh token or same-package referrer; a
                // background service launch has no referrer.
                // A SEPARATE token is minted for the FSI
                // PendingIntent below: tokens are one-time,
                // so sharing one would break whichever path
                // the system actually delivers.
                .putExtra(
                    InternalLaunchTokens.EXTRA_TOKEN,
                    InternalLaunchTokens.mint()
                )
            var directLaunchThrew = false
            runCatching { startActivity(orbIntent) }
                .onFailure {
                    directLaunchThrew = true
                    Log.w(TAG, "compact overlay launch failed", it)
                }
            // BAL blocks are usually SILENT (no exception), so
            // the full-screen-intent notification is posted
            // unconditionally on the background route: screen
            // off/locked it launches the orb through the
            // system; screen on it is a heads-up the user can
            // tap. It auto-expires so a successful direct
            // launch does not leave a stale alert behind.
            val fsiPosted = postWakeFullScreenNotification(
                screenOn = screenOn, locked = locked
            )
            if (directLaunchThrew && !fsiPosted) {
                // Known blocked with no fallback delivered:
                // shorten the session lockout bound.
                orbLaunchBlocked = true
                sessionSinceMs = System.currentTimeMillis()
            }
            Log.i(
                TAG,
                "wake bg directThrew=$directLaunchThrew " +
                    "fsiPosted=$fsiPosted"
            )
            }
        }
        // Handoff flags are set now: re-evaluate the bounded
        // partial wake lock for the screen-off session start.
        updatePartialWakeLock(engineListening = false)
        // Re-arm listening after the orb session; prefs/thermal
        // collectors also refresh, this covers the common path.
        scope.launch {
            delay(REARM_DELAY_MS)
            val stillIn = runCatching {
                (application as ShadowApplication).container
                    .preferencesStore.preferences.first().wakeWordOptIn
            }.getOrDefault(false)
            optedIn = stillIn
            if (stillIn) optInKnown = true
            requestRefresh()
        }
    }

    /**
     * Full-screen-intent fallback (v1.5.24) for the
     * background/screen-off wake route. Returns false when
     * notifications are unavailable entirely (permission
     * denied / manager missing) so the caller can bound the
     * session lockout. When the Android 14 FSI grant is
     * missing the notification still posts as a high-priority
     * heads-up with a tap target — honest degradation, and
     * [maybePromptWakePermissions] asks for the grant at
     * opt-in/app-open instead of surprising the user here.
     */
    private fun postWakeFullScreenNotification(
        screenOn: Boolean,
        locked: Boolean,
        targetIntent: Intent? = null,
        contentText: String? = null
    ): Boolean {
        val manager = getSystemService(NotificationManager::class.java)
            ?: return false
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "wake FSI skipped: no POST_NOTIFICATIONS")
            return false
        }
        manager.createNotificationChannel(
            NotificationChannel(
                WAKE_ALERT_CHANNEL_ID, "Hey Nova wake alert",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Hey Nova sunne par Nova kholta hai"
                setShowBadge(false)
            }
        )
        val orbIntent = targetIntent ?: Intent(
            this, NovaAssistActivity::class.java
        ).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        ).putExtra(EXTRA_WAKE, true)
            .putExtra(
                InternalLaunchTokens.EXTRA_TOKEN,
                InternalLaunchTokens.mint()
            )
        val fullScreenPending = PendingIntent.getActivity(
            this, 43, orbIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        val canUseFsi = if (Build.VERSION.SDK_INT >= 34) {
            runCatching { manager.canUseFullScreenIntent() }
                .getOrDefault(false)
        } else {
            true
        }
        val builder = NotificationCompat.Builder(
            this, WAKE_ALERT_CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Hey Nova suna gaya!")
            .setContentText(
                contentText ?: if (canUseFsi) {
                    "Nova khul raha hai…"
                } else {
                    "Nova kholne ke liye tap karo."
                }
            )
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    contentText ?: if (canUseFsi) {
                        "Nova khul raha hai…"
                    } else {
                        "Nova kholne ke liye tap karo."
                    }
                )
            )
            .setContentIntent(fullScreenPending)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            // A wake alert that nobody saw must not linger:
            // the session/lockout logic owns what happens
            // next, not a stale notification.
            .setTimeoutAfter(WAKE_ALERT_TIMEOUT_MS)
        if (canUseFsi) {
            builder.setFullScreenIntent(fullScreenPending, true)
        }
        Log.i(
            TAG,
            "wake FSI canUse=$canUseFsi screenOn=$screenOn " +
                "locked=$locked"
        )
        return runCatching {
            manager.notify(WAKE_ALERT_NOTIFICATION_ID, builder.build())
            true
        }.onFailure {
            Log.w(TAG, "wake FSI notify failed", it)
        }.getOrDefault(false)
    }

    /**
     * Screen-off/locked match only (v1.5.21): brief
     * ACQUIRE_CAUSES_WAKEUP lock so the display turns on for
     * the compact overlay. Timeout-capped at 2 s; never held
     * while merely listening. WAKE_LOCK is in the manifest.
     */
    @Suppress("DEPRECATION")
    private fun acquireWakeScreenLock() {
        runCatching {
            val power = getSystemService(PowerManager::class.java)
                ?: return
            val lock = power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "Nova:WakeWordMatch"
            )
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        }.onFailure { Log.w(TAG, "wake lock failed", it) }
    }

    /**
     * Bounded partial wake lock (v1.5.24, [WakeLockPolicy]):
     * held only while really listening screen-off or during
     * a wake handoff, always with a timeout, renewed by the
     * watchdog tick, released the moment the policy says no.
     */
    @Synchronized
    private fun updatePartialWakeLock(engineListening: Boolean) {
        val power = getSystemService(PowerManager::class.java)
        val screenOn = power?.isInteractive == true
        val handoffPending = pendingWakeMic.isPending ||
            (orbLaunchBlocked && sessionActive)
        val shouldHold = WakeLockPolicy.shouldHold(
            optedIn = optedIn && !stoppingIntentionally,
            engineListening = engineListening,
            screenOn = screenOn,
            wakeHandoffPending = handoffPending
        )
        if (!shouldHold) {
            releasePartialWakeLockLocked()
            return
        }
        runCatching {
            val lock = partialWakeLock ?: power?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "Nova:WakeWordListening"
            )?.apply { setReferenceCounted(false) }
                .also { partialWakeLock = it }
                ?: return
            // Re-acquire with a fresh timeout = renewal; a
            // stuck state therefore self-releases.
            lock.acquire(WakeLockPolicy.HOLD_TIMEOUT_MS)
            partialWakeLockHeld = true
        }.onFailure { Log.w(TAG, "partial wake lock failed", it) }
    }

    @Synchronized
    private fun releasePartialWakeLock() {
        releasePartialWakeLockLocked()
    }

    private fun releasePartialWakeLockLocked() {
        val lock = partialWakeLock
        partialWakeLock = null
        partialWakeLockHeld = false
        runCatching {
            if (lock?.isHeld == true) lock.release()
        }
    }

    /** Short local chime, no permission, self-releasing. */
    private fun playWakeChime() {
        Thread {
            runCatching {
                val tone = android.media.ToneGenerator(
                    android.media.AudioManager.STREAM_NOTIFICATION,
                    40
                )
                tone.startTone(
                    android.media.ToneGenerator.TONE_PROP_BEEP, 150
                )
                Thread.sleep(250)
                tone.release()
            }.onFailure { Log.w(TAG, "wake chime failed", it) }
        }.apply { isDaemon = true; start() }
    }

    private fun environment(): InvocationLogic.WakeEnvironment {
        val battery = registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val parsed = InvocationLogic.batteryPercent(level, scale)
        // Unknown battery never pauses listening.
        val percent = if (parsed >= 0) parsed else 100
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = battery?.getIntExtra(
            BatteryManager.EXTRA_PLUGGED, 0
        ) ?: 0
        // Plugged-in counts as charging even at a charge
        // limit / full (v1.5.24), so <=15% on external
        // power never pauses wake.
        val charging = InvocationLogic.isCharging(status, plugged)
        val power = getSystemService(PowerManager::class.java)
        val audio = getSystemService(AudioManager::class.java)
        return InvocationLogic.WakeEnvironment(
            userOptIn = optedIn,
            modelBundled = NovaWakeWordEngine.isModelAssetPresent(this),
            batteryPercent = percent,
            charging = charging,
            batterySaverOn = power?.isPowerSaveMode == true,
            // MODE_IN_COMMUNICATION is a call only when
            // some OTHER app owns it (v1.5.24): Nova's own
            // Bluetooth Live routing sets it too, and
            // reading that as in-call paused wake for the
            // whole session tail.
            inCall = WakeCallStateLogic.isInCall(
                audioMode = audio?.mode
                    ?: WakeCallStateLogic.MODE_NORMAL,
                ownCommunicationMode =
                    NovaAudioRouter.ownsCommunicationMode
            ),
            screenOn = power?.isInteractive == true,
            // This service IS the microphone FGS (v1.5.21):
            // screen off/locked keeps listening while it runs.
            // startForegroundCompat failure stops the service
            // before any engine start, so this is never a lie.
            foregroundServiceEnabled = true
        )
    }

    private fun buildServiceNotification(
        content: WakeNotificationLogic.Content
    ): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, "Hey Nova wake word",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Nova 'Hey Nova' sun raha hai"
                setShowBadge(false)
            }
        )
        val stopIntent = PendingIntent.getService(
            this, 41,
            Intent(this, NovaWakeWordService::class.java)
                .setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 42,
            Intent().setClassName(packageName, "com.shadow.agent.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(content.text)
            )
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .build()
    }

    /**
     * Re-post the FGS notification only when its honest
     * content actually changes (v1.5.24): listening / paused
     * with reason / error / starting.
     */
    private fun updateNotification(
        state: WakeNotificationLogic.State,
        detail: String? = null
    ) {
        if (!foregroundStarted) return
        val content = WakeNotificationLogic.content(state, detail)
        if (!WakeNotificationLogic.shouldUpdate(
                lastNotificationContent, content
            )
        ) {
            return
        }
        lastNotificationContent = content
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(
                    NOTIFICATION_ID,
                    buildServiceNotification(content)
                )
        }.onFailure { Log.w(TAG, "notification update failed", it) }
    }

    private fun startForegroundCompat(
        state: WakeNotificationLogic.State,
        detail: String? = null
    ): Boolean {
        val content = WakeNotificationLogic.content(state, detail)
        val notification = buildServiceNotification(content)
        return runCatching {
            // Microphone FGS type from API 29 (v1.5.22; was
            // 34+, leaving API 29-33 without the declared
            // type at start). Persistent ongoing notification
            // above; START_STICKY in onStartCommand.
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            lastNotificationContent = content
            true
        }.onFailure { e ->
            Log.e(TAG, "startForeground failed", e)
            WakeWordRuntime.update {
                WakeWordRuntime.error(
                    it,
                    "Wake service start fail: " +
                        (e.message ?: e.javaClass.simpleName) +
                        " (mic permission check karo)",
                    threshold
                ).copy(
                    serviceState = WakeServiceState.STOPPED
                )
            }
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "NovaWakeWord"
        @Volatile private var instance: NovaWakeWordService? = null
        /**
         * Settings test-meter pause lease (v1.5.24): stamps,
         * not a bare boolean. The test screen heartbeats
         * while it owns the mic; [WakeTestPauseLogic]
         * expires the pause after the last heartbeat, so a
         * failed start / disposed screen / missed resume
         * can never latch wake off until a restart.
         */
        @Volatile private var testPausedAtMs: Long? = null
        @Volatile private var testHeartbeatMs: Long? = null

        /** True while a test pause lease is really held. */
        val isTestPauseHeld: Boolean
            get() = WakeTestPauseLogic.isActive(
                testPausedAtMs, testHeartbeatMs,
                System.currentTimeMillis()
            )

        /**
         * Notification-Stop / emergency opt-out latch
         * (bug #16, persisted v1.5.24): set the moment Stop
         * is tapped, cleared only by an explicit Settings
         * opt-in ([start] with userInitiated=true). Persisted
         * synchronously in SharedPreferences so boot re-arm
         * and app-open auto-start respect it even if the
         * process died before the DataStore opt-out landed.
         * [stopOptOutLatched] is the in-memory mirror for
         * callers without a Context; prefer [isStopLatched].
         */
        @Volatile var stopOptOutLatched = false
            private set

        private const val PREFS_NAME = "nova_wake_service"
        private const val KEY_STOP_LATCHED = "stop_opt_out_latched"
        private const val KEY_RESTART_ATTEMPTS = "restart_attempts"
        private const val KEY_LAST_BATTERY_PROMPT =
            "last_battery_prompt_ms"
        private const val KEY_LAST_FSI_PROMPT =
            "last_full_screen_prompt_ms"

        private fun prefs(context: Context): SharedPreferences =
            context.applicationContext.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE
            )

        /** Persisted latch, synchronously committed. */
        fun persistStopLatch(context: Context, latched: Boolean) {
            stopOptOutLatched = latched
            runCatching {
                prefs(context).edit()
                    .putBoolean(KEY_STOP_LATCHED, latched)
                    .commit()
            }.onFailure {
                Log.e(TAG, "stop latch persist failed", it)
            }
        }

        /** True if Stop/emergency latched, even after death. */
        fun isStopLatched(context: Context): Boolean {
            val persisted = runCatching {
                prefs(context).getBoolean(KEY_STOP_LATCHED, false)
            }.getOrDefault(false)
            if (persisted) stopOptOutLatched = true
            return persisted || stopOptOutLatched
        }

        private fun restartAttempts(context: Context): Int =
            runCatching {
                prefs(context).getInt(KEY_RESTART_ATTEMPTS, 0)
            }.getOrDefault(0)

        fun resetRestartAttempts(context: Context) {
            runCatching {
                prefs(context).edit()
                    .putInt(KEY_RESTART_ATTEMPTS, 0)
                    .apply()
            }
        }

        /** True while the service instance is alive. */
        val isServiceRunning: Boolean get() = instance != null

        /** Settings test meter owns the mic while it runs. */
        fun pauseForTest() {
            val now = System.currentTimeMillis()
            testPausedAtMs = now
            testHeartbeatMs = now
            instance?.engine?.stop()
            instance?.engineStartedAtMs = null
        }

        /**
         * Renew the test pause lease (v1.5.24). The test
         * screen calls this every
         * [WakeTestPauseLogic.HEARTBEAT_MS] while the meter
         * runs; no heartbeat = the lease expires and wake
         * resumes on its own.
         */
        fun heartbeatTestPause() {
            if (testPausedAtMs != null) {
                testHeartbeatMs = System.currentTimeMillis()
            }
        }

        /**
         * Clear the test-meter pause WITHOUT starting or
         * refreshing the service (v1.5.24): Settings toggle
         * OFF during a test must not leave a stale pause
         * that a quick OFF->ON inherits before onDestroy.
         */
        fun clearTestPause() {
            testPausedAtMs = null
            testHeartbeatMs = null
        }

        fun resumeAfterTest(context: Context) {
            clearTestPause()
            val svc = instance
            if (svc != null) svc.requestRefresh() else start(context)
        }

        const val EXTRA_WAKE = "com.shadow.agent.extra.WAKE"
        private const val ACTION_STOP = "com.shadow.agent.action.WAKE_STOP"
        private const val CHANNEL_ID = "nova_wake_word"
        private const val WAKE_ALERT_CHANNEL_ID = "nova_wake_alert"
        private const val NOTIFICATION_ID = 1513
        private const val WAKE_ALERT_NOTIFICATION_ID = 1514
        private const val REARM_NOTIFICATION_ID = 1515
        private const val RESTART_ALARM_REQUEST = 1516
        /** Fallback re-arm if no session/overlay ever engaged;
         * collectors re-arm sooner on session end / overlay
         * dismiss / speech end. Pause guards still apply. */
        private const val REARM_DELAY_MS = 5_000L
        /** Wake-display lock on a screen-off match: 2 s max. */
        private const val WAKE_LOCK_TIMEOUT_MS = 2_000L
        /** Env-pause re-check cadence (call end etc.). */
        private const val ENV_RECHECK_MS = 15_000L
        /** Wake alert auto-expires if nobody sees it. */
        private const val WAKE_ALERT_TIMEOUT_MS = 30_000L

        /**
         * Start only from a foreground context (toggle / app
         * open) or a system re-arm broadcast (boot / package
         * replaced / retry alarm, which are FGS-start exempt;
         * a refused mic-FGS start is caught, published and
         * retried with backoff, never silent). Permission is
         * checked first: a microphone-type FGS without
         * RECORD_AUDIO throws on API 34+ and was the
         * silent-death path.
         */
        fun start(
            context: Context,
            userInitiated: Boolean = false
        ): Boolean {
            if (userInitiated) {
                // Explicit Settings opt-in beats the Stop latch.
                persistStopLatch(context, false)
                resetRestartAttempts(context)
                cancelRestartRetry(context)
            } else if (isStopLatched(context)) {
                Log.w(TAG, "start refused: Stop opt-out latched")
                return false
            }
            if (ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                WakeWordRuntime.update {
                    WakeWordRuntime.error(
                        it,
                        WakeWordRuntime.reasonFor(
                            NovaWakeWordEngine.StartResult
                                .NO_PERMISSION
                        )
                    ).copy(
                        serviceState = WakeServiceState.STOPPED
                    )
                }
                Log.w(TAG, "start refused: no RECORD_AUDIO")
                return false
            }
            val running = instance
            if (running != null) {
                // Already alive: a start request is just a
                // refresh (auto-start race, retry alarm while
                // healthy). No duplicate FGS start.
                running.requestRefresh()
                return true
            }
            return runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, NovaWakeWordService::class.java)
                )
                true
            }.onFailure { e ->
                // ForegroundServiceStartNotAllowedException /
                // mic while-in-use refusal (API 31+/34+ from
                // background/boot): publish honestly, retry
                // bounded with backoff, then tap-to-rearm.
                Log.e(TAG, "startForegroundService failed", e)
                WakeWordRuntime.update {
                    WakeWordRuntime.error(
                        it,
                        "Wake service start fail: " +
                            (e.message
                                ?: e.javaClass.simpleName)
                    ).copy(
                        serviceState = WakeServiceState.STOPPED
                    )
                }
                if (!userInitiated) {
                    scheduleRestartRetry(
                        context, "start refused: " +
                            e.javaClass.simpleName
                    )
                }
            }.getOrDefault(false)
        }

        /**
         * Bounded inexact-alarm re-arm (v1.5.24): survives
         * process death (boot failure, onTaskRemoved kill,
         * sticky-restart failure, watchdog give-up). The
         * alarm fires [NovaWakeBootReceiver], which re-checks
         * opt-in + mic permission + latch before starting.
         * After [WakeRestartBackoff.MAX_ATTEMPTS] it posts a
         * tap-to-open notification instead of retrying
         * forever. Inexact + allow-while-idle: no exact-alarm
         * permission, battery-sane.
         */
        fun scheduleRestartRetry(context: Context, why: String) {
            if (isStopLatched(context)) return
            val attempts = restartAttempts(context)
            if (!WakeRestartBackoff.shouldRetry(attempts)) {
                Log.w(TAG, "restart retry exhausted ($why)")
                postRearmNotification(
                    context,
                    "Wake word baar-baar start nahi ho paya. " +
                        "Nova kholne par dobara try hoga."
                )
                return
            }
            val attempt = attempts + 1
            runCatching {
                prefs(context).edit()
                    .putInt(KEY_RESTART_ATTEMPTS, attempt)
                    .commit()
            }
            val delayMs = WakeRestartBackoff
                .delayForAttempt(attempt)
            val pending = PendingIntent.getBroadcast(
                context.applicationContext,
                RESTART_ALARM_REQUEST,
                Intent(
                    context.applicationContext,
                    NovaWakeBootReceiver::class.java
                ).setAction(WakeBootLogic.ACTION_RESTART_RETRY),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
            val alarm = context.getSystemService(
                AlarmManager::class.java
            )
            runCatching {
                alarm?.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + delayMs,
                    pending
                )
                Log.i(
                    TAG,
                    "restart retry #$attempt in ${delayMs}ms ($why)"
                )
            }.onFailure {
                Log.e(TAG, "restart alarm failed", it)
            }
        }

        fun cancelRestartRetry(context: Context) {
            runCatching {
                val pending = PendingIntent.getBroadcast(
                    context.applicationContext,
                    RESTART_ALARM_REQUEST,
                    Intent(
                        context.applicationContext,
                        NovaWakeBootReceiver::class.java
                    ).setAction(WakeBootLogic.ACTION_RESTART_RETRY),
                    PendingIntent.FLAG_NO_CREATE or
                        PendingIntent.FLAG_IMMUTABLE
                )
                if (pending != null) {
                    context.getSystemService(AlarmManager::class.java)
                        ?.cancel(pending)
                    pending.cancel()
                }
            }
        }

        /**
         * Honest tap-to-rearm notification when automatic
         * re-arm is exhausted/blocked (v1.5.24). Tapping
         * opens Nova, whose auto-start retries in the
         * foreground where mic-FGS start is legal.
         */
        fun postRearmNotification(context: Context, text: String) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val manager = context.getSystemService(
                NotificationManager::class.java
            ) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    WAKE_ALERT_CHANNEL_ID, "Hey Nova wake alert",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description =
                        "Hey Nova sunne par Nova kholta hai"
                    setShowBadge(false)
                }
            )
            val openIntent = PendingIntent.getActivity(
                context, 44,
                Intent().setClassName(
                    context.packageName,
                    "com.shadow.agent.MainActivity"
                ).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
            runCatching {
                manager.notify(
                    REARM_NOTIFICATION_ID,
                    NotificationCompat.Builder(
                        context, WAKE_ALERT_CHANNEL_ID
                    )
                        .setSmallIcon(
                            android.R.drawable.ic_btn_speak_now
                        )
                        .setContentTitle(
                            "\"Hey Nova\" wake word band hai"
                        )
                        .setContentText(text)
                        .setStyle(
                            NotificationCompat.BigTextStyle()
                                .bigText(text)
                        )
                        .setContentIntent(openIntent)
                        .setPriority(
                            NotificationCompat.PRIORITY_HIGH
                        )
                        .setAutoCancel(true)
                        .build()
                )
            }.onFailure { Log.w(TAG, "rearm notify failed", it) }
        }

        /** True when OEM battery optimization will not kill us. */
        fun isBatteryWhitelisted(context: Context): Boolean =
            runCatching {
                context.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(
                        context.packageName
                    ) == true
            }.getOrDefault(false)

        fun batteryWhitelistIntent(context: Context): Intent =
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}")
            )

        /** Android 14+ full-screen-intent grant state. */
        fun canUseFullScreenIntent(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 34) return true
            return runCatching {
                context.getSystemService(
                    NotificationManager::class.java
                )?.canUseFullScreenIntent() == true
            }.getOrDefault(false)
        }

        fun fullScreenIntentSettingsIntent(
            context: Context
        ): Intent = Intent(
            Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
            Uri.parse("package:${context.packageName}")
        )

        /**
         * Wake opt-in permission prompts (v1.5.24), activity
         * side: battery whitelist, then Android 14
         * full-screen-intent grant — one dialog at a time,
         * throttled by [WakePromptLogic]. Call from a
         * foreground Activity at wake opt-in (Settings toggle
         * ON is the ideal moment) and/or app-open auto-start.
         * Returns the prompt actually shown.
         */
        fun maybePromptWakePermissions(
            activity: android.app.Activity
        ): WakePromptLogic.Prompt {
            val store = prefs(activity)
            val now = System.currentTimeMillis()
            val prompt = WakePromptLogic.decide(
                sdkInt = Build.VERSION.SDK_INT,
                batteryWhitelisted = isBatteryWhitelisted(activity),
                canUseFullScreenIntent =
                    canUseFullScreenIntent(activity),
                lastBatteryPromptMs = store.getLong(
                    KEY_LAST_BATTERY_PROMPT, 0L
                ),
                lastFullScreenPromptMs = store.getLong(
                    KEY_LAST_FSI_PROMPT, 0L
                ),
                nowMs = now
            )
            val intent = when (prompt) {
                WakePromptLogic.Prompt.BATTERY_WHITELIST ->
                    batteryWhitelistIntent(activity)
                WakePromptLogic.Prompt.FULL_SCREEN ->
                    fullScreenIntentSettingsIntent(activity)
                WakePromptLogic.Prompt.NONE -> return prompt
            }
            val key = if (prompt ==
                WakePromptLogic.Prompt.BATTERY_WHITELIST
            ) {
                KEY_LAST_BATTERY_PROMPT
            } else {
                KEY_LAST_FSI_PROMPT
            }
            // Stamp before launching so a refused dialog is
            // still throttled, never a nag loop.
            runCatching {
                store.edit().putLong(key, now).commit()
            }
            return runCatching {
                activity.startActivity(intent)
                prompt
            }.onFailure {
                Log.w(TAG, "wake permission prompt failed", it)
            }.getOrDefault(WakePromptLogic.Prompt.NONE)
        }

        /**
         * Re-arm listening after a sleep command's cooldown
         * (v1.5.19): only when the user still has wake word
         * opted in — checked by the caller against prefs, and
         * the service/engine guards re-check everything else.
         * No overlay is shown here; listening just resumes.
         */
        fun rearmAfterSleep(context: Context) {
            if (isStopLatched(context)) return
            val svc = instance
            if (svc != null) {
                // Sleep re-arm clears BOTH speaking mirrors
                // + the echo stamp (v1.5.24): a stuck TTS
                // mirror kept wake paused after "nova so
                // jao" even though TTS was stopped.
                svc.echoTracker.clearForSleepRearm()
                svc.requestRefresh()
            } else {
                start(context)
            }
        }

        /**
         * 1-tap Restart Wake Word Service (Settings
         * diagnostics, v1.5.22): clears test-pause + stuck
         * pause mirrors, stops the engine (generation-safe),
         * and re-runs the full guard/start path. Starts the
         * service if it is not running. Caller has already
         * confirmed opt-in; guards re-check everything.
         * v1.5.24: an explicit diagnostics tap also clears
         * the persisted Stop latch + retry budget (emergency
         * stop clears opt-in itself, so this cannot undo it
         * while opted out) and runs off the main thread.
         */
        fun restart(context: Context): Boolean {
            clearTestPause()
            persistStopLatch(context, false)
            resetRestartAttempts(context)
            cancelRestartRetry(context)
            val svc = instance
            if (svc == null) return start(context)
            svc.watchdogRestarts.set(0)
            svc.micBusyAttempts.set(0)
            svc.micBusyRetryAtMs = null
            svc.stoppingIntentionally = false
            svc.refreshScope.launch {
                svc.engine?.stop()
                svc.engineStartedAtMs = null
                svc.sessionActive = false
                svc.sessionSinceMs = null
                svc.echoTracker.clearForSleepRearm()
                // Real held-token check (v1.5.24), not
                // false: a restart must not un-pause wake
                // over an overlay that is really up.
                svc.overlayVisible =
                    OverlayVisibility.isAnyHeld()
                svc.orbLaunchBlocked = false
                svc.pendingWakeMic.clear()
                svc.requestRefresh()
            }
            return true
        }

        /**
         * Plain stop (Settings toggle OFF already persisted
         * opt-in=false; the kill switch uses emergencyStop).
         * v1.5.24: also latches + cancels retries so nothing
         * re-arms until an explicit Settings ON. Does NOT
         * clear opt-in — that is [emergencyStop]'s job.
         */
        fun stop(context: Context) {
            persistStopLatch(context, true)
            cancelRestartRetry(context)
            instance?.stoppingIntentionally = true
            instance?.pendingWakeMic?.clear()
            instance?.releasePartialWakeLock()
            runCatching {
                context.stopService(
                    Intent(context, NovaWakeWordService::class.java)
                )
            }
        }

        /**
         * Emergency stop (v1.5.24): latch persisted, retries
         * cancelled, engine stopped, service stopped AND
         * wake opt-in cleared in prefs — wake stays off
         * across boot/app-open until the user explicitly
         * turns it on again in Settings. The double
         * Volume-Down kill switch in ShadowApplication calls
         * this (not [stop]).
         */
        fun emergencyStop(context: Context) {
            persistStopLatch(context, true)
            cancelRestartRetry(context)
            val svc = instance
            svc?.stoppingIntentionally = true
            svc?.optedIn = false
            svc?.pendingWakeMic?.clear()
            svc?.releasePartialWakeLock()
            WakeWordRuntime.update {
                WakeWordRuntime.stopped(
                    it,
                    "Emergency stop — wake word band hai " +
                        "(Settings se ON karo)"
                )
            }
            val app = context.applicationContext
                as? ShadowApplication
            if (app != null) {
                app.container.applicationScope.launch {
                    runCatching {
                        app.container.preferencesStore
                            .setWakeWordOptIn(false)
                    }.onFailure {
                        Log.e(
                            TAG,
                            "emergency opt-out persist failed",
                            it
                        )
                    }
                }
            }
            runCatching {
                context.stopService(
                    Intent(context, NovaWakeWordService::class.java)
                )
            }
        }
    }
}
