package com.shadow.agent

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.shadow.agent.accessibility.AppLauncherResolver
import com.shadow.agent.accessibility.ShadowAccessibilityService
import com.shadow.agent.accessibility.UiTreeSerializer
import com.shadow.agent.core.PreferencesStore
import com.shadow.agent.live.ApiKeyStore
import com.shadow.agent.live.AudioEngine
import com.shadow.agent.live.GeminiLiveClient
import com.shadow.agent.live.ToolExecutor
import com.shadow.agent.offline.LocalCommandRouter
import com.shadow.agent.offline.NetworkMonitor
import com.shadow.agent.live.NovaAudioRouter
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.shortcuts.NovaShortcuts
import com.shadow.agent.update.AppUpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Process entry point for Shadow v1.1.0 (Gemini Live).
 *
 * Owns the manual dependency container and wires the hardware kill
 * switch (double Volume-Down) to disconnect the Live session.
 */
class ShadowApplication : Application() {

    private val containerDelegate = lazy { AppContainer(this) }
    val container: AppContainer by containerDelegate

    /**
     * Thermal/memory adaptive throttler (v1.5.11): event-driven
     * PowerManager thermal listener (API 29+) + onTrimMemory,
     * zero polling. Lives on the Application (not the container)
     * so the accessibility service and camera sheet can read the
     * policy without forcing container creation.
     */
    val thermalGuard:
        com.shadow.agent.core.NovaThermalMemoryGuard by lazy {
        com.shadow.agent.core.NovaThermalMemoryGuard(this, onTrimAction = { action ->
            applyTrimAction(action)
        })
    }

    override fun onCreate() {
        super.onCreate()
        // Thermal listener registration is cheap and event-only;
        // below API 29 the guard stays NORMAL.
        thermalGuard.start()
        // Zero-telemetry crash ring (v1.5.8): local only,
        // chains to the previous handler.
        com.shadow.agent.diagnostics.CrashRing.install(this)
        // Dynamic launcher shortcuts (v1.5.5): <=4, best-effort.
        NovaShortcuts.pushDynamic(this)
        ShadowAccessibilityService.killSwitchCallback = {
            // Double Volume-Down: emergency stop + disconnect.
            container.toolExecutor.emergencyStop()
            // Offline TTS stops instantly too (v1.5.10).
            container.stopOfflineTtsIfCreated()
            // Offline STT push-to-talk aborts too (v1.5.11).
            container.stopOfflineSttIfCreated()
            // Pomodoro stops + DND restores too (v1.5.12), with
            // an eyes-free reject haptic cue when Nova is on
            // screen (no VIBRATE permission involved).
            container.stopPomodoroIfCreated()
            // Wake-word listening stops too (v1.5.13);
            // emergency stop (v1.5.24) also clears the
            // wake opt-in, so the kill switch is not undone
            // by the next app open / boot re-arm.
            com.shadow.agent.invocation.NovaWakeWordService
                .emergencyStop(this)
            com.shadow.agent.core.NovaHapticsController
                .emergencyStop()
            container.geminiLiveClient.disconnect()
        }
    }

    /**
     * Memory pressure (v1.5.11): OS-pushed, never polled.
     * UI_HIDDEN+ flushes volatile RAM caches (OCR frame holder,
     * accessibility snapshot index; PDF display bitmap via the
     * guard's trimEvents flow in PdfStudySection). BACKGROUND+
     * also trims the study-notes RAM ring to the latest turns.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        thermalGuard.handleTrimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        thermalGuard.handleTrimMemory(
            android.content.ComponentCallbacks2
                .TRIM_MEMORY_COMPLETE
        )
    }

    private fun applyTrimAction(
        action: com.shadow.agent.core.TrimAction
    ) {
        if (action ==
            com.shadow.agent.core.TrimAction.NONE
        ) return
        com.shadow.agent.ocr.OcrFrameHolder.clear()
        ShadowAccessibilityService.instance
            ?.indexedCache?.clear()
        if (action == com.shadow.agent.core.TrimAction
                .TRIM_NOTES_AND_FLUSH &&
            containerDelegate.isInitialized()
        ) {
            container.studyNotesBuffer.trimTo(
                com.shadow.agent.study
                    .StudySessionTranscriptBuffer.TRIMMED_TURNS
            )
        }
    }
}

private val Context.settingsDataStore: DataStore<Preferences> by
    preferencesDataStore(
        name = "shadow_settings",
        // Corruption recovery (v1.5.24): a damaged file is
        // replaced with empty preferences (defaults, wake
        // OFF) instead of crashing every collector and
        // blocking all future writes.
        corruptionHandler = ReplaceFileCorruptionHandler {
            emptyPreferences()
        }
    )

/**
 * Manual dependency container — plain Kotlin, no code generation, so
 * the object graph stays visible and auditable.
 */
class AppContainer(application: ShadowApplication) {

    val appContext: Context = application.applicationContext

    val settingsDataStore: DataStore<Preferences> = appContext.settingsDataStore

    val applicationScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val preferencesStore: PreferencesStore by lazy {
        PreferencesStore(settingsDataStore)
    }

    /** Encrypted store for the user's own Gemini API key. */
    val apiKeyStore: ApiKeyStore by lazy { ApiKeyStore(appContext) }

    val uiTreeSerializer: UiTreeSerializer by lazy { UiTreeSerializer() }

    val appLauncherResolver: AppLauncherResolver by lazy {
        AppLauncherResolver(appContext)
    }

    /** Deterministic pre-action safety check. */
    val safetyGate: SafetyGate by lazy { SafetyGate() }

    /** Whether the accessibility service is currently connected. */
    val accessibilityConnected = ShadowAccessibilityService.isConnected

    @Volatile
    private var safetyStrictMode: Boolean = true

    /** Opt-in biometric lock (v1.5.6), mirrored from DataStore. */
    @Volatile
    var biometricLockEnabled: Boolean = false
        private set

    /** Hardware AEC/NS toggle (v1.5.9), mirrored from DataStore. */
    @Volatile
    var audioPreProcessingEnabled: Boolean = true
        private set

