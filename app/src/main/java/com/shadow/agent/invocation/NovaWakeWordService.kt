package com.shadow.agent.invocation

import android.app.Notification
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import com.shadow.agent.ShadowApplication
import com.shadow.agent.core.ThermalLogic
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.overlay.OverlayVisibility
import com.shadow.agent.safety.InternalLaunchTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Foreground service hosting the "Hey Nova" wake-word engine
 * (v1.5.13, model trained locally from the user's own voice).
 *
 * Started only on explicit opt-in (Settings toggle / app open
 * with opt-in already on). The engine itself re-checks every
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
 * flows, read-only here), for 800 ms after she stops (echo
 * cooldown, v1.5.21), or while an external overlay is visible
 * ([OverlayVisibility.visible]). Collectors resume listening
 * automatically when every pause reason clears — including
 * session end and sleep-command re-arm.
 *
 * Dispatch (v1.5.21, [WakeDispatchLogic]): MainActivity
 * foreground -> Live session in Home, no external overlay;
 * background/other app -> compact Mini Orb overlay. Screen
 * off/locked keeps listening while this microphone FGS runs;
 * on a match only, a 2 s ACQUIRE_CAUSES_WAKEUP lock turns the
 * display on for the overlay. Battery/saver/call guards still
 * pause listening in every state.
 */
