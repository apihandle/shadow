package com.shadow.agent.live

import android.util.Log
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.shadow.agent.offline.BackoffPolicy
import com.shadow.agent.offline.NetworkMonitor
import com.shadow.agent.study.StudyProfile
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

enum class ChatRole { USER, SHADOW }

/** One chat bubble; [partial] while transcription is still streaming. */
data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: ChatRole,
    val text: String,
    val partial: Boolean = false
)

/**
 * Real-time Gemini Live session over BidiGenerateContent WebSocket.
 *
 * Sends setup (AUDIO modality, transcriptions, device tools), waits for
 * setupComplete, then streams mic PCM up and plays native TTS PCM down
 * with barge-in flush. Transcriptions become live chat bubbles; tool
 * calls are delegated to [toolExecutor] and answered by id. Idle
 * sessions auto-disconnect after 120 s. Every failure lands in
 * [errorMessage] as human-readable text — zero silent failures.
 *
 * v1.5.18 hardening: every socket carries a session generation and
 * stale callbacks (rapid connect/disconnect/mode-switch) are
 * dropped; lifecycle transitions are serialized; a failed
 * WebSocket send is never reported as success (text/wake audio is
 * re-queued, tool/setup failures surface); tool calls dispatch
 * one at a time in arrival order; setup timeout and transport
 * failure both enter the same jittered-backoff auto-reconnect,
 * and a network return after backoff exhaustion retries afresh
 * (Error-Retry auto recovery). Model/voice/thinking defaults and
 * the tool dispatch contract are unchanged.
 */
