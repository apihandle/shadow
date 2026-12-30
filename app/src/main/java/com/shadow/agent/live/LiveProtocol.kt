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

    /**
     * Speed default: gemini-live-1 (paid tier, fastest turns,
     * automatic implicit caching). gemini-4-live stays selectable
     * for free-tier keys, which cannot use the default.
     */
    const val DEFAULT_MODEL = "gemini-live-1"
    const val FREE_TIER_MODEL = "gemini-4-live"
    const val PAID_TIER_MODEL = "gemini-live-1"

    /** Model-picker labels (single source for onboarding/settings). */
    const val DEFAULT_MODEL_LABEL =
        "gemini-live-1 · Paid Tier — Default (Fast)"
    const val FREE_TIER_MODEL_LABEL = "gemini-4-live · Free Tier"

    /**
     * Thinking levels for setup generationConfig.thinkingConfig
     * (BidiGenerateContent enum casing). Normal mode is MINIMAL
     * (fastest turn); Study Mode gets MEDIUM for multi-step
     * tutoring. thinkingBudget is rejected by both live models,
     * so it is never sent.
     */
    const val NORMAL_THINKING_LEVEL = "MINIMAL"
    const val STUDY_THINKING_LEVEL = "MEDIUM"

    fun thinkingLevelFor(studyMode: Boolean): String =
        if (studyMode) STUDY_THINKING_LEVEL else NORMAL_THINKING_LEVEL
    const val DEFAULT_VOICE = "Kore"
    // Widely-valid prebuilt voices only (Fola is rejected by
    // gemini-4-live setups on some keys, so it is not offered).
    val VOICE_PRESETS = listOf(
        "Kore", "Puck", "Charon", "Fenrir", "Aoede", "Leda", "Orus"
    )

    /** Sanitizes a persisted voice; unknown/legacy values -> Kore. */
    fun sanitizeVoice(stored: String?): String =
        stored?.takeIf { it in VOICE_PRESETS } ?: DEFAULT_VOICE
    /** Default first, free-tier fallback second. */
    val MODEL_OPTIONS = listOf(PAID_TIER_MODEL, FREE_TIER_MODEL)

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
        add(declaration(
            "open_app_and_wait",
            "Compound fast-path: open an app by name AND wait until " +
                "it is foreground/settled, returning the compact " +
                "screen snapshot in the same call. Prefer this over " +
                "open_app + get_screen_elements.",
            mapOf("appName" to "App name, e.g. WhatsApp or YouTube.")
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
                    "Optional: small, medium (default), large."),
                Triple("times", "INTEGER",
                    "Optional repeat count 1-30, default 1; " +
                        "stops early at page end. Use for " +
                        "continuous scrolling in ONE call.")
            ),
            required = listOf("direction")
        ))
        add(typedDeclaration(
            "tap_element",
            "Tap a visible element. Prefer index from the latest " +
                "get_screen_elements snapshot ([1], [2], ...); " +
                "query text/label also works.",
            listOf(
                Triple("index", "INTEGER",
                    "Element index from the latest snapshot."),
                Triple("text_or_id", "STRING",
                    "Visible text/label (if no index)."),
                Triple("query", "STRING",
                    "Alias of text_or_id.")
            ),
            required = emptyList()
        ))
        add(typedDeclaration(
            "type_text",
            "Type text into a text field and submit (press Enter/Search) " +
                "by default. Use submit=true for searches.",
            listOf(
                Triple("text", "STRING", "The exact text to type."),
                Triple("target", "STRING",
                    "Optional hint/label/id of the input box."),
                Triple("index", "INTEGER",
                    "Optional index of the input box from the " +
                        "latest snapshot (preferred)."),
                Triple("submit", "BOOLEAN",
                    "Press Enter/Search after typing. Default true."),
                Triple("send", "BOOLEAN",
                    "User explicitly said send/post karo: tap the " +
                        "Send/Post/Comment button after typing.")
            ),
            required = listOf("text")
        ))
        add(typedDeclaration(
            "type_and_submit",
            "Compound fast-path: type text into the input at index " +
                "and press Enter/Search in ONE call (search boxes). " +
                "Prefer this over type_text + press_enter. For a " +
                "public send/post/comment use send=true with " +
                "confirmed=true only after explicit user approval " +
                "(explicit send karo with the text counts).",
            listOf(
                Triple("index", "INTEGER",
                    "Index of the input box from the latest snapshot."),
                Triple("text", "STRING", "The exact text to type."),
                Triple("pressEnter", "BOOLEAN",
                    "Press Enter/Search after typing. Default true."),
                Triple("send", "BOOLEAN",
                    "Public send/post/comment intent (Tier-2)."),
                Triple("confirmed", "BOOLEAN",
                    "User explicitly approved sending (Tier-2).")
            ),
            required = listOf("index", "text")
        ))
        add(declaration(
            "get_screen_elements",
            "Inspect the current screen: compact lines " +
                "[n] role \"label\" flags bounds for actionable/" +
                "informative elements only (up to 60). Same-app " +
                "repeats may return delta=true with only " +
                "added/changed (+) and removed (-) lines; " +
                "unchanged indexes stay valid. Call this before " +
                "tapping, then tap_element by index.",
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
                "display, sound, apps, battery, location, security, " +
                "privacy, notifications, language, date, storage, " +
                "nfc, or empty for main settings.")
        ))
        add(declaration(
            "see_screen",
            "Look at the screen visually (one screenshot). Use only " +
                "when the element list has no clear target: unlabeled " +
                "icons, images, PDFs, WebViews. Blocked on " +
                "password/OTP and banking/UPI/payment screens.",
            emptyMap()
        ))
        add(typedDeclaration(
            "tap_coordinates",
            "Tap exact screen coordinates, normalized 0..1000 " +
                "(0,0 top-left; 1000,1000 bottom-right). Use after " +
                "see_screen when no element index fits.",
            listOf(
                Triple("x_norm", "NUMBER", "X, 0..1000."),
                Triple("y_norm", "NUMBER", "Y, 0..1000.")
            ),
            required = listOf("x_norm", "y_norm")
        ))
        add(typedDeclaration(
            "long_press",
            "Long-press an element by index (preferred) or query.",
            listOf(
                Triple("index", "INTEGER",
                    "Element index from the latest snapshot."),
                Triple("query", "STRING", "Visible text/label.")
            ),
            required = emptyList()
        ))
        add(typedDeclaration(
            "swipe_gesture",
            "Swipe between normalized 0..1000 points. For sliders, " +
                "Reels/Shorts next-video, dismiss gestures.",
            listOf(
                Triple("x1", "NUMBER", "Start X, 0..1000."),
                Triple("y1", "NUMBER", "Start Y, 0..1000."),
                Triple("x2", "NUMBER", "End X, 0..1000."),
                Triple("y2", "NUMBER", "End Y, 0..1000."),
                Triple("durationMs", "INTEGER",
                    "Optional duration, default 350.")
            ),
            required = listOf("x1", "y1", "x2", "y2")
        ))
        add(declaration(
            "system_action",
            "Instant native system shortcut. action: flashlight_on, " +
                "flashlight_off, volume_up, volume_down, mute, " +
                "notifications, quick_settings, recents, lock_screen. " +
                "Use this instead of clicking through Settings menus.",
            mapOf("action" to "One of the listed actions.")
        ))
        add(typedDeclaration(
            "set_alarm",
            "Set an alarm natively (opens the clock app to confirm).",
            listOf(
                Triple("hour", "INTEGER", "Hour, 0..23."),
                Triple("minute", "INTEGER", "Minute, 0..59."),
                Triple("label", "STRING", "Optional label.")
            ),
            required = listOf("hour", "minute")
        ))
        add(typedDeclaration(
            "set_timer",
            "Set a countdown timer natively.",
            listOf(
                Triple("seconds", "INTEGER", "Duration in seconds."),
                Triple("label", "STRING", "Optional label.")
            ),
            required = listOf("seconds")
        ))
        add(declaration(
            "open_url",
            "Open a URL in the browser (bare domains and http " +
                "are normalized to https; other schemes are " +
                "refused). Result is a verified contract: only " +
                "VERIFIED_SUCCESS means the page really opened, " +
                "and only verifiedScreenSnippet may be described.",
            mapOf("url" to "URL or bare domain, e.g. example.com.")
        ))
        add(typedDeclaration(
            "toggle_mobile_data",
            "Turn mobile data on/off via Quick Settings tile / " +
                "Internet panel (Android 10+ blocks silent toggle). " +
                "Verified by tile state before confirming.",
            listOf(
                Triple("enable", "BOOLEAN",
                    "true = data on, false = data off.")
            ),
            required = listOf("enable")
        ))
        add(typedDeclaration(
            "toggle_hotspot",
            "Turn Wi-Fi hotspot on/off via Quick Settings tile / " +
                "Tether settings. Verified by switch state.",
            listOf(
                Triple("enable", "BOOLEAN",
                    "true = hotspot on, false = hotspot off.")
            ),
            required = listOf("enable")
        ))
        add(declaration(
            "youtube_search",
            "Fast-path: search YouTube directly via intent.",
            mapOf("query" to "What to search on YouTube.")
        ))
        add(declaration(
            "maps_navigate",
            "Fast-path: start Google Maps navigation to a place.",
            mapOf("destination" to "Place name or address.")
        ))
        add(typedDeclaration(
            "prepare_call",
            "Draft-only: open the dialer with the number filled. " +
                "NEVER places the call; user taps call themselves.",
            listOf(
                Triple("number", "STRING", "Phone number.")
            ),
            required = listOf("number")
        ))
        add(typedDeclaration(
            "prepare_sms",
            "Draft-only: open SMS composer with number + message. " +
                "NEVER sends; user taps send themselves.",
            listOf(
                Triple("number", "STRING", "Phone number."),
                Triple("message", "STRING", "Message draft text.")
            ),
            required = listOf("number")
        ))
        add(typedDeclaration(
            "prepare_whatsapp",
            "Draft-only: open WhatsApp chat with prefilled message. " +
                "NEVER sends; user taps send themselves.",
            listOf(
                Triple("number", "STRING",
                    "Phone number with country code."),
                Triple("message", "STRING", "Message draft text.")
            ),
            required = listOf("number")
        ))
        add(declaration(
            "open_system_panel",
            "Open a system panel directly: wifi, internet, " +
                "volume, bluetooth, battery, nfc, or location.",
            mapOf("panel" to "wifi | internet | volume | " +
                "bluetooth | battery | nfc | location")
        ))
        add(typedDeclaration(
            "get_unread_notifications",
            "Read active notifications (RAM-only, OTP/banking " +
                "redacted). Needs optional Notification access " +
                "enabled in Settings.",
            listOf(Triple("limit", "INTEGER", "Optional max, default 10.")),
            required = emptyList()
        ))
        add(typedDeclaration(
            "reply_notification",
            "Reply to a notification via RemoteInput without " +
                "opening the app, or dismiss it with " +
                "action=dismiss (text not needed then). Tier-2: " +
                "only pass confirmed=true after the user " +
                "explicitly approved this exact reply/dismiss " +
                "(their explicit send instruction with the text " +
                "counts; otherwise ask first).",
            listOf(
                Triple("index", "INTEGER", "Notification index."),
                Triple("text", "STRING", "Exact reply text."),
                Triple("action", "STRING",
                    "reply (default) or dismiss."),
                Triple("confirmed", "BOOLEAN",
                    "User explicitly approved this reply/dismiss.")
            ),
            required = listOf("index")
        ))
        add(declaration(
            "media_control",
            "Control media playback: play, pause, next, " +
                "previous, seek_forward_30s.",
            mapOf("action" to "play | pause | next | previous | " +
                "seek_forward_30s")
        ))
        add(declaration(
            "run_routine",
            "Run a voice routine by name: Study Time, Good " +
                "Night, Morning Brief, or a user-created one.",
            mapOf("name" to "Routine name.")
        ))
        add(typedDeclaration(
            "create_routine",
            "Create/edit a local routine. steps: semicolon list " +
                "of tool args, e.g. " +
                "system_action action=mute;set_timer seconds=1500",
            listOf(
                Triple("name", "STRING", "Routine name."),
                Triple("steps", "STRING", "Semicolon-separated steps.")
            ),
            required = listOf("name", "steps")
        ))
        add(declaration(
            "get_device_context",
            "Battery %, charging, connectivity, foreground app. " +
                "On-demand only, zero polling.",
            emptyMap()
        ))
        add(declaration(
            "read_clipboard_for_user",
            "Read clipboard ONLY when the user explicitly asks " +
                "about copied text. OTP/card/password blocked.",
            emptyMap()
        ))
        add(typedDeclaration(
            "submit_active_input",
            "Tap the Send/Post/Comment/Search button adjacent " +
                "to the focused input (YouTube comment etc). " +
                "Tier-2 for public send/post/comment/reply: " +
                "confirmed=true only after explicit user approval " +
                "(explicit send karo with text counts).",
            listOf(
                Triple("send", "BOOLEAN",
                    "true = public send/post intent."),
                Triple("confirmed", "BOOLEAN",
                    "User explicitly approved sending.")
            ),
            required = emptyList()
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
        add(typedDeclaration(
            "save_study_flashcard",
            "Save one SM-2 revision flashcard on-device after " +
                "explaining a concept or solving a problem (voice, " +
                "see_screen, or camera photo). Offer it first; " +
                "save when the user agrees or asks to remember it.",
            listOf(
                Triple("topic", "STRING",
                    "Subject/topic, e.g. Maths - Quadratic Equations."),
                Triple("front", "STRING",
                    "Question side of the card."),
                Triple("back", "STRING",
                    "Answer side: short, exam-ready.")
            ),
            required = listOf("topic", "front", "back")
        ))
        add(typedDeclaration(
            "start_revision_quiz",
            "Start/continue the SM-2 voice revision quiz: returns " +
                "due flashcards, weakest first. Ask ONE card's " +
                "front at a time and wait. After the user answers, " +
                "call again with graded_card_id + grade (0=blank, " +
                "3=correct with effort, 5=perfect) to record the " +
                "grade and get the next due cards.",
            listOf(
                Triple("topic", "STRING",
                    "Optional topic filter."),
                Triple("graded_card_id", "STRING",
                    "Optional id of the card just answered."),
                Triple("grade", "INTEGER",
                    "Optional SM-2 quality 0..5 for graded_card_id.")
            ),
            required = emptyList()
        ))
        add(typedDeclaration(
            "extract_text_from_image",
            "On-device offline OCR (Hindi + English): extract " +
                "text from the screen, the last camera-lens " +
                "photo, or the last shared image. Prefer this " +
                "over see_screen for text-only pages (notes, " +
                "PDF text, 'is photo ka text nikalo'). Blocked " +
                "on password/OTP and banking/UPI/payment " +
                "screens; secrets in the text are redacted. " +
                "Camera/shared need the user's capture/share " +
                "first — the result says so honestly when no " +
                "image is waiting.",
            listOf(
                Triple("source", "STRING",
                    "screen (default) | camera | shared."),
                Triple("script", "STRING",
                    "latin (default, English) | devanagari " +
                        "(Hindi).")
            ),
            required = emptyList()
        ))
        add(typedDeclaration(
            "scan_qr_code",
            "Scan a QR code with the zero-permission Play " +
                "Services scanner (no CAMERA permission). " +
                "First call (confirmed=false) only reads and " +
                "explains: website host (raw-IP/punycode " +
                "flagged), UPI merchant + amount, or Wi-Fi " +
                "SSID (password never read out). Read that " +
                "explanation to the user and ask; ONLY after " +
                "they say yes call again with confirmed=true " +
                "to open the link / their UPI app. Never " +
                "auto-pay, never touch a UPI PIN screen.",
            listOf(
                Triple("confirmed", "BOOLEAN",
                    "false first; true only after the user " +
                        "confirmed the explained destination.")
            ),
            required = emptyList()
        ))
        add(typedDeclaration(
            "set_nova_language",
            "Switch Nova's per-app + reply language: " +
                "hinglish | hi | en. Use when the user says " +
                "'pure Hindi me baat karo', 'English me bolo' " +
                "or 'Hinglish me baat karo'. Does not change " +
                "the phone's system language.",
            listOf(
                Triple("mode", "STRING",
                    "hinglish | hi | en")
            ),
            required = listOf("mode")
        ))
        add(typedDeclaration(
            "set_study_dnd",
            "Study Focus Do-Not-Disturb on/off. ON sets " +
                "priority-only DND (alarms and priority calls " +
                "still ring, never total silence) after " +
                "snapshotting the user's exact prior filter; " +
                "OFF restores that prior filter. Use when the " +
                "user says 'focus mode on', 'study dnd on/off' " +
                "or 'disturb mat karo padhai ke time'. If " +
                "policy access is not granted the result " +
                "explains the one Settings step.",
            listOf(
                Triple("enable", "BOOLEAN",
                    "true = focus DND on, false = restore prior.")
            ),
            required = listOf("enable")
        ))
        add(typedDeclaration(
            "pomodoro_timer",
            "Study Pomodoro focus timer (25/5, 50/10 or " +
                "custom minutes), fully offline with an OS " +
                "countdown notification and offline break " +
                "announcement. Use when the user says " +
                "'25 minute pomodoro shuru karo', 'pomodoro " +
                "band karo' or 'pomodoro kitna bacha'. " +
                "action=start|stop|status; focusMinutes/" +
                "breakMinutes optional (defaults 25/5, or " +
                "10 break when focus >= 50).",
            listOf(
                Triple("action", "STRING",
                    "start (default) | stop | status."),
                Triple("focusMinutes", "INTEGER",
                    "Focus minutes 1-180, default 25."),
                Triple("breakMinutes", "INTEGER",
                    "Break minutes 1-60, default 5 or 10.")
            ),
            required = emptyList()
        ))
        add(declaration(
            "get_focus_stats",
            "Today's top foreground apps and screen time " +
                "since local midnight (opt-in usage access; " +
                "on-demand only, no tracking). Use when the " +
                "user asks how long they used an app today or " +
                "to check study focus. If access is not " +
                "granted the result explains the one Settings " +
                "step; never invent numbers.",
            emptyMap()
        ))
        // ---- v1.5.18 PART4: missing capabilities only ---------
        // Existing 46 tools are unchanged; these 7 fill the
        // gaps (globals, element/gesture actions, hardware,
        // QS toggles, email/calendar drafts). Total 53.
        add(declaration(
            "global_action",
            "Android global action: home, back, recents, " +
                "notifications (open shade), " +
                "dismiss_notifications (close shade, Android " +
                "12+), quick_settings, lock_screen (Android " +
                "9+), power_dialog, split_screen. Verified by " +
                "screen change; unchanged = FAILED_NO_EFFECT.",
            mapOf("action" to "One of the listed actions.")
        ))
        add(typedDeclaration(
            "element_action",
            "Act on one element by index (preferred) or query: " +
                "double_tap, set_progress (sliders, with " +
                "valuePercent 0..100, verified by value " +
                "readback), expand, collapse, dismiss, " +
                "show_on_screen. Hash-verified; blocked on " +
                "password/OTP and banking/UPI/payment screens.",
            listOf(
                Triple("action", "STRING",
                    "double_tap | set_progress | expand | " +
                        "collapse | dismiss | show_on_screen."),
                Triple("index", "INTEGER",
                    "Element index from the latest snapshot."),
                Triple("query", "STRING",
                    "Visible text/label (if no index)."),
                Triple("valuePercent", "INTEGER",
                    "set_progress only: 0..100.")
            ),
            required = listOf("action")
        ))
        add(typedDeclaration(
            "gesture",
            "Coordinate gesture, normalized 0..1000: " +
                "double_tap at (x1,y1); drag or swipe " +
                "(x1,y1)->(x2,y2), drag holds longer so items " +
                "actually move; pinch_in / pinch_out around " +
                "(x1,y1) (default centre) for zoom. " +
                "Hash-verified; blocked inside banking/UPI/" +
                "payment apps and on password/OTP controls.",
            listOf(
                Triple("action", "STRING",
                    "double_tap | drag | swipe | pinch_in | " +
                        "pinch_out."),
                Triple("x1", "NUMBER", "Start/centre X, 0..1000."),
                Triple("y1", "NUMBER", "Start/centre Y, 0..1000."),
                Triple("x2", "NUMBER", "End X (drag/swipe)."),
                Triple("y2", "NUMBER", "End Y (drag/swipe)."),
                Triple("durationMs", "INTEGER",
                    "Optional duration; drag min 600.")
            ),
            required = listOf("action")
        ))
        add(typedDeclaration(
            "device_control",
            "Hardware control with state readback: " +
                "set_volume / volume_up / volume_down / mute / " +
                "unmute per stream (music, ring, alarm, " +
                "notification, call, system; levelPercent " +
                "0..100 for set_volume), set_brightness " +
                "(levelPercent 0..100), auto_rotate " +
                "(enable true/false), flashlight_on/off. " +
                "Brightness/auto-rotate need the Modify " +
                "system settings grant; without it the result " +
                "is PERMISSION_MISSING and that Settings page " +
                "opens for the user.",
            listOf(
                Triple("action", "STRING",
                    "set_volume | volume_up | volume_down | " +
                        "mute | unmute | set_brightness | " +
                        "auto_rotate | flashlight_on | " +
                        "flashlight_off."),
                Triple("stream", "STRING",
                    "music (default) | ring | alarm | " +
                        "notification | call | system."),
                Triple("levelPercent", "INTEGER",
                    "0..100 for set_volume/set_brightness."),
                Triple("enable", "BOOLEAN",
                    "auto_rotate: true = on, false = off.")
            ),
            required = listOf("action")
        ))
        add(typedDeclaration(
            "toggle_connectivity",
            "Turn wifi, mobile_data, bluetooth, hotspot or " +
                "location on/off via the Quick Settings tile / " +
                "settings switch, verified by tile/switch " +
                "state before confirming (Android blocks " +
                "silent toggles). Panel fallback is honest " +
                "when state cannot be verified. Prefer this " +
                "for wifi/bluetooth/location; " +
                "toggle_mobile_data/toggle_hotspot still work.",
            listOf(
                Triple("kind", "STRING",
                    "wifi | mobile_data | bluetooth | " +
                        "hotspot | location."),
                Triple("enable", "BOOLEAN",
                    "true = on, false = off.")
            ),
            required = listOf("kind", "enable")
        ))
        add(typedDeclaration(
            "prepare_email",
            "Draft-only: open the email composer with to/" +
                "subject/body filled. NEVER sends; the user " +
                "taps send themselves. Password/OTP/PIN text " +
                "is blocked by SafetyGate.",
            listOf(
                Triple("to", "STRING", "Recipient email."),
                Triple("subject", "STRING", "Optional subject."),
                Triple("body", "STRING", "Optional body draft.")
            ),
            required = listOf("to")
        ))
        add(typedDeclaration(
            "create_calendar_event",
            "Draft-only: open the calendar event editor " +
                "prefilled (title, beginIso local time like " +
                "2026-12-31T10:00, durationMinutes, " +
                "description, location). NEVER saves silently; " +
                "the user taps Save themselves, so never claim " +
                "the event is created, only that the editor " +
                "opened with the draft.",
            listOf(
                Triple("title", "STRING", "Event title."),
                Triple("beginIso", "STRING",
                    "Local begin: 2026-12-31T10:00 or " +
                        "2026-12-31 (09:00)."),
                Triple("durationMinutes", "INTEGER",
                    "Optional, default 60."),
                Triple("description", "STRING",
                    "Optional description."),
                Triple("location", "STRING", "Optional place.")
            ),
            required = listOf("title", "beginIso")
        ))
        // ---- v1.5.19: lock / unlock / sleep (53 -> 56) -------
        // unlock_phone takes NO arguments by design: the
        // credential lives only in encrypted on-device storage
        // and is entered locally; never ask the user for a PIN
        // or pattern, and never send one in a tool call.
        add(declaration(
            "lock_phone",
            "Lock the phone screen now (Android 9+ global " +
                "lock action), verified by the keyguard state. " +
                "Use when the user says 'phone lock karo', " +
                "'lock the phone' or similar.",
            emptyMap()
        ))
        add(declaration(
            "unlock_phone",
            "Unlock the phone using the PIN/pattern the user " +
                "saved locally in Nova Settings (entered on " +
                "the lock screen by Nova herself; the " +
                "credential is never shared with you). Takes " +
                "no arguments — NEVER ask the user for their " +
                "PIN or pattern. One attempt only; if the " +
                "result says BLOCKED_BY_OS_SECURITY or " +
                "NO_CREDENTIAL, relay that honestly and do " +
                "not retry. Use when the user says 'phone " +
                "unlock karo' or 'unlock the phone'.",
            emptyMap()
        ))
        add(declaration(
            "nova_sleep",
            "Put Nova to sleep/standby: stop speaking, end " +
                "the Live session, close overlays and listen " +
                "only for the 'Hey Nova' wake word. Use when " +
                "the user says 'nova so jao', 'chup ho jao', " +
                "'band ho jao', 'go to sleep', 'stop " +
                "listening', 'shut up nova', 'bye nova' or " +
                "similar. Say nothing after calling it.",
            emptyMap()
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
     * the server rejects the voice preset (close 1007/1008); that
     * retry also drops thinkingConfig ([includeThinkingConfig]).
     *
     * Implicit caching needs no client field: gemini-live-1 caches
     * the repeated system-instruction/tool prefix automatically
     * (gemini-4-live has no caching). No cachedContent/explicit
     * cache field is sent — inventing one would break setup.
     */
    fun buildSetupJson(
        model: String,
        voiceName: String,
        includeSpeechConfig: Boolean = true,
        studyMode: Boolean = false,
        includeThinkingConfig: Boolean = true,
        profile: StudyProfile? = null,
        language: com.shadow.agent.language.NovaLanguage =
            com.shadow.agent.language.NovaLanguage.DEFAULT,
        // Nova Brain context block (v1.5.19): top relevant
        // long-term memories, ~200-400 tokens, empty when none.
        brainContext: String = ""
    ): String =
        buildJsonObject {
            putJsonObject("setup") {
                put("model", "models/${model.removePrefix("models/")}")
                putJsonObject("generationConfig") {
                    putJsonArray("responseModalities") {
                        add(JsonPrimitive("AUDIO"))
                    }
                    if (includeThinkingConfig) {
                        putJsonObject("thinkingConfig") {
                            put(
                                "thinkingLevel",
                                thinkingLevelFor(studyMode)
                            )
                        }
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
                                    profile, studyMode, language
                                ) + if (brainContext.isBlank()) {
                                    ""
                                } else {
                                    "\n\n" + brainContext
                                }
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

    /**
     * realtimeInput single video/image frame (see_screen JPEG).
     * One frame only; the model reads it in the current turn.
     */
    fun buildImageJson(jpegBytes: ByteArray): String {
        val encoded = Base64.getEncoder().encodeToString(jpegBytes)
        return buildJsonObject {
            putJsonObject("realtimeInput") {
                putJsonObject("video") {
                    put("data", encoded)
                    put("mimeType", "image/jpeg")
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

    /** type_and_submit pressEnter flag; default true. */
    fun pressEnterArg(call: ToolCall): Boolean =
        (call.args["pressEnter"] ?: call.args["submit"])
            ?.lowercase() != "false"

    /** open_app_and_wait app name (appName, app_name alias). */
    fun appNameArg(call: ToolCall): String =
        call.args["appName"] ?: call.args["app_name"].orEmpty()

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
        // Same SafetyGate tier as open_app (payment apps confirm).
        "open_app_and_wait" -> PlannedAction(
            AgentActionType.OPEN_APP, text = appNameArg(call)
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
            AgentActionType.TAP,
            text = call.args["text_or_id"] ?: call.args["query"]
                ?: call.args["index"].orEmpty()
        )
        "type_text" -> PlannedAction(
            AgentActionType.TYPE, text = call.args["text"].orEmpty()
        )
        // Same SafetyGate tier as type_text (OTP/PIN blocked,
        // sending/payment phrases confirm in strict mode); the
        // public-send confirm is enforced again in ToolExecutor.
        "type_and_submit" -> PlannedAction(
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
        "see_screen" -> PlannedAction(
            AgentActionType.WAIT, text = "see screen"
        )
        "tap_coordinates" -> PlannedAction(
            AgentActionType.TAP,
            text = "coordinates " + call.args["x_norm"].orEmpty() +
                " " + call.args["y_norm"].orEmpty()
        )
        "long_press" -> PlannedAction(
            AgentActionType.LONG_PRESS,
            text = call.args["query"] ?: call.args["index"].orEmpty()
        )
        "swipe_gesture" -> PlannedAction(AgentActionType.SWIPE)
        "system_action" -> PlannedAction(
            AgentActionType.WAIT,
            text = "system " + call.args["action"].orEmpty()
        )
        "set_alarm" -> PlannedAction(
            AgentActionType.WAIT,
            text = "alarm " + call.args["label"].orEmpty()
        )
        "set_timer" -> PlannedAction(
            AgentActionType.WAIT,
            text = "timer " + call.args["label"].orEmpty()
        )
        "open_url" -> PlannedAction(
            AgentActionType.OPEN_APP, text = call.args["url"].orEmpty()
        )
        "toggle_mobile_data" -> PlannedAction(
            AgentActionType.WAIT, text = "toggle mobile data"
        )
        "toggle_hotspot" -> PlannedAction(
            AgentActionType.WAIT, text = "toggle hotspot"
        )
        "youtube_search" -> PlannedAction(
            AgentActionType.OPEN_APP,
            text = "youtube " + call.args["query"].orEmpty()
        )
        "maps_navigate" -> PlannedAction(
            AgentActionType.OPEN_APP,
            text = "maps " + call.args["destination"].orEmpty()
        )
        // Draft-only: planned text avoids sending phrases; the
        // intents themselves can never call/send.
        "prepare_call" -> PlannedAction(
            AgentActionType.WAIT, text = "prepare dial draft"
        )
        "prepare_sms" -> PlannedAction(
            AgentActionType.WAIT, text = "prepare message draft"
        )
        "prepare_whatsapp" -> PlannedAction(
            AgentActionType.WAIT, text = "prepare chat draft"
        )
        "open_system_panel" -> PlannedAction(
            AgentActionType.OPEN_APP,
            text = "settings panel " + call.args["panel"].orEmpty()
        )
        "get_unread_notifications" -> PlannedAction(
            AgentActionType.WAIT, text = "read notifications"
        )
        "reply_notification" -> PlannedAction(
            AgentActionType.TYPE, text = "reply draft"
        )
        "media_control" -> PlannedAction(
            AgentActionType.WAIT,
            text = "media " + call.args["action"].orEmpty()
        )
        "run_routine" -> PlannedAction(
            AgentActionType.WAIT,
            text = "routine " + call.args["name"].orEmpty()
        )
        "create_routine" -> PlannedAction(
            AgentActionType.WAIT, text = "save routine"
        )
        "get_device_context" -> PlannedAction(
            AgentActionType.WAIT, text = "device context"
        )
        "read_clipboard_for_user" -> PlannedAction(
            AgentActionType.WAIT, text = "read clipboard"
        )
        "submit_active_input" -> PlannedAction(
            AgentActionType.TAP, text = "submit input"
        )
        // Local-only save: no screen action, WAIT keeps SafetyGate
        // in the loop without matching any blocked/confirm phrase.
        "save_study_profile" -> PlannedAction(
            AgentActionType.WAIT, text = "save study profile"
        )
        // Local-only flashcard store: same WAIT treatment.
        "save_study_flashcard" -> PlannedAction(
            AgentActionType.WAIT, text = "save study flashcard"
        )
        "start_revision_quiz" -> PlannedAction(
            AgentActionType.WAIT, text = "start revision quiz"
        )
        // Read-only on-device OCR: WAIT keeps SafetyGate in the
        // loop; the executor additionally blocks password/
        // payment screens exactly like see_screen.
        "extract_text_from_image" -> PlannedAction(
            AgentActionType.WAIT, text = "extract text from image"
        )
        // Read-only opt-in usage summary.
        "get_focus_stats" -> PlannedAction(
            AgentActionType.WAIT, text = "focus stats"
        )
        // QR scan: WAIT keeps SafetyGate in the loop; the
        // executor enforces explain-first + confirmed handoff
        // (UPI/link never open on the first call).
        "scan_qr_code" -> PlannedAction(
            AgentActionType.WAIT, text = "scan qr code"
        )
        "set_nova_language" -> PlannedAction(
            AgentActionType.WAIT, text = "set nova language"
        )
        "set_study_dnd" -> PlannedAction(
            AgentActionType.WAIT, text = "set study focus dnd"
        )
        "pomodoro_timer" -> PlannedAction(
            AgentActionType.WAIT, text = "study pomodoro timer"
        )
        // v1.5.18 PART4 tiers: globals/hardware/toggles/drafts
        // are WAIT (screen phrases still hard-block in
        // evaluate); element_action is TAP so a "Delete"
        // target still hits the destructive confirmation;
        // gesture is SWIPE plus the executor's blind-gesture
        // hard block (payment app / password / OTP control).
        // Draft text deliberately avoids sending phrases: the
        // intents can never send/save, and the executor
        // hard-blocks password/OTP/PIN draft content.
        "global_action" -> PlannedAction(
            AgentActionType.WAIT,
            text = "global " + call.args["action"].orEmpty()
        )
        "element_action" -> PlannedAction(
            AgentActionType.TAP,
            text = call.args["query"]
                ?: call.args["index"].orEmpty()
        )
        "gesture" -> PlannedAction(
            AgentActionType.SWIPE,
            text = "gesture " + call.args["action"].orEmpty()
        )
        "device_control" -> PlannedAction(
            AgentActionType.WAIT,
            text = "device " + call.args["action"].orEmpty() +
                " " + call.args["stream"].orEmpty()
        )
        "toggle_connectivity" -> PlannedAction(
            AgentActionType.WAIT,
            text = "toggle " + call.args["kind"].orEmpty()
        )
        "prepare_email" -> PlannedAction(
            AgentActionType.WAIT, text = "prepare email draft"
        )
        "create_calendar_event" -> PlannedAction(
            AgentActionType.WAIT, text = "prepare calendar draft"
        )
        // v1.5.19 lock/unlock/sleep: WAIT tier (SafetyGate
        // screen phrases still hard-block in evaluate). The
        // planned text deliberately carries no credential and
        // no code-entry phrase: unlock entry is a local
        // gesture from encrypted storage, not typed text.
        "lock_phone" -> PlannedAction(
            AgentActionType.WAIT, text = "lock phone screen"
        )
        "unlock_phone" -> PlannedAction(
            AgentActionType.WAIT, text = "unlock phone locally"
        )
        "nova_sleep" -> PlannedAction(
            AgentActionType.WAIT, text = "nova sleep standby"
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
        if (!accessibilityAvailable && call.name !in
            ACCESSIBILITY_OPTIONAL_TOOLS) {
            return ToolOutcome(
                ToolDecision.ACCESSIBILITY_OFF,
                "Nova's Accessibility Service is off, so device control " +
                    "is unavailable. Ask the user to enable it from the " +
                    "banner in the Nova app."
            )
        }
        return ToolOutcome(ToolDecision.EXECUTE, "Executing ${call.name}")
    }

    /** Tools that work without the accessibility service. */
    val ACCESSIBILITY_OPTIONAL_TOOLS = setOf(
        // Launcher intent works without accessibility; the
        // foreground wait/snapshot is verified only when the
        // service is on (result says so honestly otherwise).
        "open_app_and_wait",
        "open_settings", "web_search", "save_study_profile",
        "save_study_flashcard", "start_revision_quiz",
        "system_action", "set_alarm", "set_timer", "open_url",
        "youtube_search", "maps_navigate", "prepare_call",
        "prepare_sms", "prepare_whatsapp", "open_system_panel",
        "toggle_mobile_data", "toggle_hotspot",
        "get_unread_notifications", "reply_notification",
        "media_control", "run_routine", "create_routine",
        "get_device_context", "read_clipboard_for_user",
        // OCR camera/shared and focus stats need no
        // accessibility; screen OCR checks inside the executor.
        "extract_text_from_image", "get_focus_stats",
        "scan_qr_code", "set_nova_language", "set_study_dnd",
        "pomodoro_timer",
        // v1.5.18: hardware + draft intents + QS panel
        // fallback work without accessibility (foreground
        // verification is then honestly PERMISSION_MISSING).
        // global_action / element_action / gesture need the
        // service and are deliberately NOT optional.
        "device_control", "toggle_connectivity",
        "prepare_email", "create_calendar_event",
        // v1.5.19: sleep needs no accessibility (it stops
        // audio/session/overlay). lock_phone/unlock_phone DO
        // need the service and are deliberately NOT optional.
        "nova_sleep"
    )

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
                "Settings — gemini-live-1 needs a paid-tier API key; " +
                "free-tier keys should pick gemini-4-live."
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