class NovaWakeWordService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var engine: NovaWakeWordEngine? = null
    @Volatile private var optedIn = false
    @Volatile private var thermalPaused = false
    @Volatile private var threshold = WakeWordConstants.THRESHOLD
    /** User's hardware AEC/NS preference, for the wake mic. */
    @Volatile private var audioPreProcessingEnabled = true
    /** Soft Voice Boost preset (v1.5.19), mirrored from prefs. */
    @Volatile private var softVoiceBoost = SoftVoiceBoost.DEFAULT
    // Hard-pause inputs (v1.5.18), fed by existing state flows.
    @Volatile private var sessionActive = false
    @Volatile private var liveSpeaking = false
    @Volatile private var ttsSpeaking = false
    @Volatile private var overlayVisible = false
    @Volatile private var speechEndedAtMs: Long? = null
    /** Invalidates stale echo-cooldown resume timers. */
    @Volatile private var echoToken = 0
    /** Level-publish throttle (100 ms frames, 250 ms UI). */
    @Volatile private var lastLevelPublishMs = 0L
    @Volatile private var lastGateOpen = false
    /** Wake heard: start Live mic once CONNECTED (bug #10). */
    @Volatile private var pendingWakeMicStart = false
    /** Authoritative Live state name for flag reconcile. */
    @Volatile private var sessionStateName = "DISCONNECTED"
    @Volatile private var connectingSinceMs: Long? = null

    private val envReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshEngine()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Fresh service = fresh pause flags (v1.5.22): a
        // restart must never inherit a stuck session/speaking/
        // overlay/test pause from the previous instance.
        testPaused = false
        sessionActive = false
        liveSpeaking = false
        ttsSpeaking = false
        overlayVisible = false
        speechEndedAtMs = null
        pendingWakeMicStart = false
        sessionStateName = "DISCONNECTED"
        connectingSinceMs = null
        WakeWordRuntime.update {
            it.copy(
                serviceState = WakeServiceState.RUNNING,
                micCaptureActive = false
            )
        }
        if (!startForegroundCompat()) {
            // e.g. mic-type FGS without RECORD_AUDIO (API 34+):
            // surface the exact reason, never die silently.
            stopSelf()
            return
        }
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
        }
        registerReceiver(envReceiver, filter)
        val app = application as ShadowApplication
        scope.launch {
            app.container.preferencesStore.preferences.collect { prefs ->
                optedIn = prefs.wakeWordOptIn
                threshold = prefs.wakeThreshold
                audioPreProcessingEnabled =
                    prefs.audioPreProcessingEnabled
                softVoiceBoost = prefs.softVoiceBoost
                engine?.threshold = threshold
                engine?.echoCancelerEnabled =
                    audioPreProcessingEnabled
                engine?.softVoiceBoost = softVoiceBoost
                if (!optedIn) {
                    WakeWordRuntime.update {
                        WakeWordRuntime.stopped(
                            it,
                            "Wake word band hai (Settings se ON karo)",
                            threshold
                        )
                    }
                    stopSelf()
                } else {
                    refreshEngine()
                }
            }
        }
        scope.launch {
            app.thermalGuard.tier.collect { tier ->
                thermalPaused = ThermalLogic.policyFor(tier).pauseWakeWord
                refreshEngine()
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
                    // Bug #10: wake trigger queued the mic;
                    // session connected -> startMic() now,
                    // not just an animated orb.
                    if (state == ConnectionState.CONNECTED &&
                        pendingWakeMicStart
                    ) {
                        pendingWakeMicStart = false
                        if (ContextCompat.checkSelfPermission(
                                this@NovaWakeWordService,
                                Manifest.permission.RECORD_AUDIO
                            ) ==
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            val started = app.container
                                .geminiLiveClient.startMic()
                            Log.i(TAG, "wake startMic=$started")
                        }
                    }
                    if (state == ConnectionState.ERROR ||
                        state ==
                            ConnectionState.DISCONNECTED
                    ) {
                        // Live error/end: clear stuck flags so
                        // wake re-arms (echo tail still runs
                        // from speechEndedAtMs if she spoke).
                        if (liveSpeaking) {
                            speechEndedAtMs =
                                System.currentTimeMillis()
                        }
                        liveSpeaking = false
                        pendingWakeMicStart = false
                    }
                    refreshEngine()
                }
        }
        scope.launch {
            app.container.audioEngine.isSpeaking.collect { speaking ->
                val wasSpeaking = isSpeaking()
                liveSpeaking = speaking
                if (speaking) unstickLiveSpeaking(app)
                onSpeakingChanged(wasSpeaking)
            }
        }
        scope.launch {
            app.container.offlineTts.isSpeaking.collect { speaking ->
                val wasSpeaking = isSpeaking()
                ttsSpeaking = speaking
                onSpeakingChanged(wasSpeaking)
            }
        }
        scope.launch {
            OverlayVisibility.visible.collect { visible ->
                overlayVisible = visible
                refreshEngine()
            }
        }
    }

    private fun isSpeaking(): Boolean = liveSpeaking || ttsSpeaking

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
     * Speaking edge handling: start = hard-pause now; end =
     * stamp the echo cooldown and schedule the resume check
     * 800 ms later (token-guarded against newer speech).
     */
    private fun onSpeakingChanged(wasSpeaking: Boolean) {
        val nowSpeaking = isSpeaking()
        if (!wasSpeaking && nowSpeaking) {
            echoToken++
            speechEndedAtMs = null
        } else if (wasSpeaking && !nowSpeaking) {
            speechEndedAtMs = System.currentTimeMillis()
            val token = ++echoToken
            scope.launch {
                delay(WakeWordConstants.ECHO_COOLDOWN_MS + 50L)
                if (token == echoToken) refreshEngine()
            }
        }
        refreshEngine()
    }

    private fun pauseReason(): WakePauseLogic.Reason {
        // Reconcile mirrored flags against authoritative
        // state first (v1.5.22): Live ERROR/DISCONNECTED, a
        // stale CONNECTING, or a leaked overlay flag must
        // never pause wake forever.
        val flags = WakePauseRecoveryLogic.reconcile(
            sessionStateName = sessionStateName,
            connectingSinceMs = connectingSinceMs,
            liveSpeaking = liveSpeaking,
            overlayVisible = overlayVisible,
            overlayTokenHeld = OverlayVisibility.visible.value,
            nowMs = System.currentTimeMillis()
        )
        sessionActive = flags.sessionActive
        liveSpeaking = flags.liveSpeaking
        overlayVisible = flags.overlayVisible
        return WakePauseLogic.reason(
            sessionActive = sessionActive,
            speaking = isSpeaking(),
            overlayVisible = overlayVisible,
            nowMs = System.currentTimeMillis(),
            speechEndedAtMs = speechEndedAtMs
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // Notification Stop = opt out (bug #16): latch
            // FIRST so MainActivity auto-start cannot re-arm,
            // persist on the APPLICATION scope (this service's
            // scope is cancelled in onDestroy — the old code
            // cancelled the write before it landed), and only
            // stopSelf after the opt-out is durable.
            stopOptOutLatched = true
            optedIn = false
            pendingWakeMicStart = false
            engine?.stop()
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
                }.onSuccess {
                    // Prefs now say OFF; latch can clear.
                    stopOptOutLatched = false
                }.onFailure {
                    Log.e(TAG, "wake opt-out persist failed", it)
                    // Keep the latch: Stop must stay stopped.
                }
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (!startForegroundCompat()) {
            stopSelf()
            return START_NOT_STICKY
        }
        refreshEngine()
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        runCatching { unregisterReceiver(envReceiver) }
        engine?.destroy()
        engine = null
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
        super.onDestroy()
    }

    @Synchronized
    private fun refreshEngine() {
        if (testPaused) {
            engine?.stop()
            WakeWordRuntime.update {
                WakeWordRuntime.paused(
                    it, "Wake word test chal raha hai", threshold
                )
            }
            return
        }
        if (!optedIn) {
            engine?.stop()
            return
        }
        if (thermalPaused) {
            engine?.stop()
            WakeWordRuntime.update {
                WakeWordRuntime.paused(
                    it,
                    "Phone garam hai — wake word pause hai",
                    threshold
                )
            }
            return
        }
        // Hard-pause (v1.5.18): live session / Nova speaking /
        // 800 ms echo tail / overlay visible. Engine stopped
        // = mic released, so her own voice cannot re-trigger
        // wake and the mic never contends with Live. The
        // collectors above call refreshEngine() again the
        // moment every reason clears.
        val pause = pauseReason()
        if (pause != WakePauseLogic.Reason.NONE) {
            engine?.stop()
            WakeWordRuntime.update {
                WakeWordRuntime.paused(
                    it, WakePauseLogic.statusText(pause),
                    threshold
                )
            }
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
            WakeWordRuntime.update {
                WakeWordRuntime.paused(
                    it,
                    WakeWordRuntime.reasonFor(
                        NovaWakeWordEngine.StartResult.NOT_READY,
                        decision
                    ),
                    threshold
                )
            }
            return
        }
        val current = engine ?: NovaWakeWordEngine(
            applicationContext,
            onLevel = { level ->
                val now = System.currentTimeMillis()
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
                                WakeServiceState.RUNNING
                        )
                    }
                }
            },
            // Per-frame race guard inside the engine, on top
            // of the hard stop above.
            externalPauseCheck = { pauseReason() }
        ) { trailingPcm -> onWake(trailingPcm) }
            .also { engine = it }
        current.threshold = threshold
        current.echoCancelerEnabled = audioPreProcessingEnabled
        current.softVoiceBoost = softVoiceBoost
        if (current.isRunning) {
            WakeWordRuntime.update {
                WakeWordRuntime.listening(
                    it, current.currentAudioSource, threshold
                )
            }
            return
        }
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
        WakeWordRuntime.update {
            when (result) {
                NovaWakeWordEngine.StartResult.STARTED,
                NovaWakeWordEngine.StartResult
                    .ALREADY_RUNNING ->
                    WakeWordRuntime.listening(
                        it, current.currentAudioSource,
                        threshold
                    )
                NovaWakeWordEngine.StartResult.MODEL_MISSING,
                NovaWakeWordEngine.StartResult.MODEL_INVALID ->
                    WakeWordRuntime.error(
                        it, startReason, threshold,
                        modelError = true
                    )
                NovaWakeWordEngine.StartResult.NOT_READY ->
                    WakeWordRuntime.paused(
                        it, startReason, threshold
                    )
                else -> WakeWordRuntime.error(
                    it, startReason, threshold
                )
            }
        }
        if (result == NovaWakeWordEngine.StartResult.MODEL_MISSING ||
            result == NovaWakeWordEngine.StartResult.MODEL_INVALID ||
            result == NovaWakeWordEngine.StartResult.NO_PERMISSION
        ) {
            // Nothing to wait for: stop instead of idling.
            // Reason stays published for Home/Settings.
            stopSelf()
        }
        // NOT_READY / MIC_FAILED: stay foreground, envReceiver
        // and next app-open retry on change.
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
     */
    private fun onWake(trailingPcm: ShortArray) {
        // Wake word is the way out of sleep standby (v1.5.19).
        NovaStandby.exit()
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
        // Dispatch (v1.5.21): foreground Nova -> Home + Live,
        // NO external overlay over herself; background/other
        // app (incl. screen off/locked) -> compact Mini Orb.
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        val decision = WakeDispatchLogic.decide(
            mainActivityForeground =
                OverlayVisibility.mainActivityForeground.value,
            screenOn = power?.isInteractive == true,
            deviceLocked = keyguard?.isKeyguardLocked == true
        )
        Log.i(TAG, "wake dispatch=$decision")
        if (decision.acquireWakeLock) {
            acquireWakeScreenLock()
        }
        if (decision.startLiveInHome) {
            // MainActivity routes to Home; session AND mic
            // start here (bug #10: connect alone left the orb
            // animated with no mic). Already CONNECTED ->
            // startMic now; CONNECTING/new -> pending flag,
            // the connectionState collector starts the mic
            // the moment setup completes.
            WakeDispatch.requestHomeLive()
            if (container.apiKeyStore.hasApiKey()) {
                pendingWakeMicStart = true
                container.connectLive()
                if (container.geminiLiveClient
                        .connectionState.value ==
                    ConnectionState.CONNECTED &&
                    ContextCompat.checkSelfPermission(
                        this, Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    pendingWakeMicStart = false
                    val started = container.geminiLiveClient
                        .startMic()
                    Log.i(TAG, "wake fg startMic=$started")
                }
            }
        } else {
            // Start the session from the service too, so it
            // still connects if the OS blocks the background
            // activity launch; the orb then only adds the mic
            // (connect is a no-op while connecting/connected).
            if (container.apiKeyStore.hasApiKey()) {
                container.connectLive()
            }
            val intent = Intent(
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
                .putExtra(
                    InternalLaunchTokens.EXTRA_TOKEN,
                    InternalLaunchTokens.mint()
                )
            runCatching { startActivity(intent) }
                .onFailure {
                    Log.w(TAG, "compact overlay launch failed", it)
                }
        }
        // Re-arm listening after the orb session; prefs/thermal
        // collectors also refresh, this covers the common path.
        scope.launch {
            kotlinx.coroutines.delay(REARM_DELAY_MS)
            val stillIn = runCatching {
                (application as ShadowApplication).container
                    .preferencesStore.preferences.first().wakeWordOptIn
            }.getOrDefault(false)
            optedIn = stillIn
            refreshEngine()
        }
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
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val power = getSystemService(PowerManager::class.java)
        val audio = getSystemService(AudioManager::class.java)
        return InvocationLogic.WakeEnvironment(
            userOptIn = optedIn,
            modelBundled = NovaWakeWordEngine.isModelAssetPresent(this),
            batteryPercent = percent,
            charging = charging,
            batterySaverOn = power?.isPowerSaveMode == true,
            inCall = audio?.mode == AudioManager.MODE_IN_CALL ||
                audio?.mode == AudioManager.MODE_IN_COMMUNICATION,
            screenOn = power?.isInteractive == true,
            // This service IS the microphone FGS (v1.5.21):
            // screen off/locked keeps listening while it runs.
            // startForegroundCompat failure stops the service
            // before any engine start, so this is never a lie.
            foregroundServiceEnabled = true
        )
    }

    private fun startForegroundCompat(): Boolean {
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
        val notification: Notification =
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("\"Hey Nova\" sun raha hai")
                .setContentText("Bolne par Nova khul jayega. Band karne ke liye Stop dabao.")
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
                .build()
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
        @Volatile private var testPaused = false
        /**
         * Notification-Stop opt-out latch (bug #16): set the
         * moment Stop is tapped, cleared only after the
         * opt-out persist lands or the user opts in again
         * from Settings. Auto-start/re-arm respect it.
         */
        @Volatile var stopOptOutLatched = false
            private set

        /** True while the service instance is alive. */
        val isServiceRunning: Boolean get() = instance != null

        /** Settings test meter owns the mic while it runs. */
        fun pauseForTest() {
            testPaused = true
            instance?.engine?.stop()
        }

        fun resumeAfterTest(context: Context) {
            testPaused = false
            val svc = instance
            if (svc != null) svc.refreshEngine() else start(context)
        }

        const val EXTRA_WAKE = "com.shadow.agent.extra.WAKE"
        private const val ACTION_STOP = "com.shadow.agent.action.WAKE_STOP"
        private const val CHANNEL_ID = "nova_wake_word"
        private const val NOTIFICATION_ID = 1513
        /** Fallback re-arm if no session/overlay ever engaged;
         * collectors re-arm sooner on session end / overlay
         * dismiss / speech end. Pause guards still apply. */
        private const val REARM_DELAY_MS = 5_000L
        /** Wake-display lock on a screen-off match: 2 s max. */
        private const val WAKE_LOCK_TIMEOUT_MS = 2_000L

        /**
         * Start only from a foreground context (toggle / app
         * open). Permission is checked first: a microphone-type
         * FGS without RECORD_AUDIO throws on API 34+ and was
         * the silent-death path. Failure reason is published.
         */
        fun start(
            context: Context,
            userInitiated: Boolean = false
        ): Boolean {
            if (userInitiated) {
                // Explicit Settings opt-in beats the Stop latch.
                stopOptOutLatched = false
            } else if (stopOptOutLatched) {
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
            return runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, NovaWakeWordService::class.java)
                )
                true
            }.onFailure { e ->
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
            }.getOrDefault(false)
        }

        /**
         * Re-arm listening after a sleep command's cooldown
         * (v1.5.19): only when the user still has wake word
         * opted in — checked by the caller against prefs, and
         * the service/engine guards re-check everything else.
         * No overlay is shown here; listening just resumes.
         */
        fun rearmAfterSleep(context: Context) {
            if (stopOptOutLatched) return
            val svc = instance
            if (svc != null) {
                // Sleep re-arm clears stale pause mirrors;
                // collectors re-feed the authoritative state.
                svc.liveSpeaking = false
                svc.speechEndedAtMs = null
                svc.refreshEngine()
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
         */
        fun restart(context: Context): Boolean {
            testPaused = false
            val svc = instance
            if (svc == null) return start(context)
            svc.engine?.stop()
            svc.sessionActive = false
            svc.liveSpeaking = false
            svc.ttsSpeaking = false
            svc.overlayVisible = false
            svc.speechEndedAtMs = null
            svc.pendingWakeMicStart = false
            svc.refreshEngine()
            return true
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(
                    Intent(context, NovaWakeWordService::class.java)
                )
            }
        }
    }
}
