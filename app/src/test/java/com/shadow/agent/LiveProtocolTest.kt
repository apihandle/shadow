package com.shadow.agent

import com.shadow.agent.live.ConnectionEvent
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.PendingTextQueue
import com.shadow.agent.live.PcmFramer
import com.shadow.agent.live.ServerEvent
import com.shadow.agent.live.ToolCall
import com.shadow.agent.live.ToolDecision
import com.shadow.agent.live.nextConnectionState
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveProtocolTest {

    private fun parse(text: String) =
        Json.parseToJsonElement(text).jsonObject

    @Test
    fun `setup json has model audio modality transcriptions and tools`() {
        val setup = parse(
            LiveProtocol.buildSetupJson("gemini-live-1", "Kore")
        )["setup"]!!.jsonObject
        assertEquals(
            "models/gemini-live-1",
            setup["model"]!!.jsonPrimitive.content
        )
        val generation = setup["generationConfig"]!!.jsonObject
        assertEquals(
            "AUDIO",
            generation["responseModalities"]!!.jsonArray[0]
                .jsonPrimitive.content
        )
        assertEquals(
            "Kore",
            generation["speechConfig"]!!.jsonObject["voiceConfig"]!!
                .jsonObject["prebuiltVoiceConfig"]!!.jsonObject["voiceName"]!!
                .jsonPrimitive.content
        )
        assertTrue(setup.containsKey("inputAudioTranscription"))
        assertTrue(setup.containsKey("outputAudioTranscription"))
        assertTrue(
            setup["systemInstruction"]!!.jsonObject["parts"]!!
                .jsonArray.isNotEmpty()
        )
        val declarations = setup["tools"]!!.jsonArray[0].jsonObject[
            "functionDeclarations"]!!.jsonArray
        val names = declarations.map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(
            listOf(
                "open_app", "open_app_and_wait", "go_home",
                "go_back", "scroll", "tap_element", "type_text",
                "type_and_submit",
                "get_screen_elements", "press_enter",
                "scroll_and_find", "web_search", "open_settings",
                "see_screen", "tap_coordinates", "long_press",
                "swipe_gesture", "system_action", "set_alarm",
                "set_timer", "open_url",
                "toggle_mobile_data", "toggle_hotspot",
                "youtube_search", "maps_navigate",
                "prepare_call", "prepare_sms",
                "prepare_whatsapp", "open_system_panel",
                "get_unread_notifications", "reply_notification",
                "media_control", "run_routine", "create_routine",
                "get_device_context", "read_clipboard_for_user",
                "submit_active_input",
                "save_study_profile",
                "save_study_flashcard", "start_revision_quiz",
                "extract_text_from_image",
                "scan_qr_code", "set_nova_language",
                "set_study_dnd", "pomodoro_timer",
                "get_focus_stats",
                // v1.5.18 PART4 additions (46 -> 53).
                "global_action", "element_action", "gesture",
                "device_control", "toggle_connectivity",
                "prepare_email", "create_calendar_event",
                // v1.5.19 lock/unlock/sleep (53 -> 56).
                "lock_phone", "unlock_phone", "nova_sleep",
                // v1.5.20 control tools (56 -> 65).
                "device_settings", "alarm_control",
                "contacts_comms", "notification_control",
                "social_control", "browser_control",
                "everyday_control", "edit_text", "select_text",
                // v1.5.27 persona switch (65 -> 66), both modes.
                "switch_persona_mode"
            ),
            names
        )
        assertEquals(66, names.size)
    }

    @Test
    fun `setup json strips models prefix and supports free tier model`() {
        val setup = parse(
            LiveProtocol.buildSetupJson("models/gemini-4-live", "Puck")
        )["setup"]!!.jsonObject
        assertEquals(
            "models/gemini-4-live",
            setup["model"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `audio chunk framing is base64 pcm 16k`() {
        val pcm = ByteArray(3200) { (it % 251).toByte() }
        val audio = parse(LiveProtocol.buildAudioChunkJson(pcm, pcm.size))[
            "realtimeInput"]!!.jsonObject["audio"]!!.jsonObject
        assertEquals(
            "audio/pcm;rate=16000",
            audio["mimeType"]!!.jsonPrimitive.content
        )
        val decoded = Base64.getDecoder()
            .decode(audio["data"]!!.jsonPrimitive.content)
        assertTrue(pcm.contentEquals(decoded))
    }

    @Test
    fun `pcm framer emits fixed frames and keeps remainder`() {
        val framer = PcmFramer(frameBytes = 100)
        val first = framer.offer(ByteArray(250), 250)
        assertEquals(2, first.size)
        assertTrue(first.all { it.size == 100 })
        val second = framer.offer(ByteArray(60), 60)
        assertEquals(1, second.size)
        assertEquals(10, framer.flush()!!.size)
        assertEquals(null, framer.flush())
    }

    @Test
    fun `text json uses realtimeInput text`() {
        val root = parse(LiveProtocol.buildTextJson("WhatsApp kholo"))
        assertEquals(
            "WhatsApp kholo",
            root["realtimeInput"]!!.jsonObject["text"]!!
                .jsonPrimitive.content
        )
    }

    @Test
    fun `server message parsing covers setup audio transcripts barge-in`() {
        assertEquals(
            listOf(ServerEvent.SetupComplete),
            LiveProtocol.parseServerMessage("""{"setupComplete":{}}""")
        )
        val events = LiveProtocol.parseServerMessage(
            """{"serverContent":{"interrupted":true,""" +
                """"inputTranscription":{"text":"hello "},""" +
                """"outputTranscription":{"text":"namaste"},""" +
                """"modelTurn":{"parts":[{"inlineData":{"data":"AAAA"}}]},""" +
                """"turnComplete":true}}"""
        )
        assertTrue(events.contains(ServerEvent.Interrupted))
        assertTrue(events.contains(ServerEvent.InputTranscript("hello ")))
        assertTrue(events.contains(ServerEvent.OutputTranscript("namaste")))
        assertTrue(events.contains(ServerEvent.AudioChunk("AAAA")))
        assertTrue(events.contains(ServerEvent.TurnComplete))
    }

    @Test
    fun `toolCall safetyGate toolResponse round trip`() {
        val gate = SafetyGate()
        // Safe: open YouTube executes.
        val openCall = ToolCall("call-1", "open_app", mapOf("app_name" to "YouTube"))
        val openPlanned = LiveProtocol.plannedActionFor(openCall)!!
        val openVerdict = gate.evaluate(openPlanned, null, "com.example")
        assertEquals(RiskLevel.SAFE, openVerdict.level)
        val openOutcome = LiveProtocol.decideTool(openCall, openVerdict, true)
        assertEquals(ToolDecision.EXECUTE, openOutcome.decision)
        val response = parse(
            LiveProtocol.buildToolResponseJson(openCall, openOutcome)
        )["toolResponse"]!!.jsonObject["functionResponses"]!!
            .jsonArray[0].jsonObject
        assertEquals("call-1", response["id"]!!.jsonPrimitive.content)
        assertEquals("open_app", response["name"]!!.jsonPrimitive.content)

        // Blocked: typing an OTP never executes.
        val otpCall = ToolCall(
            "call-2", "type_text", mapOf("text" to "otp 123456")
        )
        val otpPlanned = LiveProtocol.plannedActionFor(otpCall)!!
        val otpVerdict = gate.evaluate(
            otpPlanned, null, "com.example", screenText = "enter otp"
        )
        assertEquals(RiskLevel.BLOCKED, otpVerdict.level)
        assertEquals(
            ToolDecision.BLOCKED,
            LiveProtocol.decideTool(otpCall, otpVerdict, true).decision
        )

        // Confirm-required: payment app is not auto-executed.
        val payCall = ToolCall(
            "call-3", "open_app", mapOf("app_name" to "PhonePe")
        )
        val payVerdict = gate.evaluate(
            LiveProtocol.plannedActionFor(payCall)!!, null, "com.example"
        )
        assertEquals(RiskLevel.CONFIRM_REQUIRED, payVerdict.level)
        assertEquals(
            ToolDecision.NEEDS_CONFIRMATION,
            LiveProtocol.decideTool(payCall, payVerdict, true).decision
        )

        // Accessibility off: structured error, except open_settings.
        assertEquals(
            ToolDecision.ACCESSIBILITY_OFF,
            LiveProtocol.decideTool(openCall, openVerdict, false).decision
        )
        val settingsCall = ToolCall(
            "call-4", "open_settings", mapOf("setting" to "accessibility")
        )
        assertEquals(
            ToolDecision.EXECUTE,
            LiveProtocol.decideTool(settingsCall, null, false).decision
        )

        // Unknown tool.
        assertEquals(
            ToolDecision.UNKNOWN_TOOL,
            LiveProtocol.decideTool(
                ToolCall("call-5", "fly_to_moon", emptyMap()), null, true
            ).decision
        )
    }

    @Test
    fun `toolCall server parsing keeps id name and args`() {
        val events = LiveProtocol.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"abc","name":"scroll",""" +
                """"args":{"direction":"down"}}]}}"""
        )
        val calls = (events.single() as ServerEvent.ToolCalls).calls
        assertEquals("abc", calls[0].id)
        assertEquals("scroll", calls[0].name)
        assertEquals("down", calls[0].args["direction"])
    }

    @Test
    fun `connection state transitions`() {
        var state = ConnectionState.DISCONNECTED
        state = nextConnectionState(state, ConnectionEvent.CONNECT_REQUESTED)
        assertEquals(ConnectionState.CONNECTING, state)
        // Duplicate connect while connecting is a no-op.
        state = nextConnectionState(state, ConnectionEvent.CONNECT_REQUESTED)
        assertEquals(ConnectionState.CONNECTING, state)
        state = nextConnectionState(state, ConnectionEvent.SETUP_COMPLETE)
        assertEquals(ConnectionState.CONNECTED, state)
        state = nextConnectionState(state, ConnectionEvent.IDLE_TIMEOUT)
        assertEquals(ConnectionState.DISCONNECTED, state)
        state = nextConnectionState(state, ConnectionEvent.CONNECT_REQUESTED)
        state = nextConnectionState(state, ConnectionEvent.TRANSPORT_FAILURE)
        assertEquals(ConnectionState.ERROR, state)
        // Reconnect from error works.
        state = nextConnectionState(state, ConnectionEvent.CONNECT_REQUESTED)
        assertEquals(ConnectionState.CONNECTING, state)
        state = nextConnectionState(state, ConnectionEvent.DISCONNECT_REQUESTED)
        assertEquals(ConnectionState.DISCONNECTED, state)
    }

    @Test
    fun `friendly errors are human readable`() {
        assertTrue(LiveProtocol.friendlyError(403, null).contains("API key"))
        assertTrue(LiveProtocol.friendlyError(400, null).contains("paid-tier"))
        assertTrue(
            LiveProtocol.friendlyError(null, "Unable to resolve host x")
                .contains("No internet")
        )
    }

    @Test
    fun `setup json exact fields no unsupported keys`() {
        val setup = parse(
            LiveProtocol.buildSetupJson("gemini-4-live", "Kore")
        )["setup"]!!.jsonObject
        assertEquals(
            setOf(
                "model", "generationConfig", "systemInstruction",
                "inputAudioTranscription", "outputAudioTranscription",
                "tools"
            ),
            setup.keys
        )
        assertEquals(
            setOf(
                "responseModalities", "thinkingConfig",
                "speechConfig"
            ),
            setup["generationConfig"]!!.jsonObject.keys
        )
        // Normal mode thinks minimally; Study mode deeper.
        assertEquals(
            "MINIMAL",
            setup["generationConfig"]!!.jsonObject[
                "thinkingConfig"]!!.jsonObject["thinkingLevel"]!!
                .jsonPrimitive.content
        )
        val study = parse(
            LiveProtocol.buildSetupJson(
                "gemini-live-1", "Kore", studyMode = true
            )
        )["setup"]!!.jsonObject
        assertEquals(
            "MEDIUM",
            study["generationConfig"]!!.jsonObject[
                "thinkingConfig"]!!.jsonObject["thinkingLevel"]!!
                .jsonPrimitive.content
        )
        // Bare fallback retry omits speech+thinking entirely.
        val fallback = parse(
            LiveProtocol.buildSetupJson(
                "gemini-4-live", "Kore",
                includeSpeechConfig = false,
                includeThinkingConfig = false
            )
        )["setup"]!!.jsonObject
        assertEquals(
            setOf("responseModalities"),
            fallback["generationConfig"]!!.jsonObject.keys
        )
        assertEquals("gemini-live-1", LiveProtocol.DEFAULT_MODEL)
        assertEquals(
            listOf("gemini-live-1", "gemini-4-live"),
            LiveProtocol.MODEL_OPTIONS
        )
        assertEquals("Kore", LiveProtocol.DEFAULT_VOICE)
        assertEquals("Kore", LiveProtocol.sanitizeVoice("Fola"))
        assertEquals("Puck", LiveProtocol.sanitizeVoice("Puck"))
    }

    @Test
    fun `timeout and socket close never stay connecting`() {
        assertEquals(
            ConnectionState.ERROR,
            nextConnectionState(
                ConnectionState.CONNECTING,
                ConnectionEvent.SETUP_TIMEOUT
            )
        )
        assertEquals(
            ConnectionState.ERROR,
            nextConnectionState(
                ConnectionState.CONNECTING,
                ConnectionEvent.SOCKET_CLOSED
            )
        )
        assertEquals(
            "Error 1008: invalid voice",
            LiveProtocol.closeErrorMessage(1008, "invalid voice")
        )
        assertTrue(
            LiveProtocol.SETUP_TIMEOUT_MESSAGE.contains("timeout")
        )
    }

    @Test
    fun `pending text queue flushes in order once`() {
        val queue = PendingTextQueue()
        queue.enqueue("hi")
        queue.enqueue("  ")
        queue.enqueue("h")
        assertEquals(2, queue.size())
        assertEquals(listOf("hi", "h"), queue.drain())
        assertEquals(0, queue.size())
        assertEquals(emptyList<String>(), queue.drain())
    }

    @Test
    fun `binary frame decodes utf8 json and clientContent turn`() {
        val frame = """{"setupComplete":{}}"""
        assertEquals(
            frame,
            LiveProtocol.decodeBinaryFrame(frame.toByteArray(Charsets.UTF_8))
        )
        val events = LiveProtocol.parseServerMessage(
            LiveProtocol.decodeBinaryFrame(frame.toByteArray(Charsets.UTF_8))
        )
        assertEquals(listOf(ServerEvent.SetupComplete), events)

        val content = parse(
            LiveProtocol.buildClientContentJson("hi")
        )["clientContent"]!!.jsonObject
        assertEquals(
            "true",
            content["turnComplete"]!!.jsonPrimitive.content
        )
        val turn = content["turns"]!!.jsonArray[0].jsonObject
        assertEquals("user", turn["role"]!!.jsonPrimitive.content)
        assertEquals(
            "hi",
            turn["parts"]!!.jsonArray[0].jsonObject["text"]!!
                .jsonPrimitive.content
        )
    }
}