    /** Per-app language (v1.5.8), mirrored for offline TTS. */
    @Volatile
    var currentLanguage:
        com.shadow.agent.language.NovaLanguage =
        com.shadow.agent.language.NovaLanguage.DEFAULT
        private set

    /**
     * Persona settings mirror (v1.5.23), synced from
     * DataStore; StateFlow drives GF pill / warm accent UI.
     */
    private val _personaSettings =
        kotlinx.coroutines.flow.MutableStateFlow(
            com.shadow.agent.persona.PersonaSettings()
        )
    val personaSettings:
        kotlinx.coroutines.flow.StateFlow<
            com.shadow.agent.persona.PersonaSettings> =
        _personaSettings

    val personaMode:
        com.shadow.agent.persona.NovaPersonaMode
        get() = _personaSettings.value.mode

    /**
     * Active persona mode as its own StateFlow (v1.5.27):
     * Home UI, chat thread and the GF badge observe this;
     * it flips the moment a switch persists, before the
     * Live reconnect finishes.
     */
    private val _personaModeFlow =
        kotlinx.coroutines.flow.MutableStateFlow(
            com.shadow.agent.persona.NovaPersonaMode.NORMAL
        )
    val personaModeFlow:
        kotlinx.coroutines.flow.StateFlow<
            com.shadow.agent.persona.NovaPersonaMode> =
        _personaModeFlow

    /** Serializes persona switches (v1.5.27). */
    private val personaSwitchMutex = Mutex()

    /**
     * Offline TTS fallback (v1.5.10): speaks LocalCommandRouter
     * confirmations and the Audio Flashcard Quiz with zero
     * quota. Declared before init so the prefs collector below
     * can safely check isInitialized; TextToSpeech itself only
     * initialises on the first utterance.
     */
    private val offlineTtsDelegate = lazy {
        com.shadow.agent.tts.NovaOfflineTtsEngine(appContext) {
            currentLanguage
        }
    }
    val offlineTts: com.shadow.agent.tts.NovaOfflineTtsEngine
        by offlineTtsDelegate

    /** Emergency/barge-in stop without creating the engine. */
    fun stopOfflineTtsIfCreated() {
        if (offlineTtsDelegate.isInitialized()) offlineTts.stop()
    }

    /** Thermal/memory guard (v1.5.11), owned by Application. */
    val thermalGuard:
        com.shadow.agent.core.NovaThermalMemoryGuard =
        application.thermalGuard

    /**
     * Offline STT fallback (v1.5.11): single-utterance
     * push-to-talk ONLY when offline/disconnected (or no API
     * key), transcript -> LocalCommandRouter -> offline TTS.
     * SpeechRecognizer itself is created per utterance and
     * destroyed deterministically; nothing runs in background.
     */
    private val offlineSttDelegate = lazy {
        com.shadow.agent.offline.NovaOfflineSttEngine(
            appContext,
            languageProvider = { currentLanguage }
        )
    }
    val offlineStt:
        com.shadow.agent.offline.NovaOfflineSttEngine
        by offlineSttDelegate

    /** Kill-switch abort without creating the engine. */
    fun stopOfflineSttIfCreated() {
        if (offlineSttDelegate.isInitialized()) {
            offlineStt.cancel()
        }
    }

    /**
     * Wake opt-in mirror (v1.5.26), synced from DataStore in
     * init: manualMicStop must decide standby synchronously,
     * before a fast mic re-tap can race the async prefs read.
     */
    @Volatile
    var wakeWordOptInMirror: Boolean = false
        private set

    /**
     * Bumped on every explicit Live start (v1.5.26): a
     * pending manual-stop re-arm/standby from before the
     * start must never land on the new session.
     */
    @Volatile
    private var liveStartGeneration = 0L

    /**
     * True when a mic tap should use offline push-to-talk STT
     * instead of Gemini Live (v1.5.11): Live disconnected AND
     * (offline OR no API key — local commands need neither).
     */
    fun shouldUseOfflineStt(hasApiKey: Boolean): Boolean =
        com.shadow.agent.offline.OfflineSttLogic
            .shouldUseOfflineStt(
                isOnline = networkMonitor.isOnline(),
                liveConnected = geminiLiveClient
                    .connectionState.value ==
                    com.shadow.agent.live
                        .ConnectionState.CONNECTED,
                hasApiKey = hasApiKey
            )

    /**
     * Study session notes (v1.5.11): RAM-only ring buffer,
     * max 50 turns / <120 KB, exported only via explicit SAF /
     * Share tap after SafetyGate redaction. Never persisted.
     */
    val studyNotesBuffer:
        com.shadow.agent.study.StudySessionTranscriptBuffer =
        com.shadow.agent.study.StudySessionTranscriptBuffer()

