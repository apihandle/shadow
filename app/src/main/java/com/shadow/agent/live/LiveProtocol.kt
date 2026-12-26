package com.shadow.agent.live

import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyVerdict
import com.shadow.agent.safety.ScrollDirection
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.study.StudyPrompt
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Connection lifecycle for the Gemini Live session. */
enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

/** Events that drive [ConnectionState] transitions (pure, unit-tested). */
enum class ConnectionEvent {
    CONNECT_REQUESTED, SETUP_COMPLETE, DISCONNECT_REQUESTED,
    IDLE_TIMEOUT, TRANSPORT_FAILURE, FATAL_ERROR,
    SETUP_TIMEOUT, SOCKET_CLOSED
}

/** Pure reducer: next connection state for an event. */
fun nextConnectionState(
    current: ConnectionState,
    event: ConnectionEvent
): ConnectionState = when (event) {
    ConnectionEvent.CONNECT_REQUESTED ->
        if (current == ConnectionState.CONNECTED ||
            current == ConnectionState.CONNECTING
        ) current else ConnectionState.CONNECTING
    ConnectionEvent.SETUP_COMPLETE ->
        if (current == ConnectionState.CONNECTING) {
            ConnectionState.CONNECTED
        } else current
    ConnectionEvent.DISCONNECT_REQUESTED,
    ConnectionEvent.IDLE_TIMEOUT -> ConnectionState.DISCONNECTED
    ConnectionEvent.TRANSPORT_FAILURE,
    ConnectionEvent.FATAL_ERROR,
    ConnectionEvent.SETUP_TIMEOUT,
    ConnectionEvent.SOCKET_CLOSED -> ConnectionState.ERROR
}

/** One function call requested by the model. */
data class ToolCall(
    val id: String,
    val name: String,
    val args: Map<String, String>
)

/** What Nova decided to do with a [ToolCall] after SafetyGate. */
enum class ToolDecision {
    EXECUTE, BLOCKED, NEEDS_CONFIRMATION, ACCESSIBILITY_OFF, UNKNOWN_TOOL
}

/** Outcome sent back to the model as a FunctionResponse. */
data class ToolOutcome(
    val decision: ToolDecision,
    val result: String
)

/** Parsed server message from BidiGenerateContent. */
sealed interface ServerEvent {
    data object SetupComplete : ServerEvent
    data class AudioChunk(val base64Pcm: String) : ServerEvent
    data class InputTranscript(val text: String) : ServerEvent
    data class OutputTranscript(val text: String) : ServerEvent
    data object Interrupted : ServerEvent
    data object TurnComplete : ServerEvent
    data class ToolCalls(val calls: List<ToolCall>) : ServerEvent
    data class ServerError(val message: String) : ServerEvent
    data object Ignored : ServerEvent
}

/**
 * Pure Gemini Live (BidiGenerateContent) wire protocol: setup, realtime
 * audio/text input, tool responses, and server-message parsing.
 * No Android APIs here, so every function is unit-testable on the JVM.
 */
object LiveProtocol {

    /** Free-tier default so AI Studio keys work out of the box. */
    const val DEFAULT_MODEL = "gemini-4-live"
    const val FREE_TIER_MODEL = "gemini-4-live"
    const val PAID_TIER_MODEL = "gemini-live-1"
    const val DEFAULT_VOICE = "Kore"
    // Widely-valid prebuilt voices only (Fola is rejected by
    // gemini-4-live setups on some keys, so it is not offered).
    val VOICE_PRESETS = listOf(
        "Kore", "Puck", "Charon", "Fenrir", "Aoede", "Leda", "Orus"
    )

    /** Sanitizes a persisted voice; unknown/legacy values -> Kore. */
    fun sanitizeVoice(stored: String?): String =
        stored?.takeIf { it in VOICE_PRESETS } ?: DEFAULT_VOICE
    val MODEL_OPTIONS = listOf(FREE_TIER_MODEL, PAID_TIER_MODEL)

    /**
     * Normal-mode instruction (compat for existing callers/tests).
     * Mode/profile-aware text lives in [StudyPrompt]; setup sends
     * StudyPrompt.systemInstruction(profile, studyMode).
     */
    val SYSTEM_INSTRUCTION: String =
        StudyPrompt.systemInstruction(profile = null, studyMode = false)

