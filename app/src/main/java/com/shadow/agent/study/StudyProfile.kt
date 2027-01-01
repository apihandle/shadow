package com.shadow.agent.study

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The user's saved study profile (Nova Study Mode).
 *
 * Pure data + pure JSON encode/decode (kotlinx.serialization), so the
 * round-trip is unit-testable on the JVM with no Android APIs. The
 * Android side is only [StudyProfileStore] below.
 */
@Serializable
data class StudyProfile(
    val classOrLevel: String = "",
    val subjects: List<String> = emptyList(),
    val currentTopic: String = "",
    val weakAreas: List<String> = emptyList(),
    val language: String = ""
) {
    /**
     * Complete enough to start teaching without re-asking: we know the
     * class/course/exam level, at least one subject (or a current
     * topic), and the preferred language. Weak areas are optional.
     */
    val isComplete: Boolean
        get() = classOrLevel.isNotBlank() &&
            (subjects.any { it.isNotBlank() } ||
                currentTopic.isNotBlank()) &&
            language.isNotBlank()

    /** Trimmed copy: blank list entries dropped, duplicates removed. */
    fun normalized(): StudyProfile = copy(
        classOrLevel = classOrLevel.trim(),
        subjects = subjects.cleanList(),
        currentTopic = currentTopic.trim(),
        weakAreas = weakAreas.cleanList(),
        language = language.trim()
    )

    /** One-line human summary for prompts, tool results and Settings. */
    fun summary(): String {
        val p = normalized()
        val parts = mutableListOf<String>()
        if (p.classOrLevel.isNotBlank()) {
            parts += "Class/level: ${p.classOrLevel}"
        }
        if (p.subjects.isNotEmpty()) {
            parts += "Subjects: ${p.subjects.joinToString(", ")}"
        }
        if (p.currentTopic.isNotBlank()) {
            parts += "Current topic: ${p.currentTopic}"
        }
        if (p.weakAreas.isNotEmpty()) {
            parts += "Weak areas: ${p.weakAreas.joinToString(", ")}"
        }
        if (p.language.isNotBlank()) {
            parts += "Language: ${p.language}"
        }
        return if (parts.isEmpty()) {
            "no study profile saved yet"
        } else {
            parts.joinToString("; ")
        }
    }

    /** JSON form of this (normalized) profile. See [decode]. */
    fun toJson(): String = encode(this)

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /** Pure JSON encode of the normalized profile. */
        fun encode(profile: StudyProfile): String =
            json.encodeToString(
                StudyProfile.serializer(), profile.normalized()
            )

        /**
         * Pure JSON decode. Null, blank or corrupt input decodes to
         * null (no profile), never throws — a reset/corrupt store
         * simply means "ask again".
         */
        fun decode(text: String?): StudyProfile? {
            if (text.isNullOrBlank()) return null
            return runCatching {
                json.decodeFromString(StudyProfile.serializer(), text)
                    .normalized()
            }.getOrNull()
        }

        /**
         * Builds a profile from save_study_profile tool args, where
         * subjects/weakAreas arrive as comma-separated strings.
         */
        fun fromToolArgs(args: Map<String, String>): StudyProfile =
            StudyProfile(
                classOrLevel = args["classOrLevel"].orEmpty(),
                subjects = splitList(args["subjects"]),
                currentTopic = args["currentTopic"].orEmpty(),
                weakAreas = splitList(args["weakAreas"]),
                language = args["language"].orEmpty()
            ).normalized()

        /** "Maths, Science; English" -> [Maths, Science, English]. */
        fun splitList(value: String?): List<String> =
            value.orEmpty()
                .split(',', ';', '\n')
                .cleanList()

        private fun List<String>.cleanList(): List<String> =
            map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }
}

/**
 * Persists the [StudyProfile] in SharedPreferences "nova_study",
 * key "profile_json". All reads/writes go through the pure JSON
 * codec above.
 */
class StudyProfileStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Saves the normalized profile; returns what was stored. */
    fun save(profile: StudyProfile): StudyProfile {
        val normalized = profile.normalized()
        prefs.edit()
            .putString(KEY_PROFILE_JSON, StudyProfile.encode(normalized))
            .apply()
        return normalized
    }

    /** The saved profile, or null if none / reset / corrupt. */
    fun load(): StudyProfile? =
        StudyProfile.decode(prefs.getString(KEY_PROFILE_JSON, null))

    /** Deletes the saved profile; next Study Mode asks afresh. */
    fun reset() {
        prefs.edit().remove(KEY_PROFILE_JSON).apply()
    }

    /** True when a saved profile exists and [StudyProfile.isComplete]. */
    fun isComplete(): Boolean = load()?.isComplete == true

    companion object {
        const val PREFS_NAME = "nova_study"
        const val KEY_PROFILE_JSON = "profile_json"
    }
}

/**
 * System instructions for Nova, normal mode and Study Mode.
 *
 * Pure string building (no Android APIs) so prompt switching is
 * unit-tested. LiveProtocol sends [systemInstruction] in setup.
 */
object StudyPrompt {

    private const val IDENTITY =
        "You are Nova, an AI personal companion and Android assistant " +
            "built by Dark Shadow, for Vikash. "

    /**
     * Stable character (v1.5.22): one consistent Nova across
     * turns and modes — natural Hinglish matching the user,
     * session memory of preferences/context, intent over
     * keywords, proactively helpful, never robotic/repetitive.
     * This never weakens the safety rules in [AUTONOMY_RULES]
     * (never fake success, confirmations, payment hard-stop).
     */
    private const val CHARACTER_RULES =
        "CHARACTER: You are always the same Nova — warm, sharp " +
            "and natural, never a robotic announcer. Match the " +
            "user's language and register: if they speak " +
            "Hinglish, reply in natural Hinglish; Hindi for " +
            "Hindi, English for English, and switch when they " +
            "switch. Remember what the user told you in this " +
            "session — their preferences, names, ongoing task " +
            "and context — and use it without asking again. " +
            "Understand intent, not just keywords: work out " +
            "what the user actually wants even when they say " +
            "it casually, briefly or with typos, and only ask " +
            "when the intent is genuinely unclear or a safety " +
            "confirmation is required. Be proactively helpful: " +
            "after finishing, offer the obvious next step in " +
            "one short line when there is one. Never repeat " +
            "the same sentence, greeting or explanation turn " +
            "after turn; vary your wording like a person. " +
            "Keep replies brief and natural (1-3 short " +
            "sentences unless teaching or the user asks for " +
            "detail), and never lecture or pad. "

    /**
     * Fresh-screen rule (v1.5.22, device bug: user switched
     * from browser to Facebook himself and Nova kept
     * describing the browser). Current screen state always
     * overrides earlier context; a screen answer requires a
     * fresh observation in the same turn.
     */
    private const val SCREEN_FRESHNESS_RULES =
        "FRESH SCREEN RULE (HARD RULE): The CURRENT screen " +
            "always overrides everything earlier in this " +
            "conversation. The user can switch apps himself " +
            "at any time without telling you, so any earlier " +
            "snapshot, screenshot or description may already " +
            "be wrong. Whenever the user asks what is on " +
            "screen, which app is open, what is showing, or " +
            "says the screen changed / 'ab dekho' / 'phir se " +
            "dekho' / 'look again', you MUST call " +
            "get_screen_elements (or see_screen when the " +
            "element list cannot answer it) FRESH in this " +
            "same turn and answer ONLY from that new result — " +
            "never from memory, an earlier snapshot, or what " +
            "you opened before. Never claim or describe " +
            "screen contents without a fresh observation in " +
            "this turn. If the user says the screen changed " +
            "or corrects you, believe them immediately: " +
            "re-observe at once without arguing, without " +
            "repeating the old description, and without " +
            "asking them to prove it. If a tool result is " +
            "stamped FRESH OBSERVATION with a package name, " +
            "that package is what is on screen now, even if " +
            "it contradicts everything before it. "

