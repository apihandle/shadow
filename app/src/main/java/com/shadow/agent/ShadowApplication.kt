package com.shadow.agent

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.shadow.agent.core.HardwareProfiler
import com.shadow.agent.core.IntegrityGuard
import com.shadow.agent.core.ModelRegistry
import com.shadow.agent.core.PreferencesStore
import com.shadow.agent.core.TurboDownloader
import com.shadow.agent.accessibility.AppLauncherResolver
import com.shadow.agent.accessibility.ShadowAccessibilityService
import com.shadow.agent.accessibility.UiTreeSerializer
import com.shadow.agent.llm.LlamaBridge
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.voice.ShadowVoiceService
import com.shadow.agent.voice.VoskVoiceEngine
import com.shadow.agent.voice.WakeWordDetector
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Process entry point for Shadow.
 *
 * Owns the notification channels used by the voice and download services,
 * the manual dependency container, and the system memory-trim signal that
 * heavy on-device components (the local language model) subscribe to so they
 * can release native memory before Android kills the process.
 */
class ShadowApplication : Application() {

    /** Manual dependency container; created once for the process lifetime. */
    val container: AppContainer by lazy { AppContainer(this) }

    private val memoryTrimListeners = CopyOnWriteArrayList<(Int) -> Unit>()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        // Finalized voice transcripts become agent goals, and the double
        // Volume-Down kill switch stops the agent immediately.
        com.shadow.agent.voice.ShadowVoiceService.transcriptCallback = { transcript ->
            container.agentOrchestrator.executeGoal(transcript)
        }
        com.shadow.agent.accessibility.ShadowAccessibilityService
            .killSwitchCallback = {
                container.agentOrchestrator.stop()
            }
    }

    /**
     * Registers [listener] for system memory-trim levels. Listeners run on
     * the calling thread, so they must release memory synchronously and must
     * not block. Returns the listener so callers can unregister it later.
     */
    fun registerMemoryTrimListener(listener: (Int) -> Unit): (Int) -> Unit {
        memoryTrimListeners.addIfAbsent(listener)
        return listener
    }

    fun unregisterMemoryTrimListener(listener: (Int) -> Unit) {
        memoryTrimListeners.remove(listener)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            notifyMemoryTrim(level)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        notifyMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
    }

    private fun notifyMemoryTrim(level: Int) {
        for (listener in memoryTrimListeners) {
            listener(level)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val voiceChannel = NotificationChannel(
            CHANNEL_VOICE,
            getString(R.string.notification_channel_voice_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_voice_description)
            setShowBadge(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }

        val downloadChannel = NotificationChannel(
            CHANNEL_DOWNLOAD,
            getString(R.string.notification_channel_download_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_download_description)
            setShowBadge(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }

        notificationManager.createNotificationChannels(
            listOf(voiceChannel, downloadChannel)
        )
    }

    companion object {
        const val CHANNEL_VOICE = "shadow_voice_channel"
        const val CHANNEL_DOWNLOAD = "shadow_download_channel"
    }
}

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "shadow_settings"
)

/**
 * Manual dependency container.
 *
 * Deliberately code-generated-free: every shared dependency is constructed
 * here in plain Kotlin so the object graph stays visible and auditable.
 * Feature components receive the exact collaborators they need from this
 * container instead of reaching for globals.
 */
class AppContainer(application: ShadowApplication) {

    /** Application context, safe to retain for the process lifetime. */
    val appContext: Context = application.applicationContext

    /** The running [ShadowApplication], for memory-trim registration. */
    val application: ShadowApplication = application

    /** Persistent user settings (hardware profile, cursor style, toggles). */
    val settingsDataStore: DataStore<Preferences> = appContext.settingsDataStore

    /**
     * Process-lifetime scope for background work that must survive screen
     * changes, such as model downloads. A supervisor job keeps one failed
     * child from cancelling the rest.
     */
    val applicationScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * On-device language model engine. Created lazily on first use so the
     * native library is not loaded until a model is actually needed; its
     * memory-trim hook is registered at that point, before any load.
     */
    val llamaBridge: LlamaBridge by lazy { LlamaBridge(application) }

    /** Real device RAM/CPU profiler that selects the hardware tier. */
    val hardwareProfiler: HardwareProfiler by lazy { HardwareProfiler(appContext) }

    /** Verified catalog of downloadable GGUF models and Vosk voice packs. */
    val modelRegistry: ModelRegistry by lazy { ModelRegistry(appContext) }

    /** Streaming SHA-256 verifier for downloads and release files. */
    val integrityGuard: IntegrityGuard by lazy { IntegrityGuard() }

    /** Persisted user settings backed by the shared DataStore. */
    val preferencesStore: PreferencesStore by lazy {
        PreferencesStore(settingsDataStore)
    }

    /** Shared HTTP client for model and voice-pack downloads. */
    val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** 8x parallel range downloader with crash-safe resume. */
    val turboDownloader: TurboDownloader by lazy {
        TurboDownloader(okHttpClient, integrityGuard, applicationScope)
    }

    /** Offline Vosk model owner; recognizers are created from it per stage. */
    val voskVoiceEngine: VoskVoiceEngine by lazy {
        VoskVoiceEngine(appContext, modelRegistry)
    }

    /** Two-stage wake-word then command listening pipeline. */
    val wakeWordDetector: WakeWordDetector by lazy {
        WakeWordDetector(appContext, voskVoiceEngine, applicationScope)
    }

    /** Live voice-service state, published by ShadowVoiceService. */
    val voiceIsListening = ShadowVoiceService.isRunning

    /** Most recent finalized voice command transcript, if any. */
    val voiceLastTranscript = ShadowVoiceService.lastTranscript

    /** Privacy-redacting screen snapshot builder. */
    val uiTreeSerializer: UiTreeSerializer by lazy { UiTreeSerializer() }

    /** Fuzzy spoken-name to installed-app resolver. */
    val appLauncherResolver: AppLauncherResolver by lazy {
        AppLauncherResolver(appContext)
    }

    /** Deterministic pre-action safety check. */
    val safetyGate: SafetyGate by lazy { SafetyGate() }

    /** Whether the accessibility service is currently connected. */
    val accessibilityConnected = ShadowAccessibilityService.isConnected

    /** Autonomous multi-step agent loop. */
    val agentOrchestrator: com.shadow.agent.agent.AgentOrchestrator by lazy {
        com.shadow.agent.agent.AgentOrchestrator(this)
    }
}