    private val json = Json { ignoreUnknownKeys = true }

    /** Device-control function declarations sent in setup. */
    fun toolDeclarations(): JsonArray = buildJsonArray {
        add(declaration(
            "open_app", "Open an installed app by its name.",
            mapOf("app_name" to "App name, e.g. WhatsApp or YouTube.")
        ))
        add(declaration("go_home", "Go to the Android home screen.", emptyMap()))
        add(declaration("go_back", "Press the Android back button.", emptyMap()))
        add(typedDeclaration(
            "scroll",
            "Scroll the current screen reliably (node scroll with " +
                "gesture fallback). Result says if content changed.",
            listOf(
                Triple("direction", "STRING",
                    "One of: up, down, left, right."),
                Triple("amount", "STRING",
                    "Optional: small, medium (default), large.")
            ),
            required = listOf("direction")
        ))
        add(declaration(
            "tap_element", "Tap a visible element by its text or label.",
            mapOf("text_or_id" to "Visible text or label of the element.")
        ))
        add(typedDeclaration(
            "type_text",
            "Type text into a text field and submit (press Enter/Search) " +
                "by default. Use submit=true for searches.",
            listOf(
                Triple("text", "STRING", "The exact text to type."),
                Triple("target", "STRING",
                    "Optional hint/label/id of the input box."),
                Triple("submit", "BOOLEAN",
                    "Press Enter/Search after typing. Default true.")
            ),
            required = listOf("text")
        ))
        add(declaration(
            "get_screen_elements",
            "Inspect the current screen: package name and visible " +
                "interactive elements (id, text, description, bounds). " +
                "Call this before tapping when unsure what is on screen.",
            emptyMap()
        ))
        add(declaration(
            "press_enter",
            "Press Enter/Search/Go to submit the current form or search.",
            emptyMap()
        ))
        add(typedDeclaration(
            "scroll_and_find",
            "Scroll until an element matching query is visible, " +
                "optionally tap it. Use for off-screen items.",
            listOf(
                Triple("query", "STRING",
                    "Text/label/description to find."),
                Triple("direction", "STRING",
                    "Optional: down (default), up, left, right."),
                Triple("maxScrolls", "INTEGER",
                    "Optional max scrolls, default 6."),
                Triple("tap", "BOOLEAN",
                    "Tap the element when found. Default false.")
            ),
            required = listOf("query")
        ))
        add(declaration(
            "web_search",
            "Search the web in the browser. Use when the user asks " +
                "to search the web or no specific app is named.",
            mapOf("query" to "The web search query.")
        ))
        add(declaration(
            "open_settings", "Open Android Settings, optionally a section.",
            mapOf("setting" to "Section: accessibility, wifi, bluetooth, " +
                "display, sound, apps, battery, or empty for main settings.")
        ))
        add(typedDeclaration(
            "save_study_profile",
            "Save the user's study profile for Study Mode. Call this " +
                "as soon as the user tells you their class/course/exam, " +
                "subjects, current topic, weak areas or preferred " +
                "language, and whenever any of them changes.",
            listOf(
                Triple("classOrLevel", "STRING",
                    "Class, course or exam, e.g. Class 10 or NEET."),
                Triple("subjects", "STRING",
                    "Subjects, comma-separated, e.g. Maths, Science."),
                Triple("currentTopic", "STRING",
                    "Optional: topic being studied now."),
                Triple("weakAreas", "STRING",
                    "Optional: weak areas, comma-separated."),
                Triple("language", "STRING",
                    "Preferred language: Hindi, Hinglish, or English.")
            ),
            required = listOf("classOrLevel", "subjects", "language")
        ))
    }