    init {
        // One-time GF phone-control migration (v1.5.27):
        // saved OFF -> ON + flag, so GF has full tools by
        // default; Settings toggle-off afterwards sticks.
        applicationScope.launch {
            runCatching {
                preferencesStore.migrateGfPhoneControlDefault()
            }
        }
        applicationScope.launch {
            preferencesStore.preferences.collect { prefs ->
                safetyStrictMode = prefs.safetyStrictMode
                biometricLockEnabled = prefs.biometricLockEnabled
                wakeWordOptInMirror = prefs.wakeWordOptIn
                audioPreProcessingEnabled =
                    prefs.audioPreProcessingEnabled
                // Semantic haptics toggle mirror (v1.5.12).
                com.shadow.agent.core.NovaHapticsController
                    .enabled = prefs.hapticsEnabled
                // Per-app language (v1.5.8): keep Live reply
                // language in sync with the persisted choice.
                currentLanguage = prefs.novaLanguage
                geminiLiveClient.languageModeSync(prefs.novaLanguage)
                // Offline TTS voice follows too (v1.5.10), but
                // only if already created — never init for this.
                if (offlineTtsDelegate.isInitialized()) {
                    offlineTts.syncLanguage(prefs.novaLanguage)
                }
                ShadowAccessibilityService.instance
                    ?.cursorOverlayManager?.setTheme(
                        com.shadow.agent.overlay.CursorTheme
                            .fromName(prefs.cursorTheme)
                    )
                // Persona (v1.5.23): mirror + push prompt /
                // voice / tool gate into Live; reconnects
                // only when something actually changed.
                _personaSettings.value = prefs.persona
                _personaModeFlow.value = prefs.persona.mode
                syncPersonaToLive(prefs.persona, prefs)
            }
        }
        // Nova Brain extraction (v1.5.19): finished USER turns
        // only, debounced inside the extractor; secret-bearing
        // turns are refused by the Brain privacy filter.
        applicationScope.launch {
            val seenTurnIds = mutableSetOf<String>()
            geminiLiveClient.messages.collect { messages ->
                for (message in messages) {
                    if (!message.partial &&
                        seenTurnIds.add(message.id)
                    ) {
                        // Separate voice logs (v1.5.23):
                        // persisted under the active mode.
                        val modeAtTurn = personaMode
                        applicationScope.launch {
                            runCatching {
                                personaChatRepository
                                    .appendVoiceLog(
                                        modeAtTurn,
                                        message.role ==
                                            com.shadow.agent.live
                                                .ChatRole.USER,
                                        message.text
                                    )
                            }
                        }
                        if (message.role ==
                            com.shadow.agent.live
                                .ChatRole.USER
                        ) {
                            brainTurnExtractor
                                .onUserTurn(message.text)
                        }
                    }
                }
                if (seenTurnIds.size > 500) {
                    seenTurnIds.clear()
                    messages.forEach { seenTurnIds.add(it.id) }
                }
            }
        }
    }

    val audioEngine: AudioEngine by lazy {
        AudioEngine(applicationScope, appContext) {
            audioPreProcessingEnabled
        }
    }

    /** Study Focus DND (v1.5.9): priority-only, snapshot/restore. */
    val studyDndManager:
        com.shadow.agent.focus.StudyDndManager by lazy {
        com.shadow.agent.focus.StudyDndManager.create(
            appContext, preferencesStore.dndSnapshotStore
        )
    }

    /**
     * Explicit DND toggle from voice/local command/Settings.
     * Without policy access this is the one moment Settings may
     * open (explicit user request); never on startup.
     */
    suspend fun setStudyDnd(enable: Boolean): String {
        val outcome = if (enable) {
            studyDndManager.enable()
        } else {
            studyDndManager.disable()
        }
        if (outcome == com.shadow.agent.focus.StudyDndManager
                .Outcome.NEEDS_POLICY_ACCESS
        ) {
            com.shadow.agent.focus.StudyDndManager
                .openPolicyAccessSettings(appContext)
        }
        return com.shadow.agent.focus.StudyDndLogic
            .resultText(outcome)
    }

    /**
     * Study Pomodoro (v1.5.12): monotonic elapsedRealtime timer,
     * one OS chronometer notification per phase, no WAKE_LOCK.
     * Focus start optionally enables Study DND (only when the
     * user opted in AND policy access is already granted —
     * never pops Settings); focus/break completion speaks an
     * offline TTS cue; stop/complete restores the exact prior
     * DND filter only if Pomodoro itself enabled it.
     */
    @Volatile
    private var pomodoroEnabledDnd: Boolean = false

    private val pomodoroDelegate = lazy {
        com.shadow.agent.study.NovaPomodoroController(
            scope = applicationScope,
            notifier = com.shadow.agent.study
                .AndroidPomodoroNotifier(appContext),
            onEvent = { event -> onPomodoroEvent(event) }
        )
    }
    val pomodoroController:
        com.shadow.agent.study.NovaPomodoroController
        by pomodoroDelegate

    /** Kill-switch stop without creating the controller. */
    fun stopPomodoroIfCreated() {
        if (pomodoroDelegate.isInitialized()) {
            pomodoroController.stop()
        }
    }

    private fun onPomodoroEvent(
        event: com.shadow.agent.study
            .NovaPomodoroController.Event
    ) {
        when (event) {
            com.shadow.agent.study.NovaPomodoroController
                .Event.FOCUS_STARTED -> applicationScope.launch {
                val prefs = preferencesStore.preferences.first()
                if (prefs.studyDndOptIn &&
                    studyDndManager.enable() ==
                    com.shadow.agent.focus.StudyDndManager
                        .Outcome.ENABLED
                ) {
                    pomodoroEnabledDnd = true
                }
            }
            com.shadow.agent.study.NovaPomodoroController
                .Event.FOCUS_COMPLETED ->
                offlineTts.speak(
                    "Focus complete. Ab break lo, " +
                        "aankhein rest karo.",
                    flush = true
                )
            com.shadow.agent.study.NovaPomodoroController
                .Event.BREAK_COMPLETED -> {
                offlineTts.speak(
                    "Break khatam. Padhai phir shuru karo.",
                    flush = true
                )
                restorePomodoroDnd()
            }
            com.shadow.agent.study.NovaPomodoroController
                .Event.STOPPED -> restorePomodoroDnd()
            com.shadow.agent.study.NovaPomodoroController
                .Event.BREAK_STARTED -> Unit
        }
    }

    private fun restorePomodoroDnd() {
        if (!pomodoroEnabledDnd) return
        pomodoroEnabledDnd = false
        applicationScope.launch { studyDndManager.disable() }
    }

    /**
     * pomodoro_timer tool / local command entry (v1.5.12):
     * start|stop|status with clamped custom minutes.
     */
    fun pomodoroCommand(
        action: String,
        focusMinutes: Int?,
        breakMinutes: Int?
    ): String {
        val controller = pomodoroController
        return when (action.lowercase()) {
            "stop", "band", "roko" -> {
                controller.stop()
                "Pomodoro band kar diya."
            }
            "status", "check" -> {
                val s = controller.state.value
                if (s.phase == com.shadow.agent.study
                        .PomodoroLogic.Phase.IDLE
                ) {
                    "Abhi koi Pomodoro nahi chal raha."
                } else {
                    com.shadow.agent.study.PomodoroLogic
                        .phaseLabel(s.phase) + " — " +
                        com.shadow.agent.study.PomodoroLogic
                            .formatRemaining(
                                controller.remainingMs()
                            ) + " bacha hai."
                }
            }
            else -> {
                val focus = focusMinutes
                    ?: com.shadow.agent.study.PomodoroLogic
                        .DEFAULT_FOCUS_MINUTES
                val brk = breakMinutes
                    ?: if (focus >= 50) 10 else 5
                controller.start(focus, brk)
                "Pomodoro shuru — " +
                    com.shadow.agent.study.PomodoroLogic
                        .clampFocus(focus) +
                    " minute focus, phir " +
                    com.shadow.agent.study.PomodoroLogic
                        .clampBreak(brk) + " minute break."
            }
        }
    }

