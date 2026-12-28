package com.shadow.agent

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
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

/**
 * Process entry point for Shadow v1.1.0 (Gemini Live).
 *
 * Owns the manual dependency container and wires the hardware kill
 * switch (double Volume-Down) to disconnect the Live session.
 */
class ShadowApplication : Application() {

    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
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
            container.geminiLiveClient.disconnect()
        }
    }
}

private val Context.settingsDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "shadow_settings")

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

    init {
        applicationScope.launch {
            preferencesStore.preferences.collect { prefs ->
                safetyStrictMode = prefs.safetyStrictMode
                biometricLockEnabled = prefs.biometricLockEnabled
                audioPreProcessingEnabled =
                    prefs.audioPreProcessingEnabled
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
            onStudyDnd = { enable -> setStudyDnd(enable) }
        )
    }

    /** Event-driven connectivity for Live reconnects (v1.5.4). */
    val networkMonitor: NetworkMonitor by lazy {
        NetworkMonitor(appContext)
    }

    /** Real-time Gemini Live voice + TTS session. */
    val geminiLiveClient: GeminiLiveClient by lazy {
        GeminiLiveClient(
            scope = applicationScope,
            audioEngine = audioEngine,
            toolExecutor = { call -> toolExecutor.execute(call) },
            onEmergencyStop = {
                toolExecutor.emergencyStop()
                stopOfflineTtsIfCreated()
            },
            onBargeIn = { stopOfflineTtsIfCreated() },
            networkMonitor = networkMonitor,
            audioRouter = audioRouter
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
        val local = LocalCommandRouter.parse(trimmed)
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
                if (geminiLiveClient.connectionState.value !=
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
                    "study dnd " +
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

    /** Connects using the saved key + Settings model/voice choices. */
    fun connectLive() {
        applicationScope.launch {
            val prefs = preferencesStore.preferences.first()
            val key = apiKeyStore.apiKey().orEmpty()
            geminiLiveClient.connect(key, prefs.liveModel, prefs.voicePreset)
        }
    }
}