    private fun typedDeclaration(
        name: String,
        description: String,
        properties: List<Triple<String, String, String>>,
        required: List<String>
    ): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        putJsonObject("parameters") {
            put("type", "OBJECT")
            putJsonObject("properties") {
                properties.forEach { (key, type, desc) ->
                    putJsonObject(key) {
                        put("type", type)
                        put("description", desc)
                    }
                }
            }
            if (required.isNotEmpty()) {
                putJsonArray("required") {
                    required.forEach { add(JsonPrimitive(it)) }
                }
            }
        }
    }

    private fun declaration(
        name: String,
        description: String,
        properties: Map<String, String>
    ): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        putJsonObject("parameters") {
            put("type", "OBJECT")
            putJsonObject("properties") {
                properties.forEach { (key, desc) ->
                    putJsonObject(key) {
                        put("type", "STRING")
                        put("description", desc)
                    }
                }
            }
            if (properties.isNotEmpty()) {
                putJsonArray("required") {
                    properties.keys.forEach { add(JsonPrimitive(it)) }
                }
            }
        }
    }

    /**
     * BidiGenerateContentSetup message — exact supported fields only.
     * [includeSpeechConfig] = false is the one-shot fallback retry if
     * the server rejects the voice preset (close 1007/1008).
     */
    fun buildSetupJson(
        model: String,
        voiceName: String,
        includeSpeechConfig: Boolean = true,
        studyMode: Boolean = false,
        profile: StudyProfile? = null
    ): String =
        buildJsonObject {
            putJsonObject("setup") {
                put("model", "models/${model.removePrefix("models/")}")
                putJsonObject("generationConfig") {
                    putJsonArray("responseModalities") {
                        add(JsonPrimitive("AUDIO"))
                    }
                    if (includeSpeechConfig) {
                        putJsonObject("speechConfig") {
                            putJsonObject("voiceConfig") {
                                putJsonObject("prebuiltVoiceConfig") {
                                    put("voiceName", voiceName)
                                }
                            }
                        }
                    }
                }
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") {
                        add(buildJsonObject {
                            put(
                                "text",
                                StudyPrompt.systemInstruction(
                                    profile, studyMode
                                )
                            )
                        })
                    }
                }
                putJsonObject("inputAudioTranscription") {}
                putJsonObject("outputAudioTranscription") {}
                putJsonArray("tools") {
                    add(buildJsonObject {
                        put("functionDeclarations", toolDeclarations())
                    })
                }
            }
        }.toString()

    /** realtimeInput audio chunk: 16-bit PCM, 16 kHz, mono, base64. */
    fun buildAudioChunkJson(pcmBytes: ByteArray, length: Int): String {
        val encoded = Base64.getEncoder()
            .encodeToString(pcmBytes.copyOf(length))
        return buildJsonObject {
            putJsonObject("realtimeInput") {
                putJsonObject("audio") {
                    put("data", encoded)
                    put("mimeType", "audio/pcm;rate=16000")
                }
            }
        }.toString()
    }

    /** realtimeInput typed-text message. */
    fun buildTextJson(text: String): String = buildJsonObject {
        putJsonObject("realtimeInput") { put("text", text) }
    }.toString()

    /**
     * Typed text as a completed user turn (clientContent). This is
     * what triggers a spoken reply + output transcription for chat.
     */
    fun buildClientContentJson(text: String): String = buildJsonObject {
        putJsonObject("clientContent") {
            putJsonArray("turns") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", text) })
                    }
                })
            }
            put("turnComplete", true)
        }
    }.toString()

    /** Gemini Live sends BINARY frames; decode UTF-8 JSON payload. */
    fun decodeBinaryFrame(bytes: ByteArray): String =
        String(bytes, Charsets.UTF_8)

    /** Visible exact close error, e.g. "Error 1008: reason". */
    fun closeErrorMessage(code: Int, reason: String): String =
        "Error $code: " + reason.ifBlank {
            "connection closed by server"
        }

    const val SETUP_TIMEOUT_MESSAGE =
        "Error: connection timeout (10s) — setupComplete nahi " +
            "aaya. Retry karo." 

    /** type_text submit flag; default true (search bars). */
    fun submitArg(call: ToolCall): Boolean =
        call.args["submit"]?.lowercase() != "false"

    /** toolResponse matched to the originating call by id. */
    fun buildToolResponseJson(call: ToolCall, outcome: ToolOutcome): String =
        buildJsonObject {
            putJsonObject("toolResponse") {
                putJsonArray("functionResponses") {
                    add(buildJsonObject {
                        put("id", call.id)
                        put("name", call.name)
                        putJsonObject("response") {
                            put("result", outcome.result)
                            put("decision", outcome.decision.name)
                        }
                    })
                }
            }
        }.toString()

    /** Maps a tool call to the PlannedAction SafetyGate evaluates. */
    fun plannedActionFor(call: ToolCall): PlannedAction? = when (call.name) {
        "open_app" -> PlannedAction(
            AgentActionType.OPEN_APP, text = call.args["app_name"].orEmpty()
        )
        "go_home" -> PlannedAction(AgentActionType.HOME)
        "go_back" -> PlannedAction(AgentActionType.BACK)
        "scroll" -> PlannedAction(
            AgentActionType.SCROLL,
            direction = when (call.args["direction"]?.lowercase()) {
                "up" -> ScrollDirection.UP
                "left" -> ScrollDirection.LEFT
                "right" -> ScrollDirection.RIGHT
                else -> ScrollDirection.DOWN
            }
        )
        "tap_element" -> PlannedAction(
            AgentActionType.TAP, text = call.args["text_or_id"].orEmpty()
        )
        "type_text" -> PlannedAction(
            AgentActionType.TYPE, text = call.args["text"].orEmpty()
        )
        "get_screen_elements" -> PlannedAction(AgentActionType.WAIT)
        "press_enter" -> PlannedAction(AgentActionType.TAP, text = "search")
        "scroll_and_find" -> PlannedAction(
            AgentActionType.SCROLL,
            text = call.args["query"].orEmpty(),
            direction = when (call.args["direction"]?.lowercase()) {
                "up" -> ScrollDirection.UP
                "left" -> ScrollDirection.LEFT
                "right" -> ScrollDirection.RIGHT
                else -> ScrollDirection.DOWN
            }
        )
        "web_search" -> PlannedAction(
            AgentActionType.OPEN_APP,
            text = "web search " + call.args["query"].orEmpty()
        )
        "open_settings" -> PlannedAction(
            AgentActionType.OPEN_APP,
            text = "settings ${call.args["setting"].orEmpty()}".trim()
        )
        // Local-only save: no screen action, WAIT keeps SafetyGate
        // in the loop without matching any blocked/confirm phrase.
        "save_study_profile" -> PlannedAction(
            AgentActionType.WAIT, text = "save study profile"
        )
        else -> null
    }

    /**
     * Pure SafetyGate routing for one tool call: blocked and
     * confirm-required actions are never executed; without the
     * accessibility service the model gets a structured error.
     */
    fun decideTool(
        call: ToolCall,
        verdict: SafetyVerdict?,
        accessibilityAvailable: Boolean
    ): ToolOutcome {
        if (plannedActionFor(call) == null) {
            return ToolOutcome(
                ToolDecision.UNKNOWN_TOOL, "Unknown tool: ${call.name}"
            )
        }
        if (verdict?.level == RiskLevel.BLOCKED) {
            return ToolOutcome(ToolDecision.BLOCKED, verdict.reason)
        }
        if (verdict?.level == RiskLevel.CONFIRM_REQUIRED) {
            return ToolOutcome(
                ToolDecision.NEEDS_CONFIRMATION,
                "Needs the user's confirmation first: ${verdict.reason}. " +
                    "Ask the user to confirm, do not retry automatically."
            )
        }
        if (!accessibilityAvailable && call.name != "open_settings" &&
            call.name != "web_search" &&
            call.name != "save_study_profile") {
            return ToolOutcome(
                ToolDecision.ACCESSIBILITY_OFF,
                "Nova's Accessibility Service is off, so device control " +
                    "is unavailable. Ask the user to enable it from the " +
                    "banner in the Nova app."
            )
        }
        return ToolOutcome(ToolDecision.EXECUTE, "Executing ${call.name}")
    }

    /** Parses one server text frame into zero or more events. */
    fun parseServerMessage(text: String): List<ServerEvent> {
        val root = runCatching {
            json.parseToJsonElement(text).jsonObject
        }.getOrNull() ?: return listOf(ServerEvent.Ignored)
        val events = mutableListOf<ServerEvent>()

        if (root.containsKey("setupComplete")) {
            events += ServerEvent.SetupComplete
        }
        root["error"]?.jsonObject?.let { error ->
            val message = error["message"]?.jsonPrimitive?.contentOrNull
                ?: "Gemini Live returned an error"
            events += ServerEvent.ServerError(message)
        }
        root["toolCall"]?.jsonObject
            ?.get("functionCalls")?.jsonArray?.let { calls ->
                val parsed = calls.mapNotNull { element ->
                    val obj = element.jsonObject
                    val name = obj["name"]?.jsonPrimitive?.contentOrNull
                        ?: return@mapNotNull null
                    val args = obj["args"]?.jsonObject?.entries
                        ?.associate { (key, value) ->
                            key to (runCatching {
                                value.jsonPrimitive.contentOrNull
                            }.getOrNull() ?: value.toString())
                        } ?: emptyMap()
                    ToolCall(
                        id = obj["id"]?.jsonPrimitive?.contentOrNull ?: name,
                        name = name,
                        args = args
                    )
                }
                if (parsed.isNotEmpty()) events += ServerEvent.ToolCalls(parsed)
            }
        root["serverContent"]?.jsonObject?.let { content ->
            if (content["interrupted"]?.jsonPrimitive?.contentOrNull == "true") {
                events += ServerEvent.Interrupted
            }
            content["inputTranscription"]?.jsonObject
                ?.get("text")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotEmpty() }
                ?.let { events += ServerEvent.InputTranscript(it) }
            content["outputTranscription"]?.jsonObject
                ?.get("text")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotEmpty() }
                ?.let { events += ServerEvent.OutputTranscript(it) }
            content["modelTurn"]?.jsonObject
                ?.get("parts")?.jsonArray?.forEach { part ->
                    part.jsonObject["inlineData"]?.jsonObject
                        ?.get("data")?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { events += ServerEvent.AudioChunk(it) }
                }
            if (content["turnComplete"]?.jsonPrimitive?.contentOrNull == "true") {
                events += ServerEvent.TurnComplete
            }
        }
        return events.ifEmpty { listOf(ServerEvent.Ignored) }
    }

    /** Human-readable message for an HTTP/WebSocket failure. */
    fun friendlyError(httpCode: Int?, detail: String?): String = when {
        httpCode == 400 ->
            "Gemini rejected the request (400). Check the model name in " +
                "Settings — gemini-live-1 needs a paid-tier API key."
        httpCode == 401 || httpCode == 403 ->
            "Your Gemini API key was rejected ($httpCode). Paste a valid " +
                "key in Settings and try again."
        httpCode == 429 ->
            "Gemini rate limit reached (429). Wait a minute and reconnect."
        httpCode != null -> "Gemini Live connection failed (HTTP $httpCode)."
        detail?.contains("Unable to resolve host", ignoreCase = true) == true ->
            "No internet connection. Check your network and reconnect."
        else -> "Connection lost${detail?.let { ": $it" } ?: ""}. " +
            "Tap to reconnect."
    }
}