    /** Bluetooth earbuds routing for Live sessions (v1.5.5). */
    val audioRouter: NovaAudioRouter by lazy {
        NovaAudioRouter(appContext) { audioEngine.releaseDucking() }
    }

    val toolExecutor: ToolExecutor by lazy {
        ToolExecutor(
            appContext = appContext,
            safetyGate = safetyGate,
            strictMode = { safetyStrictMode },
            onAccessibilityNeeded = {
                geminiLiveClient.showAccessibilityBanner()
            },
            onConfirmationNeeded = { text ->
                geminiLiveClient.showConfirmation(text)
            },
            onScreenImage = { jpeg ->
                geminiLiveClient.sendScreenImage(jpeg)
            },
            biometricLockEnabled = { biometricLockEnabled },
            biometricGate = { title ->
                com.shadow.agent.security.BiometricGate
                    .authenticate(appContext, title)
            },
            onLanguageChanged = { language ->
                applyLanguage(language)
            },
            onStudyDnd = { enable -> setStudyDnd(enable) },
            onPomodoro = { action, focus, brk ->
                pomodoroCommand(action, focus, brk)
            },
            thermalPolicy = { thermalGuard.policy },
            onNovaSleep = { novaSleep() },
            onSwitchPersonaMode = { target ->
                switchPersonaMode(target)
            }
        )
    }

    /** Last sleep handling time (double-trigger guard). */
    @Volatile
    private var lastSleepHandledAtMs = 0L

    /**
     * Sleep/standby (v1.5.19): stop offline TTS and Live
     * playback at once, close external overlays, haptic +
     * chime, enter standby, disconnect Live (mic + session)
     * after a beat so a nova_sleep tool response can still
     * be delivered, then re-arm the wake word after the
     * cooldown when the user has it opted in. Idempotent
     * inside the guard window (transcript detection and the
     * nova_sleep tool can both fire for one utterance).
     */
    fun novaSleep(): String {
        val now = System.currentTimeMillis()
        val line = "Theek hai, standby me ja rahi hun. " +
            "\"Hey Nova\" bolne par jaag jaungi."
        if (com.shadow.agent.invocation.NovaStandby
                .standby.value &&
            now - lastSleepHandledAtMs < 3_000L
        ) {
            return line
        }
        lastSleepHandledAtMs = now
        com.shadow.agent.invocation.NovaStandby.enter(now)
        stopOfflineTtsIfCreated()
        // Prompt mic stop (v1.5.24): typed/offline sleep used
        // to leave the Live mic (and offline STT) capturing
        // until the delayed disconnect below. Sleep means
        // stop listening NOW; only the session teardown and
        // wake re-arm wait for the cooldown.
        runCatching { geminiLiveClient.stopMic() }
        stopOfflineSttIfCreated()
        runCatching { audioEngine.flushPlayback() }
        // Close external overlays (confirmation / cursor /
        // Stop pill); in-app UI is untouched.
        ShadowAccessibilityService.instance?.closeOverlays()
        com.shadow.agent.core.NovaHapticsController.confirm()
        playSleepChime()
        com.shadow.agent.invocation.WakeWordRuntime.update {
            it.copy(
                running = false, rms = 0f, confidence = 0f,
                normalizedEnergy = 0f, gateOpen = false,
                gateFrames = 0,
                micCaptureActive = false,
                engineState = com.shadow.agent.invocation
                    .WakeEngineState.PAUSED,
                pauseReason = com.shadow.agent.invocation
                    .SleepCommandLogic.STANDBY_REASON,
                reason = com.shadow.agent.invocation
                    .SleepCommandLogic.STANDBY_REASON
            )
        }
        applicationScope.launch {
            kotlinx.coroutines.delay(350L)
            geminiLiveClient.disconnect()
            // Re-arm wake after cooldown (echo tail covered):
            // only when still opted in and still standby.
            kotlinx.coroutines.delay(
                com.shadow.agent.invocation.SleepCommandLogic
                    .REARM_COOLDOWN_MS
            )
            rearmWakeWithRetry(requireStandby = true)
        }
        return line
    }

    /**
     * Shared wake re-arm with bounded retry (v1.5.24 sleep,
     * v1.5.26 manual mic stop): a single refused background
     * FGS start must not leave wake dead with no second
     * attempt. Re-arms only while still opted in, not
     * Stop-latched, and (for the sleep/manual-stop path)
     * still in standby — a fresh mic tap exits standby via
     * connectLive and cancels the pending re-arm.
     */
    private suspend fun rearmWakeWithRetry(
        requireStandby: Boolean
    ) {
        var attempt = 0
        while (true) {
            attempt++
            val prefs = runCatching {
                preferencesStore.preferences.first()
            }.getOrNull()
            val optedIn = prefs?.wakeWordOptIn == true
            val standby = com.shadow.agent.invocation
                .NovaStandby.standby.value
            if (!optedIn || (requireStandby && !standby)) {
                break
            }
            com.shadow.agent.invocation.NovaWakeWordService
                .rearmAfterSleep(appContext)
            val running = com.shadow.agent.invocation
                .NovaWakeWordService.isServiceRunning
            if (!com.shadow.agent.invocation
                    .SleepCommandLogic.shouldRetryRearm(
                        attempt = attempt,
                        wakeOptedIn = optedIn,
                        standby = standby || !requireStandby,
                        serviceRunning = running,
                        stopOptOutLatched =
                            com.shadow.agent.invocation
                                .NovaWakeWordService
                                .stopOptOutLatched
                    )
            ) {
                break
            }
            kotlinx.coroutines.delay(
                com.shadow.agent.invocation
                    .SleepCommandLogic
                    .rearmRetryDelayMs(attempt)
            )
        }
    }