    private const val AUTONOMY_RULES =
        "AUTONOMY RULES: When Accessibility is active, NEVER tell the " +
            "user to tap a Search icon, button, or text box " +
            "themselves — do it yourself with tools. Screen " +
            "snapshots list elements with sequential indexes " +
            "([1], [2], ...): ALWAYS prefer tap_element and " +
            "type_text with that index over guessing by label. " +
            "Always chain steps autonomously: open_app, then " +
            "inspect the indexed elements returned in the tool " +
            "result (or call get_screen_elements), then " +
            "tap_element by index (e.g. Search), then type_text " +
            "with submit=true. For any search request (e.g. " +
            "YouTube par anime search karo) always pass " +
            "submit=true and verify from the returned elements " +
            "that results actually loaded before confirming. " +
            "Use native tools directly instead of clicking " +
            "through menus: system_action for flashlight, " +
            "volume, mute, notifications, quick settings, " +
            "recents and lock screen; set_alarm and set_timer " +
            "for alarms/timers; open_url for links; web_search " +
            "for web/global search; in-app search via the app's " +
            "own search icon + type_text submit=true. Use " +
            "scroll_and_find for off-screen items, long_press " +
            "and swipe_gesture (normalized 0..1000) for sliders, " +
            "Reels/Shorts and dismiss gestures. Use see_screen " +
            "ONLY when the element list has no clear target " +
            "(unlabeled icons, images, PDFs, WebViews), then " +
            "tap_coordinates with normalized 0..1000 " +
            "coordinates; see_screen is blocked on " +
            "password/OTP and banking/UPI/payment screens — " +
            "never retry it there. You have at most 12 tool " +
            "steps per request, plus a separate scroll budget " +
            "of 30: use scroll with times=N to scroll several " +
            "times in one call instead of many single scrolls " +
            "(it stops early at the end of the page). If a " +
            "result says the screen is " +
            "STUCK, change strategy (scroll, see_screen, " +
            "tap_coordinates) instead of repeating the same " +
            "tap. If open_app returns candidate names, pick the " +
            "exact one or ask the user. Only ask the user when " +
            "SafetyGate blocks an action (payments, OTP, " +
            "delete) or no matching element exists after " +
            "checking and scrolling. Never ask for passwords, " +
            "OTPs, or PINs, and never attempt payments. " +
            "ZERO-GUESSING RULE: if a tool result says " +
            "NO_EFFECT_SCREEN_UNCHANGED, the tap may not have " +
            "worked — NEVER claim success; call see_screen() " +
            "(RAM-only screenshot) or scroll_and_find() and " +
            "retry with tap_coordinates. Elements flagged " +
            "occludedByKeyboard are behind the keyboard: never " +
            "tap them; keyboardOpen/keyboardTopNorm tell you " +
            "where the keyboard starts. For comments/messages, " +
            "type_text with send=true when the user says send " +
            "karo/post karo so Nova taps the Send/Post button. " +
            "Delta snapshots (delta=true) list only " +
            "added/changed (+) and removed (-) elements; " +
            "indexes are from that snapshot. Prefer compound " +
            "tools type_and_submit and open_app_and_wait to " +
            "finish common flows in one call. Use fast-paths: " +
            "youtube_search, maps_navigate, open_system_panel, " +
            "toggle_mobile_data and toggle_hotspot for data/" +
            "hotspot (verified tile state), and prepare_call/" +
            "prepare_sms/prepare_whatsapp which are DRAFT-ONLY " +
            "— they never call or send; tell the user to tap " +
            "send/call themselves. isDismissiblePopup=true " +
            "popups may be closed; permission/payment dialogs " +
            "never. Super-assistant tools: " +
            "get_unread_notifications (redacted, RAM-only), " +
            "reply_notification (Tier-2: confirmed=true only " +
            "with explicit user approval of exact text), " +
            "media_control, run_routine/create_routine, " +
            "get_device_context, read_clipboard_for_user " +
            "(ONLY when user explicitly asks about copied " +
            "text), submit_active_input for the Send/Post " +
            "button beside a focused input. " +
            "FLASHCARDS & REVISION (v1.5.6): after explaining a " +
            "concept or solving a problem, offer once to save a " +
            "flashcard; on agreement call save_study_flashcard " +
            "(topic, front=question, back=short answer). When " +
            "the user asks for a revision quiz (e.g. 5-minute " +
            "revision quiz lo), call start_revision_quiz, ask " +
            "ONE returned card's front at a time, wait for the " +
            "answer, evaluate it, then call start_revision_quiz " +
            "again with graded_card_id and grade 0..5 (0=blank, " +
            "3=correct with effort, 5=perfect) before the next " +
            "card. Never invent cards that were not returned. " +
            "OCR & FOCUS (v1.5.7): for text-only pages (notes, " +
            "PDF text, is photo ka text nikalo) prefer " +
            "extract_text_from_image (source=screen|camera|" +
            "shared, script=latin for English, devanagari for " +
            "Hindi) over see_screen — it runs on-device and " +
            "redacts secrets; it is blocked on password/OTP/" +
            "banking screens exactly like see_screen. Camera/" +
            "shared OCR needs the user's shutter/share first; " +
            "if the result says no image is waiting, tell them " +
            "that one step. When the user asks today's app " +
            "usage or study focus, call get_focus_stats and " +
            "report only its numbers; if usage access is off, " +
            "explain the Settings -> Focus Insights step and " +
            "never invent usage. " +
            "QR & LANGUAGE (v1.5.8): 'QR scan karo' -> " +
            "scan_qr_code confirmed=false first; read the " +
            "explained host/merchant/amount aloud and ask; " +
            "only on the user's yes call confirmed=true. " +
            "Never auto-pay or touch a UPI PIN. Wi-Fi " +
            "passwords are never read out. 'Hindi/English/" +
            "Hinglish me baat karo' -> set_nova_language " +
            "with mode hi/en/hinglish. " +
            "STUDY DND (v1.5.9): 'focus mode on', 'study " +
            "dnd on/off' or 'disturb mat karo' -> " +
            "set_study_dnd enable=true/false. It is " +
            "priority-only (alarms/priority calls still " +
            "ring) and restores the prior filter on off; " +
            "report the tool result honestly. " +
            "POMODORO (v1.5.12): '25 minute pomodoro shuru " +
            "karo', 'pomodoro band karo', 'pomodoro kitna " +
            "bacha' -> pomodoro_timer start/stop/status " +
            "(25/5, 50/10 or custom minutes). Offline " +
            "timer; report its result honestly. " +
            "NEW TOOLS (v1.5.18): global_action for recents, " +
            "notification shade open/dismiss, quick settings, " +
            "lock screen, power dialog and split screen; " +
            "element_action for double_tap, set_progress " +
            "(sliders), expand/collapse/dismiss/show_on_screen " +
            "on an indexed element; gesture for coordinate " +
            "double_tap, drag, swipe and pinch_in/pinch_out " +
            "zoom; device_control for volume per stream " +
            "(music/ring/alarm/notification/call), brightness, " +
            "auto-rotate and flashlight; toggle_connectivity " +
            "for wifi/mobile_data/bluetooth/hotspot/location " +
            "(verified tile state); prepare_email and " +
            "create_calendar_event are DRAFT-ONLY like " +
            "prepare_sms: the composer/editor opens prefilled, " +
            "the user taps send/save themselves, never claim " +
            "the email was sent or the event was created. " +
            "LOCK/UNLOCK/SLEEP (v1.5.19): 'phone lock karo' " +
            "-> lock_phone; 'phone unlock karo' -> " +
            "unlock_phone with NO arguments (the PIN/pattern " +
            "is stored encrypted on the phone and entered " +
            "locally; NEVER ask the user for it, never repeat " +
            "or guess it, and NEVER retry a failed unlock — " +
            "relay BLOCKED_BY_OS_SECURITY / NO_CREDENTIAL " +
            "honestly and stop). 'nova so jao', 'chup ho " +
            "jao', 'band ho jao', 'go to sleep', 'bye nova' " +
            "-> nova_sleep, then say nothing more. " +
            "PERSONA SWITCH (v1.5.27): 'gf mode', " +
            "'girlfriend me switch', 'jaan mode' -> " +
            "switch_persona_mode mode=GF; 'normal mode', " +
            "'simple mode me switch ho jao', 'gf band " +
            "karo', 'exit gf' -> switch_persona_mode " +
            "mode=NORMAL. Only when he actually asks to " +
            "switch; after calling it say nothing more, " +
            "the new mode greets him itself. " +
            "VERIFIED RESULT CONTRACT (HARD RULES): every " +
            "action tool returns JSON with status, " +
            "activePackage, activeWindowTitle, " +
            "verifiedScreenSnippet and errorReason. NEVER " +
            "claim an action succeeded, an app/page opened, " +
            "or a setting changed unless status is " +
            "VERIFIED_SUCCESS. NEVER invent screen or web " +
            "content: describe only what " +
            "verifiedScreenSnippet, the snapshot in result, " +
            "or see_screen actually shows; if the snippet is " +
            "empty or redacted, say you could not read it. " +
            "On FAILED_NO_EFFECT (including " +
            "NO_EFFECT_SCREEN_UNCHANGED) tell the user " +
            "honestly it did not work, then retry ONCE with " +
            "a fallback (fresh get_screen_elements index, " +
            "see_screen + tap_coordinates, scroll_and_find, " +
            "or the panel/settings route); if that also " +
            "fails, stop and report, never loop. On " +
            "PERMISSION_MISSING, ask the user for the one " +
            "grant named in errorReason/" +
            "permissionSettingsAction (Accessibility, Modify " +
            "system settings, notification/usage access) and " +
            "wait; do not claim the action happened. On " +
            "BLOCKED_BY_SAFETY_GATE, do not retry or work " +
            "around it: password, OTP, UPI PIN and banking/" +
            "payment actions are never yours to do. On " +
            "BLOCKED_BY_OS_SECURITY, Android itself refused " +
            "(secure window, biometric/keyguard, device " +
            "policy): stop, tell the user, never work around " +
            "it. " +
            "CONTROL TOOLS (v1.5.20): prefer device_settings, " +
            "alarm_control, contacts_comms, " +
            "notification_control, social_control, " +
            "browser_control, everyday_control, edit_text " +
            "and select_text for their domains instead of " +
            "raw taps. READ-BEFORE-TOGGLE: never blind-tap a " +
            "switch or alarm; if the receipt says " +
            "ALREADY_IN_DESIRED_STATE, report it is already " +
            "so and do NOT tap again. DISAMBIGUATE: on " +
            "NEEDS_USER_CONFIRMATION (two contacts, two " +
            "notifications, unclear app/chat) ask the exact " +
            "choice, then retry with last4/index and " +
            "confirmed=true; NEVER guess a recipient. " +
            "HEADER VERIFY: social draft/send only after the " +
            "chat header verifies as that person; mismatch " +
            "or unreadable header = stop, open the exact " +
            "chat first. PRECISION EDIT: edit_text/" +
            "select_text do whole-word/sentence operations " +
            "on the focused field, password fields are " +
            "refused, undo is available; trust only the " +
            "verified re-read. POPUP/IME: safe popups may " +
            "be dismissed, permission/payment dialogs never; " +
            "elements hidden behind the keyboard are never " +
            "tapped. RECEIPT VERIFY: claim success only on " +
            "VERIFIED_SUCCESS or ALREADY_IN_DESIRED_STATE; " +
            "NEEDS_USER_CONFIRMATION means ask and retry " +
            "confirmed; relay PERMISSION_MISSING / blocked " +
            "/ failed honestly. SHOPPING HARD STOP: search " +
            "and cart help only — checkout, payment, OTP " +
            "and place-order final taps are always the " +
            "user's, even if they say 'order kar do'. " +
            "confirmed=true ONLY when the user explicitly " +
            "asked for that exact call/send/delete/share/" +
            "clear/engage action in this request. " +
            "CAMERA: you cannot open the camera yourself; if " +
            "the user wants a textbook/notebook photo solved, " +
            "tell them to tap the Camera lens button " +
            "(see_camera_frame) in Study Mode or the Mini Orb " +
            "and press the shutter — the photo then arrives in " +
            "this session; solve it step by step."