class GeminiLiveClient(
    private val scope: CoroutineScope,
    private val audioEngine: AudioEngine,
    private val toolExecutor: suspend (ToolCall) -> ToolOutcome,
    /** Voice barge-in while tools run = emergency stop. */
    private val onEmergencyStop: () -> Unit = {},
    /**
     * Any voice barge-in (v1.5.10): stops offline TTS speech
     * immediately, even when no tools were running.
     */
    private val onBargeIn: () -> Unit = {},
    /**
     * Event-driven connectivity for jittered reconnects (v1.5.4).
     * Null in tests / when unavailable: reconnects then rely on the
     * backoff schedule alone.
     */
    private val networkMonitor: NetworkMonitor? = null,
    /** Bluetooth earbuds routing (v1.5.5); null in tests. */
    private val audioRouter: NovaAudioRouter? = null,
    /**
     * Nova Brain context (v1.5.19): synchronous provider read at
     * setup time; returns the memory context block or "".
     */
    private val brainContextProvider: () -> String = { "" },
    /**
     * A finished user voice turn (v1.5.22): resumes the
     * emergency-stop latch and makes a pending confirmation
     * answerable in the tool executor. Wired in code, never
     * model-supplied.
     */
    private val onUserInstruction: (String, Long) -> Unit = { _, _ -> },
    /**
     * Completed user turn (v1.5.26 Brain auto-learn): voice
     * turn at TurnComplete, typed text in [sendText], and
     * local-command text in [appendLocalExchange], with the
     * persona mode at turn time. Wire to
     * `brainTurnExtractor.onUserTurn(text, mode)`. If the
     * messages-collector feed is also wired, the extractor's
     * duplicate guard learns each turn once.
     */
    private val onCompletedUserTurn: (
        String, com.shadow.agent.persona.NovaPersonaMode
    ) -> Unit = { _, _ -> },
    /**
     * Warms the Brain cache before setup (v1.5.26) so
     * [brainContextProvider] never injects a stale/empty
     * block just because the cache was never loaded. Wire
     * to `{ novaBrainRepository.refreshContext("", personaMode) }`.
     * Launched on every socket open; setup reads the provider
     * after the handshake, by which time the cache is warm.
     */
    private val brainContextRefresher: (suspend () -> Unit)? =
        null,
    /**
     * Offline TTS speaking right now (v1.5.27): the mic
     * VAD gate hard-mutes outgoing frames during TTS
     * playback + echo tail too, so a spoken confirmation
     * or greeting can never echo into the Live session
     * and make Nova reply to herself.
     */
    private val externalPlaybackActive: () -> Boolean =
        { false }
) {

    /**
     * Client-side mic VAD/energy gate (v1.5.27): ambient
     * noise, fan hum and speaker echo are dropped before
     * the WebSocket; only confirmed speech (plus pre-roll
     * and trailing hangover silence) is streamed. See
     * [LiveMicVadGate]. Wake-word audio bypasses it: a
     * verified "Hey Nova" is explicit user speech.
     */
    private val micVadGate = LiveMicVadGate()

    /** Accumulated input transcript for the current turn. */
    private val userTurnBuffer = StringBuilder()
    @Volatile private var userTurnStartedAtMs = 0L

    private val _connectionState =
        MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> =
        _connectionState.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    // Persona mode (v1.5.23): Normal and GF voice threads
    // are separate partitions; _messages always shows the
    // active mode's thread only.
    @Volatile
    var personaMode: com.shadow.agent.persona.NovaPersonaMode =
        com.shadow.agent.persona.NovaPersonaMode.NORMAL
        private set
    @Volatile
    private var gfPrompt: String = ""
    // GF phone control ON by default (v1.5.27); the
    // container syncs the persisted (migrated) value in
    // before connect, this initial value only covers a
    // connect that races the first DataStore read.
    @Volatile
    private var gfToolsEnabled: Boolean = true
    private val partitionedMessages =
        mutableMapOf<com.shadow.agent.persona.NovaPersonaMode,
            List<ChatMessage>>()

    /** Tools may be declared/run in the active persona. */
    val personaToolsEnabled: Boolean
        get() = com.shadow.agent.persona.PersonaLogic
            .toolsEnabled(personaMode, gfToolsEnabled)

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _micActive = MutableStateFlow(false)
    val micActive: StateFlow<Boolean> = _micActive.asStateFlow()

    private val _accessibilityNeeded = MutableStateFlow(false)
    val accessibilityNeeded: StateFlow<Boolean> =
        _accessibilityNeeded.asStateFlow()

    private val _confirmationNeeded = MutableStateFlow<String?>(null)
    val confirmationNeeded: StateFlow<String?> =
        _confirmationNeeded.asStateFlow()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // streaming socket
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var setupComplete = false
    private var idleJob: Job? = null
    private val toolJobs = mutableSetOf<Job>()
    private var setupTimeoutJob: Job? = null

    /**
     * Serializes connect/disconnect/retry/mode-switch/mic toggles.
     * Held only for short state transitions — never while awaiting
     * a tool, a socket callback, or user input — so rapid commands
     * queue briefly instead of deadlocking or double-opening.
     * Java monitors are reentrant for the internal call chains
     * (reconnectWithMode -> disconnect -> stopMic).
     */
    private val lifecycleLock = Any()

    /**
     * Bumped on every new socket and every disconnect. Listener,
     * setup-timeout, idle-watchdog and mic-frame callbacks capture
     * their generation and drop themselves when superseded, so a
     * dying socket can never complete setup, play audio, run tools
     * or kill the session that replaced it.
     */
    private val sessionGeneration = AtomicLong(0L)

    /** Serializes tool dispatch: one device action at a time. */
    private val toolMutex = Mutex()

    /** True only while [socket]/[generation] is the live session. */
    private fun isCurrent(socket: WebSocket, generation: Long): Boolean =
        generation == sessionGeneration.get() && socket === webSocket

    private fun logEvent(event: String, detail: String = "") {
        Log.w(TAG, "event=$event" +
            if (detail.isEmpty()) "" else " $detail")
    }

    /** Brain auto-learn feed; a throwing callback is logged. */
    private fun notifyCompletedUserTurn(text: String) {
        val turn = text.trim()
        if (turn.isEmpty()) return
        try {
            onCompletedUserTurn(turn, personaMode)
        } catch (error: Exception) {
            logEvent(
                "completed_user_turn_callback_failed",
                "error=${error.javaClass.simpleName}"
            )
        }
    }

    /** Fire-and-forget Brain cache warm-up before setup. */
    private fun warmBrainContext() {
        val refresher = brainContextRefresher ?: return
        scope.launch(Dispatchers.IO) {
            try {
                refresher()
            } catch (error: Exception) {
                logEvent(
                    "brain_context_refresh_failed",
                    "error=${error.javaClass.simpleName}"
                )
            }
        }
    }

    /**
     * Sends one payload, reporting the real result. OkHttp's
     * send() returning false (closed/full queue) used to be
     * ignored everywhere — typed text, wake audio and tool
     * responses vanished while the UI claimed success.
     */
    private fun sendChecked(
        socket: WebSocket,
        payload: String,
        label: String
    ): Boolean {
        val sent = try {
            socket.send(payload)
        } catch (error: Exception) {
            logEvent("ws_send_failed",
                "label=$label error=${error.javaClass.simpleName}")
            return false
        }
        if (!sent) logEvent("ws_send_rejected", "label=$label")
        return sent
    }

    /** Last connect params, so Retry / queued text can reconnect. */
    @Volatile private var lastApiKey: String? = null
    @Volatile private var lastModel: String = LiveProtocol.DEFAULT_MODEL
    @Volatile private var lastVoice: String = LiveProtocol.DEFAULT_VOICE
    @Volatile private var speechConfigFallbackTried = false

    /** Current mode for the next setup; see [reconnectWithMode]. */
    @Volatile private var studyMode: Boolean = false
    @Volatile private var studyProfile: StudyProfile? = null

    /** Per-app/reply language (v1.5.8) for the next setup. */
    @Volatile
    var languageMode: com.shadow.agent.language.NovaLanguage =
        com.shadow.agent.language.NovaLanguage.DEFAULT
        private set

    /**
     * Switches reply language: stores it and, when a session is
     * live, reconnects so the new system instruction applies.
     * While disconnected it only stores for the next connect.
     */
    /** Pref-collect sync: store, reconnect only if live+changed. */
    fun languageModeSync(
        language: com.shadow.agent.language.NovaLanguage
    ) {
        synchronized(lifecycleLock) {
            if (language == languageMode) return
            val state = _connectionState.value
            if (state == ConnectionState.CONNECTED ||
                state == ConnectionState.CONNECTING
            ) {
                setLanguageModeLocked(language)
            } else {
                languageMode = language
            }
        }
    }

    fun setLanguageMode(
        language: com.shadow.agent.language.NovaLanguage
    ) {
        synchronized(lifecycleLock) { setLanguageModeLocked(language) }
    }

    /** Caller holds [lifecycleLock]. */
    private fun setLanguageModeLocked(
        language: com.shadow.agent.language.NovaLanguage
    ) {
        if (language == languageMode) return
        languageMode = language
        val state = _connectionState.value
        if (state != ConnectionState.CONNECTED &&
            state != ConnectionState.CONNECTING
        ) return
        if (lastApiKey.isNullOrBlank()) {
            // Live session but no key to reconnect with: say so
            // instead of silently keeping the old instruction.
            logEvent("language_switch_no_key")
            _errorMessage.value =
                "Language badalne ke liye dobara connect karo."
            return
        }
        // Internal switch: one-breath wake audio survives.
        disconnectLocked(reason = null, preserveWakeAudio = true)
        speechConfigFallbackTried = false
        userWantsSession = true
        reconnectAttempts = 0
        networkMonitor?.start()
        openSocketLocked(includeSpeechConfig = true)
    }

    /** True while the Live session is (or will connect) in Study Mode. */
    val isStudyMode: Boolean get() = studyMode

    /** Profile the current/next setup was built with, if any. */
    val currentStudyProfile: StudyProfile? get() = studyProfile

    // -- Reconnect state (v1.5.4) ------------------------------------
    /** True from connect() until manual disconnect/idle timeout. */
    @Volatile private var userWantsSession = false
    @Volatile private var reconnectAttempts = 0
    private var reconnectJob: Job? = null
    @Volatile private var awaitingNetwork = false

    /** Invalidates a pending reconnect job when superseded. */
    private val reconnectToken = AtomicLong(0L)

    init {
        // Network back while a reconnect is paused offline: resume
        // immediately instead of waiting out the backoff. Also the
        // Error-Retry recovery path: if backoff already exhausted
        // and the session is sitting in ERROR with no job pending,
        // a network return starts a fresh capped retry cycle
        // instead of waiting forever for a manual Retry tap.
        networkMonitor?.addOnAvailable {
            synchronized(lifecycleLock) {
                if (!userWantsSession) return@synchronized
                val exhausted = _connectionState.value ==
                    ConnectionState.ERROR &&
                    reconnectJob?.isActive != true &&
                    !BackoffPolicy.canRetry(reconnectAttempts)
                if (awaitingNetwork || exhausted) {
                    awaitingNetwork = false
                    if (exhausted) reconnectAttempts = 0
                    scheduleReconnectLocked(immediate = true)
                }
            }
        }
        // Mic/playback failures from AudioEngine (read error, dead
        // track) must reach the UI: without this the mic pill kept
        // claiming Listening after capture died (v1.5.18).
        scope.launch {
            audioEngine.micError.collect { error ->
                if (error != null) {
                    _micActive.value = false
                    _errorMessage.value = error
                }
            }
        }
        scope.launch {
            audioEngine.playbackError.collect { error ->
                if (error != null) _errorMessage.value = error
            }
        }
    }

    /** Texts typed before setupComplete; flushed on setup. */
    private val pendingTexts = PendingTextQueue()

    /**
     * Trailing wake-word PCM (<= 3 s) waiting for setupComplete;
     * flushed ahead of queued texts and live mic audio so a
     * one-breath command is heard first. Capped + TTL'd; see
     * [WakeAudioBuffer]. Survives transport failure/reconnect
     * (that path never calls [disconnect]); manual disconnect
     * discards it.
     */
    private val pendingWakeAudio = WakeAudioBuffer()
    private val lastActivityAtMs = AtomicLong(0L)

    /** Connects in the current mode (normal unless set otherwise). */
    fun connect(apiKey: String, model: String, voiceName: String) {
        connect(apiKey, model, voiceName, studyMode, studyProfile)
    }

    /**
     * Connects with an explicit mode/profile. No-op while already
     * connected/connecting — use [reconnectWithMode] to switch the
     * instruction on a live session.
     */
    fun connect(
        apiKey: String,
        model: String,
        voiceName: String,
        studyMode: Boolean,
        profile: StudyProfile?
    ) {
        synchronized(lifecycleLock) {
            if (_connectionState.value == ConnectionState.CONNECTED ||
                _connectionState.value == ConnectionState.CONNECTING
            ) return
            if (apiKey.isBlank()) {
                _errorMessage.value =
                    "Add your Gemini API key first (Settings), then connect."
                return
            }
            cancelReconnectLocked()
            lastApiKey = apiKey.trim()
            lastModel = model
            lastVoice = LiveProtocol.sanitizeVoice(voiceName)
            this.studyMode = studyMode
            studyProfile = profile
            speechConfigFallbackTried = false
            userWantsSession = true
            reconnectAttempts = 0
            networkMonitor?.start()
            openSocketLocked(includeSpeechConfig = true)
        }
    }

    /**
     * Switches normal <-> Study Mode (or to a new profile) cleanly:
     * stores the mode, disconnects the live socket if any, and
     * reconnects with the last key/model/voice so setup carries the
     * new system instruction. While disconnected (or with no saved
     * key yet) it only stores the mode for the next [connect] — it
     * never connects on its own. Same mode+profile while
     * connected/connecting is a no-op. Mic stops on disconnect;
     * queued texts survive and flush after the new setup.
     */
    fun reconnectWithMode(studyMode: Boolean, profile: StudyProfile?) {
        synchronized(lifecycleLock) {
            val unchanged = studyMode == this.studyMode &&
                profile == studyProfile
            this.studyMode = studyMode
            studyProfile = profile
            val state = _connectionState.value
            if (state != ConnectionState.CONNECTED &&
                state != ConnectionState.CONNECTING
            ) return
            if (unchanged) return
            if (lastApiKey.isNullOrBlank()) {
                logEvent("mode_switch_no_key")
                _errorMessage.value =
                    "Mode badalne ke liye dobara connect karo."
                return
            }
            // Internal switch: queued texts and one-breath wake
            // audio survive; only a manual disconnect discards.
            disconnectLocked(reason = null, preserveWakeAudio = true)
            speechConfigFallbackTried = false
            userWantsSession = true
            reconnectAttempts = 0
            networkMonitor?.start()
            openSocketLocked(includeSpeechConfig = true)
        }
    }

    /**
     * Switches persona mode (v1.5.23): swaps the voice
     * thread partition, stores the GF prompt / tool gate /
     * voice for setup, and reconnects a live session so
     * the new prompt, voice and tool declarations apply.
     * While disconnected it only stores for next connect.
     * Returns true when the mode actually changed.
     */
    fun setPersonaMode(
        mode: com.shadow.agent.persona.NovaPersonaMode,
        prompt: String,
        toolsEnabledInGf: Boolean,
        voiceName: String
    ): Boolean {
        synchronized(lifecycleLock) {
            val previousMode = personaMode
            val modeChanged = mode != personaMode
            val changed = modeChanged ||
                prompt != gfPrompt ||
                toolsEnabledInGf != gfToolsEnabled ||
                LiveProtocol.sanitizeVoice(voiceName) !=
                    lastVoice
            if (modeChanged) {
                partitionedMessages[personaMode] =
                    _messages.value
                personaMode = mode
                _messages.value =
                    partitionedMessages[mode].orEmpty()
            }
            gfPrompt = prompt
            gfToolsEnabled = toolsEnabledInGf
            lastVoice = LiveProtocol.sanitizeVoice(voiceName)
            val state = _connectionState.value
            // Reconnect intent (v1.5.27): a mode change on a
            // live/connecting session ALWAYS tears down and
            // reconnects with the new prompt/voice/tools —
            // never stay on the old WebSocket. Prompt/voice/
            // tool-gate-only changes reconnect too.
            val plan = com.shadow.agent.persona.PersonaLogic
                .planSwitch(
                    current = previousMode,
                    target = mode,
                    liveActive = state ==
                        ConnectionState.CONNECTED ||
                        state == ConnectionState.CONNECTING
                )
            if (!changed || !(plan.reconnectLive ||
                    (state == ConnectionState.CONNECTED ||
                        state ==
                        ConnectionState.CONNECTING))
            ) {
                return modeChanged
            }
            if (lastApiKey.isNullOrBlank()) {
                logEvent("persona_switch_no_key")
                _errorMessage.value =
                    "Mode badalne ke liye dobara connect karo."
                return modeChanged
            }
            disconnectLocked(
                reason = null, preserveWakeAudio = true
            )
            speechConfigFallbackTried = false
            userWantsSession = true
            reconnectAttempts = 0
            networkMonitor?.start()
            openSocketLocked(includeSpeechConfig = true)
            return modeChanged
        }
    }

    /** Drops one mode's in-memory voice thread (Clear GF). */
    fun clearPersonaThread(
        mode: com.shadow.agent.persona.NovaPersonaMode
    ) {
        synchronized(lifecycleLock) {
            partitionedMessages.remove(mode)
            if (personaMode == mode) {
                _messages.value = emptyList()
            }
        }
    }

    /** 1-tap Retry with the last connect params. */
    fun retry() {
        synchronized(lifecycleLock) {
            val key = lastApiKey
            if (key.isNullOrBlank()) {
                _errorMessage.value =
                    "Add your Gemini API key first (Settings), then connect."
                return
            }
            if (_connectionState.value == ConnectionState.CONNECTING ||
                _connectionState.value == ConnectionState.CONNECTED
            ) return
            cancelReconnectLocked()
            speechConfigFallbackTried = false
            userWantsSession = true
            reconnectAttempts = 0
            networkMonitor?.start()
            openSocketLocked(includeSpeechConfig = true)
        }
    }

    /** Caller holds [lifecycleLock]. */
    private fun cancelReconnectLocked() {
        reconnectToken.incrementAndGet()
        reconnectJob?.cancel()
        reconnectJob = null
        awaitingNetwork = false
    }

    /**
     * Opens the one live socket. Caller holds [lifecycleLock].
     * Refuses to open a second socket over a live one (the old
     * code leaked the first and let both listeners drive state),
     * and a throwing router/socket factory lands in ERROR with
     * auto-reconnect instead of crashing the caller.
     */
    private fun openSocketLocked(
        includeSpeechConfig: Boolean,
        includeThinkingConfig: Boolean = true
    ): Boolean {
        warmBrainContext()
        if (webSocket != null) {
            logEvent("open_socket_already_open",
                "state=${_connectionState.value}")
            return false
        }
        // Route mic/TTS to connected earbuds for this session;
        // idempotent, phone fallback when unavailable (v1.5.5).
        try {
            audioRouter?.start()
        } catch (error: Exception) {
            logEvent("audio_router_start_failed",
                "error=${error.javaClass.simpleName}")
        }
        _errorMessage.value = null
        setupComplete = false
        transition(ConnectionEvent.CONNECT_REQUESTED)
        val generation = sessionGeneration.incrementAndGet()
        val socket = try {
            val request = Request.Builder()
                .url("$ENDPOINT?key=$lastApiKey")
                .build()
            httpClient.newWebSocket(
                request,
                Listener(
                    generation, lastModel, lastVoice,
                    includeSpeechConfig, studyMode, studyProfile,
                    includeThinkingConfig
                )
            )
        } catch (error: Exception) {
            logEvent("open_socket_failed",
                "error=${error.javaClass.simpleName}")
            transition(ConnectionEvent.TRANSPORT_FAILURE)
            _errorMessage.value = LiveProtocol.friendlyError(
                null, error.message
            )
            try {
                audioRouter?.stop()
            } catch (stopError: Exception) {
                logEvent("audio_router_stop_failed",
                    "error=${stopError.javaClass.simpleName}")
            }
            scheduleReconnectLocked()
            return false
        }
        webSocket = socket
        startSetupTimeout(generation, socket)
        return true
    }

    /**
     * Never stuck on Connecting...: if setupComplete does not arrive
     * within 10 s, close the socket, surface a visible Error and
     * enter the same backoff auto-reconnect as a transport failure
     * (v1.5.18 — before, this path stranded the session in ERROR
     * with userWantsSession still true and no retry ever coming).
     * Generation-checked so a stale timer cannot kill a new socket.
     */
    private fun startSetupTimeout(generation: Long, socket: WebSocket) {
        setupTimeoutJob?.cancel()
        setupTimeoutJob = scope.launch(Dispatchers.Default) {
            delay(SETUP_TIMEOUT_MS)
            synchronized(lifecycleLock) {
                if (generation != sessionGeneration.get() ||
                    socket !== webSocket || setupComplete ||
                    _connectionState.value !=
                    ConnectionState.CONNECTING
                ) {
                    return@synchronized
                }
                logEvent("setup_timeout")
                // Invalidate first: the close callback for this
                // socket must not double-handle the failure.
                sessionGeneration.incrementAndGet()
                webSocket = null
                setupComplete = false
                closeQuietly(socket, 1000, "setup timeout")
                cancelActiveTools()
                audioEngine.flushPlayback()
                stopMicLocked()
                stopRouterLogged()
                transition(ConnectionEvent.SETUP_TIMEOUT)
                _errorMessage.value =
                    LiveProtocol.SETUP_TIMEOUT_MESSAGE
                scheduleReconnectLocked()
            }
        }
    }

    private fun closeQuietly(
        socket: WebSocket,
        code: Int,
        reason: String
    ) {
        try {
            socket.close(code, reason)
        } catch (error: Exception) {
            logEvent("ws_close_failed",
                "code=$code error=${error.javaClass.simpleName}")
        }
    }

    private fun stopRouterLogged() {
        try {
            audioRouter?.stop()
        } catch (error: Exception) {
            logEvent("audio_router_stop_failed",
                "error=${error.javaClass.simpleName}")
        }
    }

    /** Streams one see_screen JPEG frame into the Live session. */
    fun sendScreenImage(jpegBytes: ByteArray): Boolean {
        val socket = webSocket
        if (!setupComplete || socket == null) return false
        val sent = sendChecked(
            socket, LiveProtocol.buildImageJson(jpegBytes), "image"
        )
        if (sent) touchActivity()
        return sent
    }

    /** Cancels queued/running tool actions (emergency stop). */
    fun cancelActiveTools() {
        val jobs = synchronized(toolJobs) {
            val copy = toolJobs.toList()
            toolJobs.clear()
            copy
        }
        jobs.forEach { it.cancel() }
    }

    fun disconnect(reason: String? = null) {
        synchronized(lifecycleLock) {
            disconnectLocked(reason, preserveWakeAudio = false)
        }
    }

    /**
     * Caller holds [lifecycleLock]. Generation is bumped first so
     * every in-flight callback/frame from the old socket drops
     * itself; manual disconnect discards buffered wake audio,
     * internal mode/language switches preserve it.
     */
    private fun disconnectLocked(
        reason: String?,
        preserveWakeAudio: Boolean
    ) {
        sessionGeneration.incrementAndGet()
        // Idempotent: clear BT route, MODE_NORMAL, abandon focus.
        stopRouterLogged()
        userWantsSession = false
        if (!preserveWakeAudio) pendingWakeAudio.clear()
        cancelReconnectLocked()
        try {
            networkMonitor?.stop()
        } catch (error: Exception) {
            logEvent("network_monitor_stop_failed",
                "error=${error.javaClass.simpleName}")
        }
        cancelActiveTools()
        stopMicLocked()
        audioEngine.flushPlayback()
        val socket = webSocket
        setupComplete = false
        webSocket = null
        idleJob?.cancel()
        idleJob = null
        setupTimeoutJob?.cancel()
        setupTimeoutJob = null
        if (socket != null) {
            closeQuietly(socket, 1000, "client disconnect")
        }
        transition(ConnectionEvent.DISCONNECT_REQUESTED)
        if (reason != null) _errorMessage.value = reason
    }

    /**
     * Typed text: bubble renders immediately. Before setupComplete the
     * text is QUEUED (never dropped) and auto-connects with the last
     * params; the queue flushes the moment setup completes. A send
     * the socket rejects is re-queued and reconnected, never lost
     * behind a success-looking bubble (v1.5.18).
     */
    fun sendText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        notifyCompletedUserTurn(trimmed)
        finalizePartial(ChatRole.USER)
        appendMessage(ChatMessage(role = ChatRole.USER, text = trimmed))
        touchActivity()
        val socket = webSocket
        if (setupComplete && socket != null &&
            sendChecked(
                socket,
                LiveProtocol.buildClientContentJson(trimmed),
                "text"
            )
        ) {
            return
        }
        if (!enqueuePendingText(trimmed)) return
        when (_connectionState.value) {
            ConnectionState.CONNECTING -> Unit // flush on setupComplete
            ConnectionState.CONNECTED -> flushPendingTexts()
            else -> retry() // DISCONNECTED / ERROR: reconnect + flush
        }
    }

    /**
     * Bounded pending-text queue: rapid typing while offline must
     * not grow RAM forever. Overflow is reported, not silent.
     */
    private fun enqueuePendingText(text: String): Boolean {
        if (pendingTexts.size() >= MAX_PENDING_TEXTS) {
            logEvent("pending_text_queue_full",
                "size=${pendingTexts.size()}")
            _errorMessage.value =
                "Bahut saare message queue me hain. " +
                    "Connect hone ke baad bhejo."
            return false
        }
        pendingTexts.enqueue(text)
        return true
    }

    /**
     * Queues trailing wake-word PCM (16 kHz PCM16 mono, the
     * exact format [startMic] streams) into this session.
     * Connected: sent immediately in 100 ms realtimeInput
     * chunks via the same [LiveProtocol.buildAudioChunkJson]
     * path as live mic frames. Not yet connected (connecting,
     * error/reconnecting, disconnected): buffered with a hard
     * 3 s cap and 15 s TTL, flushed on setupComplete. The
     * caller (wake service/orb) drives connect/retry; this
     * never connects on its own. Returns bytes accepted
     * (sent now + buffered for later); a chunk the socket
     * rejects is buffered, not counted as sent (v1.5.18).
     */
    fun queueWakeAudio(pcmBytes: ByteArray): Int {
        if (pcmBytes.isEmpty()) return 0
        touchActivity()
        val socket = webSocket
        val generation = sessionGeneration.get()
        if (setupComplete && socket != null) {
            val capped = WakeAudioBuffer.cap(pcmBytes)
            val chunks = WakeAudioBuffer.chunks(capped)
            var sentBytes = 0
            for ((index, chunk) in chunks.withIndex()) {
                if (generation != sessionGeneration.get()) {
                    logEvent("wake_audio_stale_dropped",
                        "sent=$sentBytes")
                    return sentBytes
                }
                if (!sendChecked(
                        socket,
                        LiveProtocol.buildAudioChunkJson(
                            chunk, chunk.size
                        ),
                        "wake_audio"
                    )
                ) {
                    // Buffer the unsent remainder for the next
                    // setupComplete instead of dropping the
                    // one-breath command on the floor.
                    val rest = chunks.drop(index)
                        .fold(ByteArray(0)) { acc, part -> acc + part }
                    val buffered = pendingWakeAudio.offer(
                        rest, System.currentTimeMillis()
                    )
                    logEvent("wake_audio_rebuffered",
                        "sent=$sentBytes buffered=$buffered")
                    return sentBytes + buffered
                }
                sentBytes += chunk.size
            }
            return sentBytes
        }
        return pendingWakeAudio.offer(
            pcmBytes, System.currentTimeMillis()
        )
    }

    /** Flush buffered wake audio; setupComplete only. */
    private fun flushPendingWakeAudio() {
        val socket = webSocket ?: return
        if (!setupComplete) return
        val generation = sessionGeneration.get()
        val chunks = pendingWakeAudio.drain(
            System.currentTimeMillis()
        )
        for ((index, chunk) in chunks.withIndex()) {
            if (generation != sessionGeneration.get()) {
                // Superseded/manual disconnect: never resurrect
                // a discarded one-breath command into a later
                // session.
                logEvent("wake_audio_flush_stale_dropped",
                    "chunks=${chunks.size - index}")
                return
            }
            if (!sendChecked(
                    socket,
                    LiveProtocol.buildAudioChunkJson(
                        chunk, chunk.size
                    ),
                    "wake_audio_flush"
                )
            ) {
                val rest = chunks.drop(index)
                    .fold(ByteArray(0)) { acc, part -> acc + part }
                pendingWakeAudio.offer(
                    rest, System.currentTimeMillis()
                )
                logEvent("wake_audio_flush_rebuffered",
                    "chunks=${chunks.size - index}")
                return
            }
        }
    }

    private fun flushPendingTexts() {
        val socket = webSocket ?: return
        if (!setupComplete) return
        val generation = sessionGeneration.get()
        val texts = pendingTexts.drain()
        for ((index, text) in texts.withIndex()) {
            if (!isCurrent(socket, generation) ||
                !sendChecked(
                    socket,
                    LiveProtocol.buildClientContentJson(text),
                    "text_flush"
                )
            ) {
                // Re-queue the failed text and everything after
                // it, in order, for the next setupComplete.
                texts.drop(index).forEach { pendingTexts.enqueue(it) }
                logEvent("text_flush_requeued",
                    "count=${texts.size - index}")
                return
            }
        }
    }

    /** Starts mic streaming. Caller ensures RECORD_AUDIO is granted. */
    fun startMic(): Boolean {
        synchronized(lifecycleLock) {
            if (!setupComplete || webSocket == null) {
                _errorMessage.value = "Connect first, then tap the mic."
                _micActive.value = false
                return false
            }
            val generation = sessionGeneration.get()
            // Fresh run/ring per mic session; the learned
            // room noise floor survives (same room).
            micVadGate.reset()
            val started = try {
                audioEngine.startMic { frame ->
                    // Frames from a superseded session (rapid
                    // disconnect/reconnect) never enter the new
                    // session's socket.
                    if (generation != sessionGeneration.get() ||
                        !setupComplete
                    ) {
                        return@startMic
                    }
                    val socket = webSocket ?: return@startMic
                    // VAD gate (v1.5.27): drop silence, fan/
                    // ambient noise and — hard-muted for the
                    // whole playback + 900 ms echo tail —
                    // Nova's own Live/TTS speaker echo, so
                    // she never starts speaking by herself.
                    val nowMs = System.currentTimeMillis()
                    val ttsActive = try {
                        externalPlaybackActive()
                    } catch (error: Exception) {
                        logEvent(
                            "external_playback_check_failed",
                            "error=" +
                                error.javaClass.simpleName
                        )
                        false
                    }
                    val playbackEndsAtMs = maxOf(
                        audioEngine.playbackEndsAtMs(),
                        if (ttsActive) nowMs else 0L
                    )
                    val gated = micVadGate.process(
                        frame, nowMs, playbackEndsAtMs
                    )
                    if (gated.framesToSend.isEmpty()) {
                        return@startMic
                    }
                    // Only real speech counts as activity:
                    // an open mic in a silent room must not
                    // hold the session (and idle watchdog)
                    // open forever.
                    touchActivity()
                    gated.framesToSend.forEach { sendFrame ->
                        sendChecked(
                            socket,
                            LiveProtocol.buildAudioChunkJson(
                                sendFrame, sendFrame.size
                            ),
                            "mic_frame"
                        )
                    }
                }
            } catch (error: Exception) {
                logEvent("mic_start_failed",
                    "error=${error.javaClass.simpleName}")
                false
            }
            if (!started) {
                _errorMessage.value =
                    "Microphone could not start. Check mic permission and retry."
                _micActive.value = false
                return false
            }
            // Disconnect may have raced the engine start on
            // another thread; never claim Listening for a dead
            // session or leave the mic running into nothing.
            if (generation != sessionGeneration.get() ||
                !setupComplete
            ) {
                audioEngine.stopMic()
                _micActive.value = false
                return false
            }
            _micActive.value = true
            return true
        }
    }

    fun stopMic() {
        synchronized(lifecycleLock) { stopMicLocked() }
    }

    /** Caller holds [lifecycleLock]. */
    private fun stopMicLocked() {
        try {
            audioEngine.stopMic()
        } catch (error: Exception) {
            logEvent("mic_stop_failed",
                "error=${error.javaClass.simpleName}")
        }
        // No candidate run/pre-roll may leak into the next
        // mic session (learned noise floor is kept).
        micVadGate.reset()
        _micActive.value = false
        finalizePartial(ChatRole.USER)
    }

    fun reportMicPermissionDenied() {
        _errorMessage.value =
            "Microphone permission denied. Allow it to talk to Nova, " +
                "or type instead."
    }

    fun clearError() { _errorMessage.value = null }
    fun clearAccessibilityBanner() { _accessibilityNeeded.value = false }
    fun clearConfirmation() { _confirmationNeeded.value = null }
    fun showAccessibilityBanner() { _accessibilityNeeded.value = true }
    fun showConfirmation(text: String) { _confirmationNeeded.value = text }

    private fun transition(event: ConnectionEvent) {
        // Atomic read-modify-write: callbacks on OkHttp threads
        // race UI-thread connect/disconnect, and a plain
        // value=next(value) pair could lose a transition.
        _connectionState.update { current ->
            nextConnectionState(current, event)
        }
    }

    private fun touchActivity() {
        lastActivityAtMs.set(System.currentTimeMillis())
    }

    private fun startIdleWatchdog() {
        val generation = sessionGeneration.get()
        idleJob?.cancel()
        touchActivity()
        idleJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(IDLE_CHECK_MS)
                // A watchdog from a replaced session must never
                // disconnect its successor.
                if (generation != sessionGeneration.get()) break
                val idleFor = System.currentTimeMillis() - lastActivityAtMs.get()
                if (idleFor >= IDLE_TIMEOUT_MS &&
                    _connectionState.value == ConnectionState.CONNECTED
                ) {
                    disconnect(
                        "Disconnected after 2 minutes idle. Tap to reconnect."
                    )
                    break
                }
            }
        }
    }

    /**
     * Appends one bubble with a hard cap: a long session (or a
     * runaway transcript stream) must not grow the list — and
     * every O(n) transcript update over it — without bound.
     * Oldest bubbles drop first; the live partial is last and
     * therefore always kept.
     */
    private fun appendMessage(message: ChatMessage) {
        _messages.update { list ->
            val next = list + message
            if (next.size > MAX_MESSAGES) {
                next.takeLast(MAX_MESSAGES)
            } else {
                next
            }
        }
    }

    private fun appendTranscript(role: ChatRole, chunk: String) {
        _messages.update { list ->
            val last = list.lastOrNull()
            val next = if (last != null && last.role == role &&
                last.partial
            ) {
                list.dropLast(1) + last.copy(text = last.text + chunk)
            } else {
                list + ChatMessage(
                    role = role, text = chunk, partial = true
                )
            }
            if (next.size > MAX_MESSAGES) {
                next.takeLast(MAX_MESSAGES)
            } else {
                next
            }
        }
    }

    private fun finalizePartial(role: ChatRole) {
        _messages.update { list ->
            list.map {
                if (it.role == role && it.partial) it.copy(partial = false)
                else it
            }
        }
    }

    private inner class Listener(
        private val generation: Long,
        private val model: String,
        private val voiceName: String,
        private val includeSpeechConfig: Boolean,
        private val listenerStudyMode: Boolean,
        private val listenerProfile: StudyProfile?,
        private val includeThinkingConfig: Boolean = true
    ) : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isCurrent(webSocket, generation)) {
                logEvent("ws_open_stale_dropped")
                closeQuietly(webSocket, 1000, "stale session")
                return
            }
            val setup = try {
                LiveProtocol.buildSetupJson(
                    model, voiceName, includeSpeechConfig,
                    studyMode = listenerStudyMode,
                    includeThinkingConfig = includeThinkingConfig,
                    profile = listenerProfile,
                    language = languageMode,
                    brainContext = runCatching {
                        brainContextProvider()
                    }.onFailure { error ->
                        logEvent(
                            "brain_context_provider_failed",
                            "error=" +
                                error.javaClass.simpleName
                        )
                    }.getOrDefault("").also { block ->
                        logEvent(
                            "brain_context_injected",
                            "chars=${block.length} " +
                                "mode=$personaMode"
                        )
                    },
                    personaMode = personaMode,
                    gfPrompt = gfPrompt,
                    toolsEnabled = personaToolsEnabled
                )
            } catch (error: Exception) {
                logEvent("setup_build_failed",
                    "error=${error.javaClass.simpleName}")
                handleTransportFailure(
                    webSocket,
                    LiveProtocol.friendlyError(null, error.message)
                )
                closeQuietly(webSocket, 1000, "setup build failed")
                return
            }
            if (!sendChecked(webSocket, setup, "setup")) {
                handleTransportFailure(
                    webSocket,
                    "Connection setup bhej nahi paya. " +
                        "Dobara connect kar raha hai."
                )
                closeQuietly(webSocket, 1000, "setup send failed")
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleServerText(webSocket, text)
        }

        /**
         * CRITICAL: Gemini Live sends BINARY WebSocket frames.
         * Without this override every server message (setupComplete,
         * audio, transcripts) is silently lost and the UI stays on
         * Connecting... forever.
         */
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val text = try {
                LiveProtocol.decodeBinaryFrame(bytes.toByteArray())
            } catch (error: Exception) {
                logEvent("ws_binary_decode_failed",
                    "error=${error.javaClass.simpleName}")
                return
            }
            handleServerText(webSocket, text)
        }

        private fun handleServerText(webSocket: WebSocket, text: String) {
            if (!isCurrent(webSocket, generation)) {
                logEvent("ws_message_stale_dropped")
                return
            }
            val events = try {
                LiveProtocol.parseServerMessage(text)
            } catch (error: Exception) {
                logEvent("ws_message_parse_failed",
                    "error=${error.javaClass.simpleName}")
                return
            }
            events.forEach { event ->
                // One bad event (or a throwing UI callback) must
                // not kill the OkHttp thread or eat later events.
                try {
                    handleEvent(webSocket, event)
                } catch (error: Exception) {
                    logEvent("ws_event_handle_failed",
                        "event=${event.javaClass.simpleName} " +
                            "error=${error.javaClass.simpleName}")
                }
            }
        }

        private fun handleEvent(webSocket: WebSocket, event: ServerEvent) {
            // Generation guard for EVERY event type: a stale
            // socket's audio/transcript/interrupt/tool events
            // never act on the current session.
            if (!isCurrent(webSocket, generation)) {
                logEvent(
                    "ws_event_stale_dropped",
                    "event=${event.javaClass.simpleName}"
                )
                return
            }
            when (event) {
                ServerEvent.SetupComplete -> synchronized(
                    lifecycleLock
                ) {
                    if (!isCurrent(webSocket, generation)) {
                        logEvent("setup_complete_stale_dropped")
                        return@synchronized
                    }
                    if (setupComplete) {
                        logEvent("setup_complete_duplicate")
                        return@synchronized
                    }
                    setupComplete = true
                    reconnectAttempts = 0
                    awaitingNetwork = false
                    setupTimeoutJob?.cancel()
                    _errorMessage.value = null
                    transition(ConnectionEvent.SETUP_COMPLETE)
                    startIdleWatchdog()
                    // Never auto-greet / auto-speak on
                    // connect (v1.5.27): only user-originated
                    // input is flushed here — verified wake
                    // audio and typed texts. Nova speaks
                    // first only after a mic tap or a
                    // verified "Hey Nova".
                    // Wake audio first: it was spoken before
                    // any queued text / live mic audio.
                    flushPendingWakeAudio()
                    flushPendingTexts()
                }
                is ServerEvent.AudioChunk -> {
                    // Stale-session audio never plays after a
                    // disconnect/reconnect (v1.5.22).
                    if (!isCurrent(webSocket, generation)) {
                        logEvent("audio_stale_dropped")
                        return
                    }
                    touchActivity()
                    audioEngine.playBase64Pcm(event.base64Pcm)
                }
                is ServerEvent.InputTranscript -> {
                    if (!isCurrent(webSocket, generation)) return
                    touchActivity()
                    synchronized(userTurnBuffer) {
                        if (userTurnBuffer.isEmpty()) {
                            userTurnStartedAtMs =
                                System.currentTimeMillis()
                        }
                        userTurnBuffer.append(event.text)
                    }
                    appendTranscript(ChatRole.USER, event.text)
                }
                is ServerEvent.OutputTranscript -> {
                    if (!isCurrent(webSocket, generation)) return
                    touchActivity()
                    // Model reply started = user turn is
                    // finished (v1.5.27): finalize the user
                    // transcript NOW so the deterministic
                    // mode-switch intercept in the container
                    // fires alongside the reply, not only at
                    // TurnComplete (which an interrupt could
                    // delay past the whole GF reply).
                    finalizePartial(ChatRole.USER)
                    appendTranscript(ChatRole.SHADOW, event.text)
                }
                ServerEvent.Interrupted -> {
                    // Barge-in: user spoke over Nova. If tools
                    // were running this is an emergency stop:
                    // cancel queued actions/settle waits and
                    // confirm visibly.
                    val hadActiveTools = synchronized(toolJobs) {
                        toolJobs.any { it.isActive }
                    }
                    if (hadActiveTools) {
                        cancelActiveTools()
                        try {
                            onEmergencyStop()
                        } catch (error: Exception) {
                            logEvent("emergency_stop_callback_failed",
                                "error=${error.javaClass.simpleName}")
                        }
                        appendMessage(
                            ChatMessage(
                                role = ChatRole.SHADOW,
                                text = "Theek hai, ruk gaya. " +
                                    "Batao ab kya karna hai?"
                            )
                        )
                    }
                    audioEngine.flushPlayback()
                    // The interrupting user turn is complete
                    // enough to finalize (v1.5.27): a switch
                    // phrase spoken over Nova must still hit
                    // the deterministic intercept.
                    finalizePartial(ChatRole.USER)
                    // Offline TTS must not talk over the user.
                    try {
                        onBargeIn()
                    } catch (error: Exception) {
                        logEvent("barge_in_callback_failed",
                            "error=${error.javaClass.simpleName}")
                    }
                    finalizePartial(ChatRole.SHADOW)
                }
                ServerEvent.TurnComplete -> {
                    finalizePartial(ChatRole.USER)
                    finalizePartial(ChatRole.SHADOW)
                    val userTurn = synchronized(userTurnBuffer) {
                        val text = userTurnBuffer.toString()
                        userTurnBuffer.setLength(0)
                        text
                    }
                    if (userTurn.isNotBlank()) {
                        notifyCompletedUserTurn(userTurn)
                        try {
                            onUserInstruction(
                                userTurn, userTurnStartedAtMs
                            )
                        } catch (error: Exception) {
                            logEvent(
                                "user_instruction_callback_failed",
                                "error=" +
                                    error.javaClass.simpleName
                            )
                        }
                    }
                }
                is ServerEvent.ToolCalls -> {
                    if (!isCurrent(webSocket, generation)) {
                        logEvent("tool_calls_stale_dropped",
                            "count=${event.calls.size}")
                        return
                    }
                    touchActivity()
                    // User turn finished (v1.5.27): finalize
                    // so the mode-switch intercept and the
                    // switch_persona_mode tool cannot both
                    // be left half-fired.
                    finalizePartial(ChatRole.USER)
                    event.calls.forEach { call ->
                        dispatchToolCall(webSocket, call)
                    }
                }
                is ServerEvent.ServerError -> {
                    // Surface exactly; the socket close/timeout
                    // path owns reconnect so a non-fatal server
                    // error does not tear down a working session.
                    logEvent("server_error",
                        "setupComplete=$setupComplete")
                    _errorMessage.value = event.message
                }
                ServerEvent.Ignored -> Unit
            }
        }

        /**
         * One tool call, dispatched generically through
         * [toolExecutor] (result format is the executor's
         * contract, untouched here). Calls run one at a time in
         * arrival order behind [toolMutex] so rapid commands
         * cannot race each other on the device; the job is
         * registered before it starts so an emergency stop can
         * never miss it; a response that cannot be sent is
         * reported, never claimed delivered.
         */
        private fun dispatchToolCall(
            socket: WebSocket,
            call: ToolCall
        ) {
            val queued = synchronized(toolJobs) { toolJobs.size }
            if (queued >= MAX_TOOL_JOBS) {
                logEvent("tool_queue_full", "queued=$queued")
                _errorMessage.value =
                    "Bahut saare kaam ek saath aa gaye. " +
                        "Ek-ek karke bolo."
                sendChecked(
                    socket,
                    LiveProtocol.buildToolResponseJson(
                        call,
                        ToolOutcome(
                            ToolDecision.EXECUTE,
                            "Tool queue full; try again."
                        )
                    ),
                    "tool_response_queue_full"
                )
                return
            }
            // switch_persona_mode (v1.5.27) is a fast local
            // switch, not a device action: it bypasses the
            // tool queue and is NOT registered in toolJobs,
            // because its own execution tears down this
            // session (disconnectLocked cancels registered
            // tool jobs — it must not cancel itself
            // mid-switch).
            val isPersonaSwitch = call.name ==
                com.shadow.agent.persona.PersonaLogic
                    .SWITCH_TOOL_NAME
            val job = scope.launch(
                Dispatchers.Default,
                start = kotlinx.coroutines.CoroutineStart.LAZY
            ) {
                val outcome = try {
                    if (isPersonaSwitch) {
                        toolExecutor(call)
                    } else {
                        toolMutex.withLock { toolExecutor(call) }
                    }
                } catch (error: kotlinx.coroutines
                    .CancellationException
                ) {
                    logEvent("tool_cancelled", "tool=${call.name}")
                    // Cancelled tools still send a toolResponse
                    // (v1.5.22) so the session never stalls
                    // waiting for a call id that will never
                    // answer. Only on the still-current socket.
                    if (isCurrent(socket, generation)) {
                        sendChecked(
                            socket,
                            LiveProtocol.buildToolResponseJson(
                                call,
                                ToolOutcome(
                                    ToolDecision.EXECUTE,
                                    "Tool cancelled by the user " +
                                        "(emergency stop). Do " +
                                        "not continue the " +
                                        "previous task."
                                )
                            ),
                            "tool_response_cancelled"
                        )
                    }
                    throw error
                } catch (error: Exception) {
                    logEvent("tool_failed",
                        "tool=${call.name} " +
                            "error=${error.javaClass.simpleName}")
                    ToolOutcome(
                        ToolDecision.EXECUTE,
                        "Tool failed: " +
                            (error.message ?: "unknown error")
                    )
                }
                if (!isCurrent(socket, generation)) {
                    // Session replaced while the tool ran: the new
                    // session never issued this call id, so the
                    // result is reported locally, not injected.
                    logEvent("tool_response_stale_session",
                        "tool=${call.name}")
                    // switch_persona_mode (v1.5.27) replaces
                    // the session BY DESIGN (teardown +
                    // reconnect with the new mode): that is
                    // success, not an error to surface.
                    if (call.name != com.shadow.agent.persona
                            .PersonaLogic.SWITCH_TOOL_NAME
                    ) {
                        _errorMessage.value =
                            "Connection badal gaya, isliye " +
                                "pichhle kaam ka result " +
                                "nahi bheja gaya."
                    }
                    return@launch
                }
                val sent = sendChecked(
                    socket,
                    LiveProtocol.buildToolResponseJson(call, outcome),
                    "tool_response"
                )
                if (!sent) {
                    _errorMessage.value =
                        "Kaam ho gaya par result Gemini ko nahi " +
                            "bheja gaya. Connection check karo."
                }
            }
            if (!isPersonaSwitch) {
                synchronized(toolJobs) { toolJobs += job }
                job.invokeOnCompletion {
                    synchronized(toolJobs) { toolJobs -= job }
                }
            }
            job.start()
        }

        override fun onFailure(
            webSocket: WebSocket,
            t: Throwable,
            response: Response?
        ) {
            synchronized(lifecycleLock) {
                if (!isCurrent(webSocket, generation)) return
                val wasSetup = setupComplete
                clearSocketLocked()
                logEvent("ws_failure",
                    "http=${response?.code} setupComplete=$wasSetup " +
                        "error=${t.javaClass.simpleName}")
                // Bare-setup fallback only for a real HTTP setup
                // rejection. A plain transport drop (no response)
                // goes straight to backoff instead of burning an
                // immediate extra socket on a dead network.
                if (!wasSetup && response != null &&
                    trySpeechConfigFallbackLocked()
                ) return
                transition(ConnectionEvent.TRANSPORT_FAILURE)
                _errorMessage.value = LiveProtocol.friendlyError(
                    response?.code, t.message
                )
                scheduleReconnectLocked()
            }
        }

        override fun onClosing(
            webSocket: WebSocket,
            code: Int,
            reason: String
        ) {
            // Acknowledge so onClosed fires promptly with the code.
            closeQuietly(webSocket, code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(lifecycleLock) {
                if (!isCurrent(webSocket, generation)) return
                val wasSetup = setupComplete
                clearSocketLocked()
                logEvent("ws_closed",
                    "code=$code setupComplete=$wasSetup " +
                        "userWantsSession=$userWantsSession")
                if (code == 1000 && !userWantsSession) {
                    transition(ConnectionEvent.DISCONNECT_REQUESTED)
                    return
                }
                // Setup rejected (e.g. invalid voice/thinking
                // level): one fallback retry without the optional
                // speech and thinking configs before surfacing
                // the exact error.
                if (!wasSetup && (code == 1007 || code == 1008) &&
                    trySpeechConfigFallbackLocked()
                ) return
                if (code == 1000) {
                    // Server ended a wanted session (e.g. session
                    // limit): auto-reconnect with backoff instead
                    // of stranding the user on Disconnected.
                    transition(ConnectionEvent.SOCKET_CLOSED)
                    _errorMessage.value =
                        "Session band ho gaya. Nova khud dobara " +
                            "connect kar raha hai."
                    scheduleReconnectLocked()
                    return
                }
                transition(ConnectionEvent.SOCKET_CLOSED)
                _errorMessage.value =
                    LiveProtocol.closeErrorMessage(code, reason)
                scheduleReconnectLocked()
            }
        }

        /**
         * Caller holds [lifecycleLock]; detaches this socket.
         * Transport failure stops playback AND tools and
         * bumps the generation (v1.5.22), so no stale event
         * from the dead socket can play audio, run a tool, or
         * answer into the next session.
         */
        private fun clearSocketLocked() {
            sessionGeneration.incrementAndGet()
            setupComplete = false
            setupTimeoutJob?.cancel()
            setupTimeoutJob = null
            idleJob?.cancel()
            idleJob = null
            this@GeminiLiveClient.webSocket = null
            cancelActiveTools()
            audioEngine.flushPlayback()
            synchronized(userTurnBuffer) {
                userTurnBuffer.setLength(0)
            }
            stopMicLocked()
            stopRouterLogged()
        }

        /** Setup send/build failure: ERROR + backoff reconnect. */
        private fun handleTransportFailure(
            socket: WebSocket,
            message: String
        ) {
            synchronized(lifecycleLock) {
                if (!isCurrent(socket, generation)) return
                clearSocketLocked()
                transition(ConnectionEvent.TRANSPORT_FAILURE)
                _errorMessage.value = message
                scheduleReconnectLocked()
            }
        }

        /**
         * Returns true if a bare-setup retry was started.
         * Caller holds [lifecycleLock] and has detached the old
         * socket. Never resurrects a session the user ended.
         */
        private fun trySpeechConfigFallbackLocked(): Boolean {
            if (!includeSpeechConfig || speechConfigFallbackTried ||
                !userWantsSession
            ) {
                return false
            }
            speechConfigFallbackTried = true
            logEvent("speech_config_fallback")
            return openSocketLocked(
                includeSpeechConfig = false,
                includeThinkingConfig = false
            )
        }
    }

    /**
     * Jittered exponential-backoff reconnect (v1.5.4): 1s/2s/4s/8s,
     * max 4 attempts, paused while offline (NetworkCallback resumes
     * it the moment a network returns). Stale pre-drop TTS audio is
     * flushed before every attempt so Nova never replays garbled
     * speech. Manual disconnect cancels everything.
     *
     * v1.5.18: caller holds [lifecycleLock]; each schedule takes a
     * token so a superseded job can never open a second socket
     * over a session the user already reconnected manually, the
     * offline branch cancels any pending job, and exhaustion
     * leaves the session in ERROR where a network return (or
     * Retry / typed text / wake) starts a fresh capped cycle.
     */
    private fun scheduleReconnectLocked(immediate: Boolean = false) {
        if (!userWantsSession || lastApiKey.isNullOrBlank()) return
        if (_connectionState.value == ConnectionState.CONNECTED ||
            _connectionState.value == ConnectionState.CONNECTING
        ) {
            return
        }
        if (!BackoffPolicy.canRetry(reconnectAttempts)) {
            logEvent("reconnect_exhausted",
                "attempts=$reconnectAttempts")
            _errorMessage.value =
                "Connection baar-baar toot raha hai. Internet " +
                    "check karke Retry dabao."
            return
        }
        val online = try {
            networkMonitor?.isOnline() ?: true
        } catch (error: Exception) {
            logEvent("network_check_failed",
                "error=${error.javaClass.simpleName}")
            true
        }
        if (!online && !immediate) {
            // Pause offline: zero radio/battery burn, attempts kept.
            cancelReconnectLocked()
            awaitingNetwork = true
            try {
                networkMonitor?.start()
            } catch (error: Exception) {
                logEvent("network_monitor_start_failed",
                    "error=${error.javaClass.simpleName}")
            }
            _errorMessage.value =
                "Internet gaya hai. Wapas aate hi Nova khud " +
                    "connect ho jayega."
            return
        }
        val attempt = reconnectAttempts + 1
        val jitter = (kotlin.random.Random.nextDouble() * 2.0) - 1.0
        val delayMs = if (immediate) {
            0L
        } else {
            BackoffPolicy.delayMs(attempt, jitter) ?: run {
                logEvent("reconnect_no_delay", "attempt=$attempt")
                return
            }
        }
        val token = reconnectToken.incrementAndGet()
        reconnectJob?.cancel()
        logEvent("reconnect_scheduled",
            "attempt=$attempt delayMs=$delayMs")
        reconnectJob = scope.launch(Dispatchers.Default) {
            if (delayMs > 0) delay(delayMs)
            synchronized(lifecycleLock) {
                if (token != reconnectToken.get() ||
                    !userWantsSession
                ) {
                    return@synchronized
                }
                if (_connectionState.value ==
                    ConnectionState.CONNECTED ||
                    _connectionState.value ==
                    ConnectionState.CONNECTING
                ) {
                    return@synchronized
                }
                val stillOnline = try {
                    networkMonitor?.isOnline() ?: true
                } catch (error: Exception) {
                    logEvent("network_check_failed",
                        "error=${error.javaClass.simpleName}")
                    true
                }
                if (!stillOnline) {
                    awaitingNetwork = true
                    _errorMessage.value =
                        "Internet gaya hai. Wapas aate hi Nova " +
                            "khud connect ho jayega."
                    return@synchronized
                }
                reconnectAttempts = attempt
                audioEngine.flushPlayback() // discard stale PCM
                speechConfigFallbackTried = false
                openSocketLocked(includeSpeechConfig = true)
            }
        }
    }

    /**
     * Appends an offline local-command exchange to the transcript
     * (v1.5.4): the typed command and Nova's on-device reply, with
     * zero cloud round-trip.
     */
    fun appendLocalExchange(userText: String, reply: String) {
        notifyCompletedUserTurn(userText)
        finalizePartial(ChatRole.USER)
        finalizePartial(ChatRole.SHADOW)
        appendMessage(ChatMessage(role = ChatRole.USER, text = userText))
        appendMessage(ChatMessage(role = ChatRole.SHADOW, text = reply))
        touchActivity()
    }

    /**
     * Settings "Test Connection": real WebSocket handshake with the
     * saved key/model. Returns "Connected ✓ (setupComplete in X ms)"
     * or the exact code + reason. Always closes its socket.
     */
    suspend fun testConnection(
        apiKey: String,
        model: String,
        voiceName: String
    ): Result<String> {
        if (apiKey.isBlank()) {
            return Result.failure(
                IllegalStateException("API key missing hai.")
            )
        }
        val startedAt = System.currentTimeMillis()
        val result = withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                // Exactly one terminal result wins; every path
                // closes the test socket (v1.5.18: a server error
                // or a normal close before setupComplete used to
                // hang until timeout, and resume raced it).
                val resumed = AtomicBoolean(false)
                val socketRef = AtomicReference<WebSocket?>(null)
                fun finish(outcome: Result<String>) {
                    if (!resumed.compareAndSet(false, true)) return
                    socketRef.get()?.let { socket ->
                        closeQuietly(socket, 1000, "test done")
                    }
                    if (cont.isActive) cont.resume(outcome)
                }
                val request = try {
                    Request.Builder()
                        .url("$ENDPOINT?key=${apiKey.trim()}")
                        .build()
                } catch (error: Exception) {
                    logEvent("test_connection_request_failed",
                        "error=${error.javaClass.simpleName}")
                    finish(
                        Result.failure(
                            IllegalStateException(
                                LiveProtocol.friendlyError(
                                    null, error.message
                                )
                            )
                        )
                    )
                    return@suspendCancellableCoroutine
                }
                val socket = try {
                    httpClient.newWebSocket(
                        request,
                        object : WebSocketListener() {
                            override fun onOpen(
                                webSocket: WebSocket,
                                response: Response
                            ) {
                                val setup = try {
                                    LiveProtocol.buildSetupJson(
                                        model,
                                        LiveProtocol.sanitizeVoice(
                                            voiceName
                                        )
                                    )
                                } catch (error: Exception) {
                                    logEvent(
                                        "test_setup_build_failed",
                                        "error=" +
                                            error.javaClass.simpleName
                                    )
                                    finish(
                                        Result.failure(
                                            IllegalStateException(
                                                LiveProtocol
                                                    .friendlyError(
                                                        null,
                                                        error.message
                                                    )
                                            )
                                        )
                                    )
                                    return
                                }
                                if (!sendChecked(
                                        webSocket, setup, "test_setup"
                                    )
                                ) {
                                    finish(
                                        Result.failure(
                                            IllegalStateException(
                                                "Connection setup " +
                                                    "bhej nahi paya."
                                            )
                                        )
                                    )
                                }
                            }

                            private fun onText(text: String) {
                                val events = try {
                                    LiveProtocol.parseServerMessage(
                                        text
                                    )
                                } catch (error: Exception) {
                                    logEvent(
                                        "test_message_parse_failed",
                                        "error=" +
                                            error.javaClass.simpleName
                                    )
                                    return
                                }
                                val serverError = events
                                    .filterIsInstance<
                                        ServerEvent.ServerError>()
                                    .firstOrNull()
                                if (serverError != null) {
                                    finish(
                                        Result.failure(
                                            IllegalStateException(
                                                serverError.message
                                            )
                                        )
                                    )
                                    return
                                }
                                if (events.contains(
                                        ServerEvent.SetupComplete
                                    )
                                ) {
                                    val ms =
                                        System.currentTimeMillis() -
                                            startedAt
                                    finish(
                                        Result.success(
                                            "Connected ✓ " +
                                                "(setupComplete in " +
                                                "$ms ms)"
                                        )
                                    )
                                }
                            }

                            override fun onMessage(
                                webSocket: WebSocket,
                                text: String
                            ) = onText(text)

                            override fun onMessage(
                                webSocket: WebSocket,
                                bytes: ByteString
                            ) {
                                val text = try {
                                    LiveProtocol.decodeBinaryFrame(
                                        bytes.toByteArray()
                                    )
                                } catch (error: Exception) {
                                    logEvent(
                                        "test_binary_decode_failed",
                                        "error=" +
                                            error.javaClass.simpleName
                                    )
                                    return
                                }
                                onText(text)
                            }

                            override fun onClosing(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String
                            ) {
                                closeQuietly(webSocket, code, reason)
                            }

                            override fun onClosed(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String
                            ) {
                                // Any close before setupComplete is
                                // the result, including a normal
                                // 1000 (no timeout hang).
                                finish(
                                    Result.failure(
                                        IllegalStateException(
                                            LiveProtocol
                                                .closeErrorMessage(
                                                    code, reason
                                                )
                                        )
                                    )
                                )
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?
                            ) {
                                finish(
                                    Result.failure(
                                        IllegalStateException(
                                            LiveProtocol.friendlyError(
                                                response?.code, t.message
                                            )
                                        )
                                    )
                                )
                            }
                        }
                    )
                } catch (error: Exception) {
                    logEvent("test_connection_open_failed",
                        "error=${error.javaClass.simpleName}")
                    finish(
                        Result.failure(
                            IllegalStateException(
                                LiveProtocol.friendlyError(
                                    null, error.message
                                )
                            )
                        )
                    )
                    return@suspendCancellableCoroutine
                }
                socketRef.set(socket)
                // A callback may have finished before the socket
                // reference landed; close it here in that case.
                if (resumed.get()) {
                    closeQuietly(socket, 1000, "test done")
                }
                cont.invokeOnCancellation {
                    resumed.set(true)
                    try {
                        socket.cancel()
                    } catch (error: Exception) {
                        logEvent("test_socket_cancel_failed",
                            "error=${error.javaClass.simpleName}")
                    }
                }
            }
        }
        if (result == null) {
            logEvent("test_connection_timeout")
        }
        return result ?: Result.failure(
            IllegalStateException(LiveProtocol.SETUP_TIMEOUT_MESSAGE)
        )
    }

    companion object {
        private const val TAG = "NovaGeminiLive"
        private const val MAX_MESSAGES = 200
        private const val MAX_PENDING_TEXTS = 50
        private const val MAX_TOOL_JOBS = 16
        private const val SETUP_TIMEOUT_MS = 10_000L
        private const val ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/" +
                "google.ai.generativelanguage.v1beta." +
                "GenerativeService.BidiGenerateContent"
        private const val IDLE_TIMEOUT_MS = 120_000L
        private const val IDLE_CHECK_MS = 5_000L
    }
}

