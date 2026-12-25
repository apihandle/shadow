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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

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
    private val toolExecutor: suspend (ToolCall) -> ToolOutcome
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
    private val lastActivityAtMs = AtomicLong(0L)

    fun connect(apiKey: String, model: String, voiceName: String) {
        if (_connectionState.value == ConnectionState.CONNECTED ||
            _connectionState.value == ConnectionState.CONNECTING
        ) return
        if (apiKey.isBlank()) {
            _errorMessage.value =
                "Add your Gemini API key first (Settings), then connect."
            return
        }
        _errorMessage.value = null
        transition(ConnectionEvent.CONNECT_REQUESTED)
        val request = Request.Builder()
            .url("$ENDPOINT?key=${apiKey.trim()}")
            .build()
        webSocket = httpClient.newWebSocket(
            request, Listener(model, voiceName)
        )
    }

    fun disconnect(reason: String? = null) {
        stopMic()
        audioEngine.flushPlayback()
        runCatching { webSocket?.close(1000, "client disconnect") }
        webSocket = null
        setupComplete = false
        idleJob?.cancel()
        transition(ConnectionEvent.DISCONNECT_REQUESTED)
        if (reason != null) _errorMessage.value = reason
    }

    /** Typed text: bubble renders immediately, reply streams as TTS. */
    fun sendText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        finalizePartial(ChatRole.USER)
        _messages.update { it + ChatMessage(role = ChatRole.USER, text = trimmed) }
        if (!setupComplete || webSocket == null) {
            _errorMessage.value =
                "Not connected yet — tap Connect, then send again."
            return
        }
        touchActivity()
        webSocket?.send(LiveProtocol.buildTextJson(trimmed))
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
            "Microphone permission denied. Allow it to talk to Shadow, " +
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
        private val voiceName: String
    ) : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(LiveProtocol.buildSetupJson(model, voiceName))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            LiveProtocol.parseServerMessage(text).forEach { event ->
                when (event) {
                    ServerEvent.SetupComplete -> {
                        setupComplete = true
                        transition(ConnectionEvent.SETUP_COMPLETE)
                        startIdleWatchdog()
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
                        // Barge-in: user spoke over Shadow.
                        audioEngine.flushPlayback()
                        finalizePartial(ChatRole.SHADOW)
                    }
                    ServerEvent.TurnComplete -> {
                        finalizePartial(ChatRole.USER)
                        finalizePartial(ChatRole.SHADOW)
                    }
                    is ServerEvent.ToolCalls -> {
                        touchActivity()
                        event.calls.forEach { call ->
                            scope.launch(Dispatchers.Default) {
                                val outcome = runCatching {
                                    toolExecutor(call)
                                }.getOrElse { error ->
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
            setupComplete = false
            stopMic()
            transition(ConnectionEvent.TRANSPORT_FAILURE)
            _errorMessage.value = LiveProtocol.friendlyError(
                response?.code, t.message
            )
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            setupComplete = false
            stopMic()
            if (_connectionState.value == ConnectionState.CONNECTED ||
                _connectionState.value == ConnectionState.CONNECTING
            ) {
                transition(ConnectionEvent.DISCONNECT_REQUESTED)
            }
        }
    }

    companion object {
        private const val ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/" +
                "google.ai.generativelanguage.v1beta." +
                "GenerativeService.BidiGenerateContent"
        private const val IDLE_TIMEOUT_MS = 120_000L
        private const val IDLE_CHECK_MS = 5_000L
    }
}