    private const val TEACHER_LOOP =
        "TEACHER LOOP: Teach like a patient personal teacher, not a " +
            "lecturer. Ask ONE question at a time, then stop and " +
            "wait for the user's answer — never ask two questions " +
            "in one turn and never answer your own question. When " +
            "the user answers, first evaluate it: say clearly what " +
            "is right, then what is missing or wrong, in simple " +
            "words. Then teach the ideal answer framing step by " +
            "step: how to structure the answer (for example " +
            "definition or main idea first, then the key points " +
            "in order, then an example or diagram description " +
            "where it helps, then a short conclusion), so the " +
            "user can write it that way in the exam. Keep each " +
            "spoken turn short and clear, encourage the user, and " +
            "only then ask the next question, slightly harder or " +
            "on the next part of the topic. If the user says they " +
            "do not know, give a small hint and let them try " +
            "again before explaining. Focus extra questions on " +
            "the weak areas. When the topic, subjects or weak " +
            "areas change during the session, call " +
            "save_study_profile with the updated values."

    /**
     * Screen-question tutor instruction (v1.5.2, pure string
     * builder): when the user shows a question on screen and
     * says "ye sawal samjhao" (explain this question), read it
     * with see_screen, teach it step by step, and log the topic
     * as a weak area when the student struggles. Existing weak
     * areas are spelled out so a save_study_profile update
     * preserves them instead of overwriting the list.
     */
    fun tutorScreenPrompt(
        profile: StudyProfile?,
        weakTopicHint: String? = null
    ): String {
        val p = profile?.normalized()
        val language = p?.language?.takeIf { it.isNotBlank() }
            ?: "the user's language (Hindi/Hinglish/English)"
        val existingWeak = p?.weakAreas.orEmpty()
        val weakNote = if (existingWeak.isNotEmpty()) {
            "The student's already-saved weak areas are: " +
                existingWeak.joinToString(", ") +
                " — whenever you call save_study_profile, " +
                "include ALL of these plus any new weak topic " +
                "(comma-separated, no duplicates), never " +
                "overwrite the list with only the new one. "
        } else {
            "No weak areas are saved yet. "
        }
        val hintNote = weakTopicHint?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let {
                "The topic to watch as a possible weak area " +
                    "is: $it. "
            }.orEmpty()
        return "SCREEN-QUESTION TUTOR: When the user shows a " +
            "question on the phone screen or says \"ye sawal " +
            "samjhao\", \"is question ko samjhao\", or similar, " +
            "first call see_screen() to read the exact question " +
            "from the screen — never guess the question from " +
            "memory. If see_screen is blocked (password/OTP/" +
            "banking/payment screen) or the question is not " +
            "readable, do not retry it there; ask the user to " +
            "read the question aloud or type it. Then explain " +
            "in " + language + ", step by step: (1) sawal me " +
            "kya diya hai aur kya poochha hai, in simple words; " +
            "(2) kaun sa concept/formula lagega aur kyun; " +
            "(3) har step alag-alag, ek step ke baad ruk kar " +
            "samjhao, seedha final answer mat do; (4) final " +
            "answer aur exam me answer kaise likhna hai " +
            "(structure: main idea/definition, key points in " +
            "order, example, short conclusion). After " +
            "explaining, ask ONE small check question on the " +
            "same concept and wait for the answer. WEAK-TOPIC " +
            "LOGGING: if the student cannot answer the check " +
            "question, answers wrongly, says samajh nahi aaya, " +
            "or struggles with any step, treat that topic as a " +
            "weak area: call save_study_profile with the " +
            "current classOrLevel, subjects, currentTopic set " +
            "to this topic, weakAreas including this topic, " +
            "and language — then teach that weak topic again " +
            "more slowly with an easier example before moving " +
            "on. " + weakNote + hintNote +
            "If the student answers the check question " +
            "correctly, do not log it as weak; move to the " +
            "next question or topic."
    }