/**
 * Capped, expiring buffer for trailing wake-word PCM waiting
 * for a Gemini Live setupComplete (v1.5.17). RAM only.
 *
 * Cap: at most [MAX_BYTES] (3 s of 16 kHz PCM16 mono) — older
 * audio is dropped from the front, keeping the trailing
 * command. TTL: audio older than [TTL_MS] at drain time is
 * discarded, never replayed stale into a later session. A new
 * wake replaces any previous buffered audio. Pure and
 * unit-tested; chunking matches the 100 ms live mic frames.
 */
class WakeAudioBuffer(
    private val capBytes: Int = MAX_BYTES,
    private val ttlMs: Long = TTL_MS
) {
    private var heldChunks: List<ByteArray> = emptyList()
    private var queuedAtMs: Long = 0L

    val pendingBytes: Int
        @Synchronized get() = heldChunks.sumOf { it.size }

    /** Buffers [pcmBytes] (trailing cap kept); returns bytes held. */
    @Synchronized
    fun offer(pcmBytes: ByteArray, nowMs: Long): Int {
        val capped = cap(pcmBytes, capBytes)
        heldChunks = chunks(capped)
        queuedAtMs = nowMs
        return pendingBytes
    }

    /**
     * Returns buffered chunks oldest-first and clears, or an
     * empty list when nothing is held or the TTL has expired.
     */
    @Synchronized
    fun drain(nowMs: Long): List<ByteArray> {
        val held = heldChunks
        val expired = held.isNotEmpty() &&
            nowMs - queuedAtMs > ttlMs
        heldChunks = emptyList()
        queuedAtMs = 0L
        return if (expired) emptyList() else held
    }

    @Synchronized
    fun clear() {
        heldChunks = emptyList()
        queuedAtMs = 0L
    }

    companion object {
        const val MAX_BYTES = 96_000 // 3 s * 16 kHz * 2 bytes
        const val TTL_MS = 15_000L
        const val CHUNK_BYTES = AudioEngine.MIC_FRAME_BYTES

        /** Trailing [capBytes] at most, whole PCM16 samples. */
        fun cap(
            pcmBytes: ByteArray,
            capBytes: Int = MAX_BYTES
        ): ByteArray {
            val safeCap = capBytes.coerceAtLeast(0)
            var bytes = pcmBytes
            if (bytes.size > safeCap) {
                bytes = bytes.copyOfRange(
                    bytes.size - safeCap, bytes.size
                )
            }
            if (bytes.size % 2 != 0) {
                bytes = bytes.copyOf(bytes.size - 1)
            }
            return bytes
        }

        fun chunks(bytes: ByteArray): List<ByteArray> {
            if (bytes.isEmpty()) return emptyList()
            val out = mutableListOf<ByteArray>()
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(offset + CHUNK_BYTES, bytes.size)
                out += bytes.copyOfRange(offset, end)
                offset = end
            }
            return out
        }
    }
}
