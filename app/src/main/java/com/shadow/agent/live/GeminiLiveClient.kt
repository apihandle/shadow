package com.shadow.agent.live

import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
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
    private val audioRouter: NovaAudioRouter? = null
) {

    private val _connectionState =
        MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> =
        _connectionState.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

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
        if (language == languageMode) return
        val state = _connectionState.value
        if (state == ConnectionState.CONNECTED ||
            state == ConnectionState.CONNECTING
        ) {
            setLanguageMode(language)
        } else {
            languageMode = language
        }
    }

    fun setLanguageMode(
        language: com.shadow.agent.language.NovaLanguage
    ) {
        if (language == languageMode) return
        languageMode = language
        val state = _connectionState.value
        if (state != ConnectionState.CONNECTED &&
            state != ConnectionState.CONNECTING
        ) return
        if (lastApiKey.isNullOrBlank()) return
        disconnect()
        speechConfigFallbackTried = false
        userWantsSession = true
        reconnectAttempts = 0
        networkMonitor?.start()
        openSocket(includeSpeechConfig = true)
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

    init {
        // Network back while a reconnect is paused offline: resume
        // immediately instead of waiting out the backoff.
        networkMonitor?.addOnAvailable {
            if (awaitingNetwork && userWantsSession) {
                awaitingNetwork = false
                scheduleReconnect(immediate = true)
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
        if (_connectionState.value == ConnectionState.CONNECTED ||
            _connectionState.value == ConnectionState.CONNECTING
        ) return
        if (apiKey.isBlank()) {
            _errorMessage.value =
                "Add your Gemini API key first (Settings), then connect."
            return
        }
        lastApiKey = apiKey.trim()
        lastModel = model
        lastVoice = LiveProtocol.sanitizeVoice(voiceName)
        this.studyMode = studyMode
        studyProfile = profile
        speechConfigFallbackTried = false
        userWantsSession = true
        reconnectAttempts = 0
        networkMonitor?.start()
        openSocket(includeSpeechConfig = true)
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
        val unchanged = studyMode == this.studyMode &&
            profile == studyProfile
        this.studyMode = studyMode
        studyProfile = profile
        val state = _connectionState.value
        if (state != ConnectionState.CONNECTED &&
            state != ConnectionState.CONNECTING
        ) return
        if (unchanged || lastApiKey.isNullOrBlank()) return
        disconnect()
        speechConfigFallbackTried = false
        userWantsSession = true
        reconnectAttempts = 0
        networkMonitor?.start()
        openSocket(includeSpeechConfig = true)
    }

    /** 1-tap Retry with the last connect params. */
    fun retry() {
        val key = lastApiKey
        if (key.isNullOrBlank()) {
            _errorMessage.value =
                "Add your Gemini API key first (Settings), then connect."
            return
        }
        if (_connectionState.value == ConnectionState.CONNECTING ||
            _connectionState.value == ConnectionState.CONNECTED
        ) return
        speechConfigFallbackTried = false
        userWantsSession = true
        reconnectAttempts = 0
        networkMonitor?.start()
        openSocket(includeSpeechConfig = true)
    }

    private fun openSocket(
        includeSpeechConfig: Boolean,
        includeThinkingConfig: Boolean = true
    ) {
        // Route mic/TTS to connected earbuds for this session;
        // idempotent, phone fallback when unavailable (v1.5.5).
        audioRouter?.start()
        _errorMessage.value = null
        setupComplete = false
        transition(ConnectionEvent.CONNECT_REQUESTED)
        val request = Request.Builder()
            .url("$ENDPOINT?key=$lastApiKey")
            .build()
        webSocket = httpClient.newWebSocket(
            request,
            Listener(
                lastModel, lastVoice, includeSpeechConfig,
                studyMode, studyProfile, includeThinkingConfig
            )
        )
        startSetupTimeout()
    }

    /**
     * Never stuck on Connecting...: if setupComplete does not arrive
     * within 10 s, close the socket and surface a visible Error.
     */
    private fun startSetupTimeout() {
        setupTimeoutJob?.cancel()
        setupTimeoutJob = scope.launch(Dispatchers.Default) {
            delay(SETUP_TIMEOUT_MS)
            if (!setupComplete &&
                _connectionState.value == ConnectionState.CONNECTING
            ) {
                runCatching {
                    webSocket?.close(1000, "setup timeout")
                }
                webSocket = null
                stopMic()
                audioRouter?.stop()
                transition(ConnectionEvent.SETUP_TIMEOUT)
                _errorMessage.value = LiveProtocol.SETUP_TIMEOUT_MESSAGE
            }
        }
    }

    /** Streams one see_screen JPEG frame into the Live session. */
    fun sendScreenImage(jpegBytes: ByteArray): Boolean {
        if (!setupComplete) return false
        touchActivity()
        return webSocket?.send(
            LiveProtocol.buildImageJson(jpegBytes)
        ) ?: false
    }

    /** Cancels queued/running tool actions (emergency stop). */
    fun cancelActiveTools() {
        synchronized(toolJobs) {
            toolJobs.forEach { it.cancel() }
            toolJobs.clear()
        }
    }

    fun disconnect(reason: String? = null) {
        // Idempotent: clear BT route, MODE_NORMAL, abandon focus.
        audioRouter?.stop()
        userWantsSession = false
        awaitingNetwork = false
        pendingWakeAudio.clear()
        reconnectJob?.cancel()
        reconnectJob = null
        networkMonitor?.stop()
        cancelActiveTools()
        stopMic()
        audioEngine.flushPlayback()
        runCatching { webSocket?.close(1000, "client disconnect") }
        webSocket = null
        setupComplete = false
        idleJob?.cancel()
        setupTimeoutJob?.cancel()
        transition(ConnectionEvent.DISCONNECT_REQUESTED)
        if (reason != null) _errorMessage.value = reason
    }

    /**
     * Typed text: bubble renders immediately. Before setupComplete the
     * text is QUEUED (never dropped) and auto-connects with the last
     * params; the queue flushes the moment setup completes.
     */
    fun sendText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        finalizePartial(ChatRole.USER)
        _messages.update { it + ChatMessage(role = ChatRole.USER, text = trimmed) }
        touchActivity()
        if (setupComplete && webSocket != null) {
            webSocket?.send(LiveProtocol.buildClientContentJson(trimmed))
            return
        }
        pendingTexts.enqueue(trimmed)
        when (_connectionState.value) {
            ConnectionState.CONNECTING -> Unit // flush on setupComplete
            ConnectionState.CONNECTED -> flushPendingTexts()
            else -> retry() // DISCONNECTED / ERROR: reconnect + flush
        }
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
     * never connects on its own. Returns bytes accepted.
     */
    fun queueWakeAudio(pcmBytes: ByteArray): Int {
        if (pcmBytes.isEmpty()) return 0
        touchActivity()
        val socket = webSocket
        if (setupComplete && socket != null) {
            val capped = WakeAudioBuffer.cap(pcmBytes)
            WakeAudioBuffer.chunks(capped).forEach { chunk ->
                socket.send(
                    LiveProtocol.buildAudioChunkJson(
                        chunk, chunk.size
                    )
                )
            }
            return capped.size
        }
        return pendingWakeAudio.offer(
            pcmBytes, System.currentTimeMillis()
        )
    }

    /** Flush buffered wake audio; setupComplete only. */
    private fun flushPendingWakeAudio() {
        val socket = webSocket ?: return
        if (!setupComplete) return
        pendingWakeAudio.drain(System.currentTimeMillis())
            .forEach { chunk ->
                socket.send(
                    LiveProtocol.buildAudioChunkJson(
                        chunk, chunk.size
                    )
                )
            }
    }

    private fun flushPendingTexts() {
        val socket = webSocket ?: return
        if (!setupComplete) return
        pendingTexts.drain().forEach { text ->
            socket.send(LiveProtocol.buildClientContentJson(text))
        }
    }

    /** Starts mic streaming. Caller ensures RECORD_AUDIO is granted. */
    fun startMic(): Boolean {
        if (!setupComplete) {
            _errorMessage.value = "Connect first, then tap the mic."
            return false
        }
        val started = audioEngine.startMic { frame ->
            touchActivity()
            webSocket?.send(
                LiveProtocol.buildAudioChunkJson(frame, frame.size)
            )
        }
        if (!started) {
            _errorMessage.value =
                "Microphone could not start. Check mic permission and retry."
        }
        _micActive.value = started
        return started
    }

    fun stopMic() {
        audioEngine.stopMic()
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
        _connectionState.value =
            nextConnectionState(_connectionState.value, event)
    }

    private fun touchActivity() {
        lastActivityAtMs.set(System.currentTimeMillis())
    }

    private fun startIdleWatchdog() {
        idleJob?.cancel()
        touchActivity()
        idleJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(IDLE_CHECK_MS)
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

    private fun appendTranscript(role: ChatRole, chunk: String) {
        _messages.update { list ->
            val last = list.lastOrNull()
            if (last != null && last.role == role && last.partial) {
                list.dropLast(1) + last.copy(text = last.text + chunk)
            } else {
                list + ChatMessage(role = role, text = chunk, partial = true)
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
        private val model: String,
        private val voiceName: String,
        private val includeSpeechConfig: Boolean,
        private val listenerStudyMode: Boolean,
        private val listenerProfile: StudyProfile?,
        private val includeThinkingConfig: Boolean = true
    ) : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(
                LiveProtocol.buildSetupJson(
                    model, voiceName, includeSpeechConfig,
                    studyMode = listenerStudyMode,
                    includeThinkingConfig = includeThinkingConfig,
                    profile = listenerProfile,
                    language = languageMode
                )
            )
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
            handleServerText(
                webSocket,
                LiveProtocol.decodeBinaryFrame(bytes.toByteArray())
            )
        }

        private fun handleServerText(webSocket: WebSocket, text: String) {
            LiveProtocol.parseServerMessage(text).forEach { event ->
                when (event) {
                    ServerEvent.SetupComplete -> {
                        setupComplete = true
                        reconnectAttempts = 0
                        awaitingNetwork = false
                        setupTimeoutJob?.cancel()
                        _errorMessage.value = null
                        transition(ConnectionEvent.SETUP_COMPLETE)
                        startIdleWatchdog()
                        // Wake audio first: it was spoken before
                        // any queued text / live mic audio.
                        flushPendingWakeAudio()
                        flushPendingTexts()
                    }
                    is ServerEvent.AudioChunk -> {
                        touchActivity()
                        audioEngine.playBase64Pcm(event.base64Pcm)
                    }
                    is ServerEvent.InputTranscript -> {
                        touchActivity()
                        appendTranscript(ChatRole.USER, event.text)
                    }
                    is ServerEvent.OutputTranscript -> {
                        touchActivity()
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
                            onEmergencyStop()
                            _messages.update { list ->
                                list + ChatMessage(
                                    role = ChatRole.SHADOW,
                                    text = "Theek hai, ruk gaya. " +
                                        "Batao ab kya karna hai?"
                                )
                            }
                        }
                        audioEngine.flushPlayback()
                        // Offline TTS must not talk over the user.
                        onBargeIn()
                        finalizePartial(ChatRole.SHADOW)
                    }
                    ServerEvent.TurnComplete -> {
                        finalizePartial(ChatRole.USER)
                        finalizePartial(ChatRole.SHADOW)
                    }
                    is ServerEvent.ToolCalls -> {
                        touchActivity()
                        event.calls.forEach { call ->
                            val job = scope.launch(
                                Dispatchers.Default
                            ) {
                                val outcome = runCatching {
                                    toolExecutor(call)
                                }.getOrElse { error ->
                                    if (error is
                                        kotlinx.coroutines
                                            .CancellationException
                                    ) {
                                        throw error
                                    }
                                    ToolOutcome(
                                        ToolDecision.EXECUTE,
                                        "Tool failed: ${error.message}"
                                    )
                                }
                                webSocket.send(
                                    LiveProtocol.buildToolResponseJson(
                                        call, outcome
                                    )
                                )
                            }
                            synchronized(toolJobs) { toolJobs += job }
                            job.invokeOnCompletion {
                                synchronized(toolJobs) {
                                    toolJobs -= job
                                }
                            }
                        }
                    }
                    is ServerEvent.ServerError -> {
                        _errorMessage.value = event.message
                    }
                    ServerEvent.Ignored -> Unit
                }
            }
        }

        override fun onFailure(
            webSocket: WebSocket,
            t: Throwable,
            response: Response?
        ) {
            if (webSocket !== this@GeminiLiveClient.webSocket) return
            val wasSetup = setupComplete
            setupComplete = false
            setupTimeoutJob?.cancel()
            stopMic()
            audioRouter?.stop()
            if (!wasSetup && trySpeechConfigFallback()) return
            transition(ConnectionEvent.TRANSPORT_FAILURE)
            _errorMessage.value = LiveProtocol.friendlyError(
                response?.code, t.message
            )
            scheduleReconnect()
        }

        override fun onClosing(
            webSocket: WebSocket,
            code: Int,
            reason: String
        ) {
            // Acknowledge so onClosed fires promptly with the code.
            runCatching { webSocket.close(code, reason) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== this@GeminiLiveClient.webSocket) return
            val wasSetup = setupComplete
            setupComplete = false
            setupTimeoutJob?.cancel()
            stopMic()
            audioRouter?.stop()
            if (code == 1000) {
                if (_connectionState.value == ConnectionState.CONNECTED ||
                    _connectionState.value == ConnectionState.CONNECTING
                ) {
                    transition(ConnectionEvent.DISCONNECT_REQUESTED)
                }
                return
            }
            // Setup rejected (e.g. invalid voice/thinking level):
            // one fallback retry without the optional speech and
            // thinking configs before surfacing the exact error.
            if (!wasSetup && (code == 1007 || code == 1008) &&
                trySpeechConfigFallback()
            ) return
            transition(ConnectionEvent.SOCKET_CLOSED)
            _errorMessage.value =
                LiveProtocol.closeErrorMessage(code, reason)
            scheduleReconnect()
        }

        /** Returns true if a bare-setup retry was started. */
        private fun trySpeechConfigFallback(): Boolean {
            if (!includeSpeechConfig || speechConfigFallbackTried) {
                return false
            }
            speechConfigFallbackTried = true
            this@GeminiLiveClient.webSocket = null
            openSocket(
                includeSpeechConfig = false,
                includeThinkingConfig = false
            )
            return true
        }
    }

    /**
     * Jittered exponential-backoff reconnect (v1.5.4): 1s/2s/4s/8s,
     * max 4 attempts, paused while offline (NetworkCallback resumes
     * it the moment a network returns). Stale pre-drop TTS audio is
     * flushed before every attempt so Nova never replays garbled
     * speech. Manual disconnect cancels everything.
     */
    private fun scheduleReconnect(immediate: Boolean = false) {
        if (!userWantsSession || lastApiKey.isNullOrBlank()) return
        if (!BackoffPolicy.canRetry(reconnectAttempts)) {
            _errorMessage.value =
                "Connection baar-baar toot raha hai. Internet " +
                    "check karke Retry dabao."
            return
        }
        val online = networkMonitor?.isOnline() ?: true
        if (!online && !immediate) {
            // Pause offline: zero radio/battery burn, attempts kept.
            awaitingNetwork = true
            networkMonitor?.start()
            _errorMessage.value =
                "Internet gaya hai. Wapas aate hi Nova khud " +
                    "connect ho jayega."
            return
        }
        reconnectJob?.cancel()
        val attempt = reconnectAttempts + 1
        val jitter = (kotlin.random.Random.nextDouble() * 2.0) - 1.0
        val delayMs = if (immediate) {
            0L
        } else {
            BackoffPolicy.delayMs(attempt, jitter) ?: return
        }
        reconnectJob = scope.launch(Dispatchers.Default) {
            if (delayMs > 0) delay(delayMs)
            if (!userWantsSession) return@launch
            if (networkMonitor?.isOnline() == false) {
                awaitingNetwork = true
                return@launch
            }
            reconnectAttempts = attempt
            audioEngine.flushPlayback() // discard stale PCM
            speechConfigFallbackTried = false
            openSocket(includeSpeechConfig = true)
        }
    }

    /**
     * Appends an offline local-command exchange to the transcript
     * (v1.5.4): the typed command and Nova's on-device reply, with
     * zero cloud round-trip.
     */
    fun appendLocalExchange(userText: String, reply: String) {
        finalizePartial(ChatRole.USER)
        finalizePartial(ChatRole.SHADOW)
        _messages.update { list ->
            list + ChatMessage(role = ChatRole.USER, text = userText) +
                ChatMessage(role = ChatRole.SHADOW, text = reply)
        }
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
                val request = Request.Builder()
                    .url("$ENDPOINT?key=${apiKey.trim()}")
                    .build()
                lateinit var socket: WebSocket
                socket = httpClient.newWebSocket(
                    request,
                    object : WebSocketListener() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: Response
                        ) {
                            webSocket.send(
                                LiveProtocol.buildSetupJson(
                                    model,
                                    LiveProtocol.sanitizeVoice(voiceName)
                                )
                            )
                        }

                        private fun onText(text: String) {
                            val events =
                                LiveProtocol.parseServerMessage(text)
                            if (events.contains(
                                    ServerEvent.SetupComplete
                                )
                            ) {
                                val ms = System.currentTimeMillis() -
                                    startedAt
                                if (cont.isActive) {
                                    cont.resume(
                                        Result.success(
                                            "Connected ✓ " +
                                                "(setupComplete in " +
                                                "$ms ms)"
                                        )
                                    )
                                }
                                socket.close(1000, "test done")
                            }
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String
                        ) = onText(text)

                        override fun onMessage(
                            webSocket: WebSocket,
                            bytes: ByteString
                        ) = onText(
                            LiveProtocol.decodeBinaryFrame(
                                bytes.toByteArray()
                            )
                        )

                        override fun onClosed(
                            webSocket: WebSocket,
                            code: Int,
                            reason: String
                        ) {
                            if (code != 1000 && cont.isActive) {
                                cont.resume(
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
                        }

                        override fun onFailure(
                            webSocket: WebSocket,
                            t: Throwable,
                            response: Response?
                        ) {
                            if (cont.isActive) {
                                cont.resume(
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
                    }
                )
                cont.invokeOnCancellation {
                    runCatching { socket.cancel() }
                }
            }
        }
        return result ?: Result.failure(
            IllegalStateException(LiveProtocol.SETUP_TIMEOUT_MESSAGE)
        )
    }

    companion object {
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

    val pendingBytes: Int get() = heldChunks.sumOf { it.size }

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
            var bytes = pcmBytes
            if (bytes.size > capBytes) {
                bytes = bytes.copyOfRange(
                    bytes.size - capBytes, bytes.size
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