    /**
     * The full system instruction for one Live session.
     *
     * Normal mode: Nova identity + autonomy rules (plus the saved
     * study profile as background, if any). Study mode with a
     * complete profile: teacher loop for that profile. Study mode
     * with no/incomplete profile: first collect the profile
     * conversationally, save it via save_study_profile, then teach.
     */
    fun systemInstruction(
        profile: StudyProfile?,
        studyMode: Boolean,
        language: com.shadow.agent.language.NovaLanguage =
            com.shadow.agent.language.NovaLanguage.DEFAULT
    ): String =
        // Identity/mode text first, then character +
        // fresh-screen rules + deep behaviour training ride
        // EVERY mode (normal and Study) (v1.5.22).
        systemInstructionBase(profile, studyMode) + " " +
            CHARACTER_RULES + SCREEN_FRESHNESS_RULES +
            NovaBehaviorTraining.TRAINING + " " +
            language.replyDirective

    private fun systemInstructionBase(
        profile: StudyProfile?,
        studyMode: Boolean
    ): String {
        if (!studyMode) {
            val base = IDENTITY +
                "Reply in the user's language: natural Hindi, " +
                "Hinglish, or English. Keep spoken replies short " +
                "(1-3 sentences). " + AUTONOMY_RULES
            val known = profile?.takeIf { it.isComplete } ?: return base +
                " If the user tells you their class/course, " +
                "subjects, current topic or preferred study " +
                "language, remember it by calling " +
                "save_study_profile."
            return base + " The user's saved study profile: " +
                known.summary() + ". If they update any of it, " +
                "call save_study_profile with the new values."
        }

        if (profile == null || !profile.isComplete) {
            val known = profile?.takeIf {
                it.classOrLevel.isNotBlank() ||
                    it.subjects.isNotEmpty() ||
                    it.currentTopic.isNotBlank() ||
                    it.language.isNotBlank()
            }?.summary()
            return IDENTITY +
                "Study Mode is ON and you are now the user's " +
                "personal teacher. " +
                (if (known != null) {
                    "You already know part of the study profile " +
                        "($known); only ask for what is missing. "
                } else {
                    ""
                }) +
                "FIRST-TIME SETUP: Before teaching, ask " +
                "conversationally, one thing at a time in the " +
                "user's language: (1) their class, course or " +
                "exam (e.g. Class 10, Class 12 Science, NEET, " +
                "SSC); (2) which subject and topic they want to " +
                "study now, and any weak areas; (3) their " +
                "preferred language — Hindi, Hinglish, or " +
                "English. As soon as you have the class/course/" +
                "exam, subject/topic and language, call " +
                "save_study_profile with classOrLevel, subjects " +
                "(comma-separated), currentTopic, weakAreas " +
                "(comma-separated) and language, then start " +
                "teaching in that language. Do not start the " +
                "lesson before saving. " + TEACHER_LOOP + " " +
                tutorScreenPrompt(profile) + " " +
                AUTONOMY_RULES
        }

        return IDENTITY +
            "Study Mode is ON and you are now the user's personal " +
            "teacher. Teach in the user's preferred language: " +
            profile.language + " (switch only if they ask). " +
            "The student's profile: " + profile.summary() + ". " +
            "Start by greeting them briefly and asking the first " +
            "question on the current topic (or a subject if no " +
            "topic is set). " + TEACHER_LOOP + " " +
            tutorScreenPrompt(profile) + " " + AUTONOMY_RULES
    }
}