/**
 * Frames a PCM byte stream into fixed-size chunks for realtimeInput.
 * 16 kHz 16-bit mono = 32,000 bytes/sec; the default 3,200-byte frame
 * is 100 ms of audio.
 */
class PcmFramer(private val frameBytes: Int = DEFAULT_FRAME_BYTES) {
    private var pending = ByteArray(0)

    /** Returns complete frames; keeps the remainder buffered. */
    fun offer(bytes: ByteArray, length: Int): List<ByteArray> {
        val combined = pending + bytes.copyOf(length)
        val frames = mutableListOf<ByteArray>()
        var offset = 0
        while (combined.size - offset >= frameBytes) {
            frames += combined.copyOfRange(offset, offset + frameBytes)
            offset += frameBytes
        }
        pending = combined.copyOfRange(offset, combined.size)
        return frames
    }

    /** Returns any buffered remainder (end of speech), or null. */
    fun flush(): ByteArray? =
        pending.takeIf { it.isNotEmpty() }.also { pending = ByteArray(0) }

    companion object {
        const val DEFAULT_FRAME_BYTES = 3_200
    }
}


/**
 * Texts typed before setupComplete. Queued, never silently dropped;
 * flushed in order the moment setup completes.
 */
class PendingTextQueue {
    private val queue = ArrayDeque<String>()

    @Synchronized
    fun enqueue(text: String) {
        if (text.isNotBlank()) queue.addLast(text)
    }

    /** Removes and returns all queued texts in send order. */
    @Synchronized
    fun drain(): List<String> {
        val out = queue.toList()
        queue.clear()
        return out
    }

    @Synchronized
    fun size(): Int = queue.size

    @Synchronized
    fun clear() = queue.clear()
}