    /** True while a Live session/mic/playback is active. */
    private fun isLiveActive(): Boolean =
        geminiLiveClient.micActive.value ||
            geminiLiveClient.connectionState.value ==
            com.shadow.agent.live.ConnectionState.CONNECTED ||
            geminiLiveClient.connectionState.value ==
            com.shadow.agent.live.ConnectionState.CONNECTING

    /**
     * Manual mic-button stop = voice-sleep path (v1.5.26,
     * [com.shadow.agent.invocation.VoiceStopLogic]): stops
     * ONLY Live/TTS, then re-arms NovaWakeWordService when
     * the wake word is enabled so the green dot stays. It
     * never stops the wake service and never clears the
     * wake opt-in — only the Settings wake toggle OFF does
     * that. Every mic-button surface (Home, Study, Mini
     * Orb) must call this instead of a bare
     * geminiLiveClient.stopMic(), which left an idle
     * CONNECTED session hard-pausing wake indefinitely
     * while Nova was foreground.
     */
    fun manualMicStop() {
        val liveActive = isLiveActive()
        val generationAtStop = liveStartGeneration
        // Synchronous plan (v1.5.26): standby is entered
        // before this returns, so a fast mic re-tap exits it
        // via connectLive instead of racing an async prefs
        // read. The re-arm loop still re-verifies prefs.
        val plan = com.shadow.agent.invocation
            .VoiceStopLogic.plan(
                source = com.shadow.agent.invocation
                    .VoiceStopLogic.Source.MANUAL_MIC,
                wakeWordEnabled = wakeWordOptInMirror,
                stopOptOutLatched =
                    com.shadow.agent.invocation
                        .NovaWakeWordService
                        .isStopLatched(appContext),
                liveActive = liveActive
            )
        stopOfflineTtsIfCreated()
        runCatching { geminiLiveClient.stopMic() }
        runCatching { audioEngine.flushPlayback() }
        if (liveActive) {
            runCatching { geminiLiveClient.disconnect() }
        }
        if (!plan.rearmWake) return
        if (plan.enterStandby) {
            com.shadow.agent.invocation.NovaStandby.enter()
        }
        applicationScope.launch {
            // Full 1200 ms echo tail before listening again:
            // Nova's last words must not re-trigger wake.
            kotlinx.coroutines.delay(
                com.shadow.agent.invocation.VoiceStopLogic
                    .MANUAL_STOP_REARM_DELAY_MS
            )
            // A mic re-tap in the cooldown started a new
            // session: its own pause guards own wake now.
            if (liveStartGeneration != generationAtStop) {
                return@launch
            }
            rearmWakeWithRetry(
                requireStandby = plan.enterStandby
            )
        }
    }

    /** Single-flight for [onVerifiedWakeInForeground]. */
    private val verifiedWakeStartInFlight =
        java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Verified "Hey Nova" landing while MainActivity is
     * foreground (v1.5.26): the external Mini Orb sheet is
     * hard-blocked there, so NovaAssistActivity redirects
     * here instead of showing the dark overlay. Starts Live
     * in Home and the mic once CONNECTED (expiring/retrying
     * pending request, same policy as the wake service) —
     * a verified wake, never an auto-start on launch/resume.
     */
    fun onVerifiedWakeInForeground() {
        com.shadow.agent.invocation.WakeDispatch
            .requestHomeLive()
        connectLive()
        if (!verifiedWakeStartInFlight
                .compareAndSet(false, true)
        ) {
            return
        }
        val pending = com.shadow.agent.invocation
            .PendingWakeMicLogic()
        pending.request(System.currentTimeMillis())
        applicationScope.launch {
            try {
                while (pending.shouldAttempt(
                        System.currentTimeMillis()
                    )
                ) {
                    if (geminiLiveClient.connectionState.value !=
                        com.shadow.agent.live
                            .ConnectionState.CONNECTED
                    ) {
                        kotlinx.coroutines.delay(250L)
                        continue
                    }
                    if (androidx.core.content.ContextCompat
                            .checkSelfPermission(
                                appContext,
                                android.Manifest.permission
                                    .RECORD_AUDIO
                            ) != android.content.pm
                                .PackageManager
                                .PERMISSION_GRANTED
                    ) {
                        break
                    }
                    val started = geminiLiveClient.startMic()
                    when (pending.onAttemptResult(
                        started, System.currentTimeMillis()
                    )) {
                        com.shadow.agent.invocation
                            .PendingWakeMicLogic
                            .AttemptOutcome.RETRY ->
                            kotlinx.coroutines.delay(
                                com.shadow.agent.invocation
                                    .PendingWakeMicLogic
                                    .retryDelayMs(
                                        pending.attemptCount
                                    )
                            )
                        else -> break
                    }
                }
            } finally {
                verifiedWakeStartInFlight.set(false)
            }
        }
    }

    /** Short descending sleep chime, self-releasing. */
    private fun playSleepChime() {
        Thread {
            runCatching {
                val tone = android.media.ToneGenerator(
                    android.media.AudioManager.STREAM_NOTIFICATION,
                    40
                )
                tone.startTone(
                    android.media.ToneGenerator.TONE_PROP_ACK, 150
                )
                Thread.sleep(250)
                tone.release()
            }
        }.apply { isDaemon = true; start() }
    }

    /** Event-driven connectivity for Live reconnects (v1.5.4). */
    val networkMonitor: NetworkMonitor by lazy {
        NetworkMonitor(appContext)
    }

    /**
     * Nova Brain (v1.5.19): Room + Keystore-encrypted long-term
     * memory. contextBlock feeds Live setup; Camera/Chat call
     * novaBrainRepository.contextBlock(query) directly.
     */
    val novaBrainRepository:
        com.shadow.agent.brain.NovaBrainRepository by lazy {
        com.shadow.agent.brain.NovaBrainRepository.create(appContext)
    }

    /** Debounced memory extraction from finished user turns. */
    val brainTurnExtractor:
        com.shadow.agent.brain.BrainTurnExtractor by lazy {
        com.shadow.agent.brain.BrainTurnExtractor(
            novaBrainRepository, applicationScope,
            modeProvider = { personaMode },
            gfAutoRemember = {
                _personaSettings.value.autoRemember
            },
            gfLearner = { turns -> gfMemoryLearner.learn(turns) },
            apiKeyProvider = {
                apiKeyStore.apiKey().orEmpty()
            },
            // Explicit-remember toast (v1.5.26): only the
            // extractor's save callback fires this, and
            // only when something was actually saved.
            onExplicitSaved = { saved ->
                if (saved > 0) {
                    applicationScope.launch(
                        kotlinx.coroutines.Dispatchers.Main
                    ) {
                        android.widget.Toast.makeText(
                            appContext,
                            com.shadow.agent.brain.BrainLogic
                                .EXPLICIT_SAVED_MESSAGE,
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        )
    }

    /** Persona-partitioned chat + voice logs (v1.5.23). */
    val personaChatRepository:
        com.shadow.agent.persona.PersonaChatRepository
        by lazy {
            com.shadow.agent.persona.PersonaChatRepository
                .create(appContext)
        }

    /** Batched GF auto-learn via flash-lite (v1.5.23). */
    val gfMemoryLearner:
        com.shadow.agent.persona.GfMemoryLearner by lazy {
        com.shadow.agent.persona.GfMemoryLearner(
            novaBrainRepository
        ) { apiKeyStore.apiKey().orEmpty() }
    }

    /**
     * AdminSync (v1.5.19): signed catalog/remote-config/
     * announcements/safety-rules/flags sync. Force-update hits
     * run the existing updater; rollback never does.
     */
    val adminSyncManager:
        com.shadow.agent.adminsync.AdminSyncManager by lazy {
        com.shadow.agent.adminsync.AdminSyncManager(
            context = appContext,
            scope = applicationScope,
            preferencesStore = preferencesStore,
            onForceUpdate = { appUpdateManager.checkManually() }
        )
    }

    /** Real-time Gemini Live voice + TTS session. */
    val geminiLiveClient: GeminiLiveClient by lazy {
        GeminiLiveClient(
            scope = applicationScope,
            audioEngine = audioEngine,
            toolExecutor = { call ->
                // switch_persona_mode (v1.5.27, tool #66):
                // executed HERE, same path as the voice/chat
                // deterministic intercept — persist +
                // StateFlow + Live teardown/reconnect +
                // thread swap via switchPersonaMode. Allowed
                // in BOTH modes even with GF phone control
                // off. No confirmed argument exists on this
                // tool and none is read, so the model cannot
                // confirm anything through it.
                if (call.name == com.shadow.agent.persona
                        .PersonaLogic.SWITCH_TOOL_NAME
                ) {
                    val target = com.shadow.agent.persona
                        .PersonaLogic.switchToolTarget(call.args)
                    if (target == null) {
                        com.shadow.agent.live.ToolOutcome(
                            com.shadow.agent.live
                                .ToolDecision.EXECUTE,
                            "switch_persona_mode needs " +
                                "mode=NORMAL or mode=GF; " +
                                "nothing was switched."
                        )
                    } else {
                        val switched = switchPersonaMode(target)
                        com.shadow.agent.live.ToolOutcome(
                            com.shadow.agent.live
                                .ToolDecision.EXECUTE,
                            if (switched) {
                                "Persona mode switched to " +
                                    target.name + ". Session " +
                                    "reconnected with the new " +
                                    "mode; say nothing more."
                            } else {
                                "Already in " + target.name +
                                    " mode; nothing changed."
                            }
                        )
                    }
                } else {
                // GF tool gate: defence in depth — setup
                // declares only switch_persona_mode when
                // phone control is toggled OFF in GF mode
                // (ON by default since v1.5.27, full 66
                // tools); execution is refused here too,
                // honestly, never faked, never with a
                // 'khud open kar lo' when enabled.
                val persona = _personaSettings.value
                if (!com.shadow.agent.persona.PersonaLogic
                        .toolAllowed(
                            call.name, persona.mode,
                            persona.phoneControlInGf
                        )
                ) {
                    com.shadow.agent.live.ToolOutcome(
                        com.shadow.agent.live
                            .ToolDecision.BLOCKED,
                        com.shadow.agent.persona.PersonaLogic
                            .toolBlockedMessage(persona)
                    )
                } else {
                    toolExecutor.execute(call)
                }
                }
            },
            onEmergencyStop = {
                toolExecutor.emergencyStop()
                stopOfflineTtsIfCreated()
            },
            onBargeIn = { stopOfflineTtsIfCreated() },
            networkMonitor = networkMonitor,
            audioRouter = audioRouter,
            brainContextProvider = {
                // Scoped injection (v1.5.23): GF_ONLY only
                // in GF, NORMAL_ONLY only in Normal.
                novaBrainRepository.contextBlock(
                    "", personaMode
                )
            },
            onUserInstruction = { text, startedAtMs ->
                toolExecutor.noteUserInstruction(
                    text, startedAtMs
                )
            },
            // Brain auto-learn (v1.5.26): completed Live
            // user turns feed the same extractor as Chat;
            // duplicate guard learns each turn once.
            onCompletedUserTurn = { text, mode ->
                brainTurnExtractor.onUserTurn(text, mode)
            },
            brainContextRefresher = {
                novaBrainRepository.refreshContext(
                    "", personaMode
                )
                Unit
            },
            // Mic VAD gate hard-mute (v1.5.27): offline
            // TTS speech must not echo into Live either.
            externalPlaybackActive = {
                offlineTtsDelegate.isInitialized() &&
                    offlineTts.isSpeaking.value
            }
        )
    }

    /**
     * Language switch (v1.5.8) from Settings or voice tool:
     * persist, apply AppCompat per-app locale on the main
     * thread, and reconnect Live with the new instruction.
     */
    suspend fun applyLanguage(
        language: com.shadow.agent.language.NovaLanguage
    ) {
        preferencesStore.setNovaLanguage(language)
        currentLanguage = language
        if (offlineTtsDelegate.isInitialized()) {
            offlineTts.syncLanguage(language)
        }
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            com.shadow.agent.language.NovaLanguage.apply(language)
        }
        geminiLiveClient.setLanguageMode(language)
    }

    /** True when [text] is an exact offline local command. */
    fun isLocalCommand(text: String): Boolean =
        LocalCommandRouter.parse(text) != null

    /**
     * Typed-input entry point (v1.5.4): exact local commands
     * (flashlight, volume, alarm, timer, battery, open app/panel,
     * Hinglish + English) run on-device through the same
     * SafetyGate-checked ToolExecutor with zero cloud round-trip —
     * online or offline, no API key needed. Everything else goes
     * to Gemini Live as before; when offline and not a local
     * command, Nova says so honestly instead of queueing silently.
     */
    fun handleUserText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        // Persona switch (v1.5.27): deterministic intercept
        // BEFORE router/Live/LLM, both ways ("normal mode",
        // "gf band karo", "gf mode", ...). Chat tab text
        // intercepts the same way in ChatScreen.send().
        val switchTo = com.shadow.agent.persona.PersonaLogic
            .detectSwitch(trimmed)
        if (switchTo != null && switchTo != personaMode) {
            applicationScope.launch {
                switchPersonaMode(switchTo, trimmed)
            }
            return
        }
        // Real user instruction (v1.5.22): resumes the
        // emergency latch, records exact-instruction
        // provenance for confirmations.
        toolExecutor.noteUserInstruction(trimmed)
        val local = LocalCommandRouter.parse(trimmed)
        if (local?.toolName == "nova_sleep") {
            // Typed/offline sleep (v1.5.24): handle NOW, not
            // in the async tool coroutine below, so the mic
            // stops promptly instead of capturing through
            // the tool round-trip.
            val reply = novaSleep()
            geminiLiveClient.appendLocalExchange(trimmed, reply)
            return
        }
        if (local != null) {
            applicationScope.launch {
                val outcome = runCatching {
                    toolExecutor.execute(
                        local.toToolCall(
                            "local-" + System.currentTimeMillis()
                        )
                    )
                }.getOrNull()
                val reply = outcome?.result
                    ?: "Local command chal nahi paya."
                geminiLiveClient.appendLocalExchange(trimmed, reply)
                // Offline voice confirmation (v1.5.10): when
                // Live is not connected its voice cannot confirm,
                // so on-device TTS speaks the result. Sanitizer
                // inside refuses OTP/card/password text; no TTS
                // voice = the chat bubble above is the fallback.
                // Sleep means silence: never speak the reply
                // after a nova_sleep command (v1.5.19).
                if (local.toolName != "nova_sleep" &&
                    geminiLiveClient.connectionState.value !=
                    com.shadow.agent.live.ConnectionState.CONNECTED
                ) {
                    offlineTts.speak(reply, flush = true)
                }
            }
            return
        }
        if (!networkMonitor.isOnline() &&
            geminiLiveClient.connectionState.value !=
            com.shadow.agent.live.ConnectionState.CONNECTED
        ) {
            geminiLiveClient.appendLocalExchange(
                trimmed,
                "Abhi internet nahi hai. Offline me main " +
                    "flashlight, volume, alarm, timer, battery, " +
                    "study dnd, phone lock/unlock, nova so jao " +
                    "aur app kholna kar sakta hun — jaise " +
                    "\"torch on karo\" ya \"battery kitni hai\"."
            )
            // Concise spoken version of the bubble above.
            offlineTts.speak(
                "Abhi internet nahi hai. Offline commands chal " +
                    "sakte hain, jaise torch on karo ya battery " +
                    "kitni hai.",
                flush = true
            )
            return
        }
        connectLive()
        geminiLiveClient.sendText(trimmed)
    }

    /** In-app auto-update (signed API, SHA-256 verified). */
    val appUpdateManager: AppUpdateManager by lazy {
        AppUpdateManager(appContext, preferencesStore, applicationScope)
    }

    /**
     * Pushes persona prompt/voice/tool-gate into the Live
     * client (v1.5.23). GF prompt carries mood continuity
     * from recent GF voice logs (best-effort, cached read
     * is async so the note refreshes on switch/connect).
     */
    @Volatile
    private var gfMoodNote: String? = null

    fun syncPersonaToLive(
        persona: com.shadow.agent.persona.PersonaSettings,
        prefs: com.shadow.agent.core.ShadowPreferences
    ) {
        val prompt = if (persona.mode.isGf) {
            com.shadow.agent.persona.GfPersonaPromptBuilder
                .build(persona, gfMoodNote)
        } else {
            ""
        }
        val voice = if (persona.mode.isGf) {
            persona.gfVoice
        } else {
            prefs.voicePreset
        }
        geminiLiveClient.setPersonaMode(
            mode = persona.mode,
            prompt = prompt,
            toolsEnabledInGf = persona.phoneControlInGf,
            voiceName = voice
        )
    }

    /**
     * Clean switch API for UI (v1.5.27) — e.g. the
     * tappable GF badge on Home: fire-and-forget, safe to
     * call from a click handler. Same path as voice/chat/
     * tool switching: persist + StateFlow + Live
     * teardown/reconnect + thread swap + greeting.
     * Returns false only when already in [target].
     */
    fun requestPersonaModeSwitch(
        target: com.shadow.agent.persona.NovaPersonaMode
    ): Boolean {
        if (personaMode == target) return false
        applicationScope.launch { switchPersonaMode(target) }
        return true
    }

    /**
     * Switches persona mode from voice/text/Settings/tool/
     * UI badge: persists NovaPersonaMode in DataStore,
     * updates the StateFlows, tears down + reconnects Live
     * with the new prompt/voice/tools (client handles it
     * when live), swaps chat/voice threads immediately,
     * and confirms + greets in the new persona. Serialized
     * so the transcript intercept and a switch_persona_mode
     * tool call for the same utterance cannot double-fire.
     * No-op (false) when already in [target].
     */
    suspend fun switchPersonaMode(
        target: com.shadow.agent.persona.NovaPersonaMode,
        sourceText: String? = null
    ): Boolean = personaSwitchMutex.withLock {
        val prefs = preferencesStore.preferences.first()
        val plan = com.shadow.agent.persona.PersonaLogic
            .planSwitch(
                current = prefs.persona.mode,
                target = target,
                liveActive = geminiLiveClient
                    .connectionState.value ==
                    com.shadow.agent.live
                        .ConnectionState.CONNECTED ||
                    geminiLiveClient.connectionState.value ==
                    com.shadow.agent.live
                        .ConnectionState.CONNECTING
            )
        if (!plan.modeChanged) return@withLock false
        if (target.isGf) {
            // Mood continuity from recent GF voice logs.
            gfMoodNote = runCatching {
                val logs = personaChatRepository.voiceLogs(
                    com.shadow.agent.persona
                        .NovaPersonaMode.GF, limit = 40
                )
                com.shadow.agent.persona.PersonaLogic
                    .lastMoodNote(
                        logs.filter { it.fromUser }
                            .map { it.text }
                    )
            }.getOrNull()
        }
        val updated = prefs.persona.copy(mode = target)
        val greeting = com.shadow.agent.persona.PersonaLogic
            .switchGreeting(target, updated)
        // Greeting lands in the NEW mode's chat thread
        // BEFORE the mode flip is published, so the Chat
        // tab's thread reload already includes it.
        runCatching {
            personaChatRepository.appendChat(
                target, fromUser = false, text = greeting
            )
        }
        preferencesStore.setPersonaMode(target)
        _personaSettings.value = updated
        _personaModeFlow.value = target
        runCatching {
            novaBrainRepository.refreshContext("", target)
        }
        syncPersonaToLive(updated, prefs)
        geminiLiveClient.appendLocalExchange(
            sourceText ?: "Mode switch", greeting
        )
        if (!plan.reconnectLive) {
            offlineTts.speak(greeting, flush = true)
        }
        true
    }

    /**
     * Clear GF Chat & Memory (v1.5.23): GF chat thread,
     * GF voice logs and GF_ONLY memories only. Normal
     * chat/memory and SHARED_PREFS are untouched.
     */
    suspend fun clearGfData() {
        personaChatRepository.clearMode(
            com.shadow.agent.persona.NovaPersonaMode.GF
        )
        novaBrainRepository.wipeScope(
            com.shadow.agent.persona.PersonaScope.GF_ONLY
        )
        geminiLiveClient.clearPersonaThread(
            com.shadow.agent.persona.NovaPersonaMode.GF
        )
        gfMoodNote = null
    }

    /** Connects using the saved key + Settings model/voice choices. */
    fun connectLive() {
        // An explicit session start leaves standby (v1.5.19)
        // and invalidates any pending manual-stop re-arm.
        liveStartGeneration++
        com.shadow.agent.invocation.NovaStandby.exit()
        applicationScope.launch {
            val prefs = preferencesStore.preferences.first()
            val key = apiKeyStore.apiKey().orEmpty()
            _personaSettings.value = prefs.persona
            _personaModeFlow.value = prefs.persona.mode
            syncPersonaToLive(prefs.persona, prefs)
            // Warm the Brain cache so setup carries memories
            // scoped to the active persona.
            runCatching {
                novaBrainRepository.refreshContext(
                    "", prefs.persona.mode
                )
            }
            // Separate GF Live voice (v1.5.23).
            val voice = if (prefs.persona.mode.isGf) {
                prefs.persona.gfVoice
            } else {
                prefs.voicePreset
            }
            geminiLiveClient.connect(
                key, prefs.liveModel, voice
            )
        }
    }
    init {
        // Live-transcript sleep detection (v1.5.19): the
        // accumulated user turn is checked against the exact
        // sleep phrases; a match stops TTS/Live audio and
        // enters standby even if the model never calls
        // nova_sleep. Guarded against replays of the same
        // message; a fresh utterance after the window works.
        applicationScope.launch {
            var lastHandledText = ""
            var lastHandledAtMs = 0L
            geminiLiveClient.messages.collect { messages ->
                val lastUser = messages.lastOrNull {
                    it.role ==
                        com.shadow.agent.live.ChatRole.USER
                } ?: return@collect
                // Persona switch by voice (v1.5.27):
                // deterministic intercept on the Live input
                // transcription, alongside the LLM (user
                // transcript finalizes at reply/tool/turn
                // end in GeminiLiveClient), both ways.
                val switchTo = com.shadow.agent.persona
                    .PersonaLogic.detectSwitch(lastUser.text)
                if (switchTo != null &&
                    switchTo != personaMode &&
                    !lastUser.partial
                ) {
                    val nowMs = System.currentTimeMillis()
                    if (lastUser.text != lastHandledText ||
                        nowMs - lastHandledAtMs >= 15_000L
                    ) {
                        lastHandledText = lastUser.text
                        lastHandledAtMs = nowMs
                        switchPersonaMode(
                            switchTo, lastUser.text
                        )
                    }
                    return@collect
                }
                // Final turns only (v1.5.24): a partial that
                // momentarily equals a sleep phrase is not a
                // sleep command.
                if (!com.shadow.agent.invocation
                        .SleepCommandLogic
                        .shouldHandleTranscript(
                            lastUser.text, lastUser.partial
                        )
                ) {
                    return@collect
                }
                val now = System.currentTimeMillis()
                if (lastUser.text == lastHandledText &&
                    now - lastHandledAtMs < 15_000L
                ) {
                    return@collect
                }
                lastHandledText = lastUser.text
                lastHandledAtMs = now
                novaSleep()
            }
        }
        // Accessibility health (v1.5.19): evaluate once at
        // process start so Home/Control never show a stale
        // cached "Active" after an update/OEM kill.
        runCatching {
            com.shadow.agent.accessibility
                .AccessibilityHealthChecker.check(appContext)
        }
    }
}
