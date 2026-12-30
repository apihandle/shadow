package com.shadow.agent.offline

import com.shadow.agent.live.ToolCall
import kotlin.math.roundToLong

/**
 * Offline resilience pure logic (v1.5.4): a deterministic local
 * command router (Hinglish + English) and the jittered exponential
 * backoff policy for Gemini Live reconnects.
 *
 * Zero-Harm: the router only maps exact, unambiguous phrases to the
 * existing SafetyGate-checked native tools — anything else returns
 * null and falls through to Gemini (or an honest offline message).
 * No polling anywhere: reconnects are driven by NetworkCallback
 * events plus this bounded schedule (1s/2s/4s/8s, max 4 attempts).
 */
object LocalCommandRouter {

    /** A matched local command, ready for ToolExecutor.execute. */
    data class LocalCommand(
        val toolName: String,
        val args: Map<String, String> = emptyMap()
    ) {
        fun toToolCall(id: String): ToolCall =
            ToolCall(id = id, name = toolName, args = args)
    }

    private val ON_WORDS = setOf(
        "on", "chalao", "chala", "jalao", "jala", "start", "karo",
        "kar", "enable"
    )
    private val OFF_WORDS = setOf(
        "off", "band", "bujhado", "bujhao", "stop", "disable"
    )

    /**
     * Parses [raw] into a local command, or null when it is not an
     * exact local command. Matching is whole-phrase and conservative:
     * questions, long sentences and anything ambiguous return null.
     */
    fun parse(raw: String): LocalCommand? {
        val text = normalize(raw)
        if (text.isEmpty() || text.length > 80) return null
        val words = text.split(' ')

        // v1.5.19 sleep/lock/unlock first: exact phrases only
        // (SleepCommandLogic / LockCommandLogic), so "band ho
        // jao" can never be read as a volume/flashlight toggle.
        if (com.shadow.agent.invocation.SleepCommandLogic
                .isSleepCommand(raw)
        ) {
            return LocalCommand("nova_sleep")
        }
        if (com.shadow.agent.security.LockCommandLogic
                .isUnlockCommand(raw)
        ) {
            return LocalCommand("unlock_phone")
        }
        if (com.shadow.agent.security.LockCommandLogic
                .isLockCommand(raw)
        ) {
            return LocalCommand("lock_phone")
        }
        pomodoro(text, words)?.let { return it }
        studyDnd(text, words)?.let { return it }
        flashlight(text, words)?.let { return it }
        volume(text, words)?.let { return it }
        battery(text)?.let { return it }
        v1520(text, words)?.let { return it }
        alarm(text)?.let { return it }
        timer(text)?.let { return it }
        panel(text, words)?.let { return it }
        openApp(text)?.let { return it }
        return null
    }

    /** Lowercase, punctuation stripped, whitespace collapsed. */
    fun normalize(raw: String): String = raw.lowercase()
        .replace(Regex("[^a-z0-9:/ ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun hasOnOff(words: List<String>): Boolean? = when {
        words.any { it in OFF_WORDS } -> false
        words.any { it in ON_WORDS } -> true
        else -> null
    }

    // "study dnd on", "focus mode chalu karo", "dnd band karo",
    // "disturb mat karo" (on). Zero-quota local DND toggle.
    private fun studyDnd(
        text: String,
        words: List<String>
    ): LocalCommand? {
        val mentions = text.contains("study dnd") ||
            text.contains("focus mode") ||
            text.contains("focus dnd") ||
            words.any { it == "dnd" } ||
            text.contains("disturb mat")
        if (!mentions) return null
        // Questions about focus are conversation, not a toggle.
        if (text.contains("kitna") || text.contains("check")) {
            return null
        }
        val enable = when {
            text.contains("disturb mat") -> true
            else -> hasOnOff(words) ?: return null
        }
        return LocalCommand(
            "set_study_dnd",
            mapOf("enable" to enable.toString())
        )
    }

    // "25 minute pomodoro shuru karo", "pomodoro band karo",
    // "50/10 pomodoro", "pomodoro kitna bacha". Zero-quota local
    // study timer (v1.5.12); checked before the generic timer.
    private val pomodoroMinutes = Regex(
        """\b(\d{1,3})\s*(?:minute|minutes|min)\b"""
    )
    private val pomodoroPair = Regex(
        """\b(\d{1,3})\s*/\s*(\d{1,3})\b"""
    )

    private fun pomodoro(
        text: String,
        words: List<String>
    ): LocalCommand? {
        if (!text.contains("pomodoro")) return null
        if (words.any {
                it in setOf("band", "stop", "roko", "rok")
            }
        ) {
            return LocalCommand(
                "pomodoro_timer", mapOf("action" to "stop")
            )
        }
        if (text.contains("kitna") || text.contains("bacha") ||
            text.contains("status")
        ) {
            return LocalCommand(
                "pomodoro_timer", mapOf("action" to "status")
            )
        }
        val pair = pomodoroPair.find(text)
        val minutes = pomodoroMinutes.findAll(text)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .toList()
        val focus = pair?.groupValues?.get(1)?.toIntOrNull()
            ?: minutes.getOrNull(0) ?: 25
        val brk = pair?.groupValues?.get(2)?.toIntOrNull()
            ?: minutes.getOrNull(1)
            ?: if (focus >= 50) 10 else 5
        return LocalCommand(
            "pomodoro_timer",
            mapOf(
                "action" to "start",
                "focusMinutes" to focus.toString(),
                "breakMinutes" to brk.toString()
            )
        )
    }

    private fun flashlight(
        text: String,
        words: List<String>
    ): LocalCommand? {
        val mentions = listOf("flashlight", "torch", "flash light")
            .any { text.contains(it) }
        if (!mentions) return null
        val on = hasOnOff(words) ?: return null
        return LocalCommand(
            "system_action",
            mapOf(
                "action" to
                    if (on) "flashlight_on" else "flashlight_off"
            )
        )
    }

    private fun volume(
        text: String,
        words: List<String>
    ): LocalCommand? {
        val mentions = listOf("volume", "awaz", "awaaz", "sound")
            .any { text.contains(it) }
        if (!mentions) return null
        val action = when {
            words.any { it in setOf("mute", "band", "chup") } ->
                "mute"
            words.any {
                it in setOf(
                    "up", "badhao", "badao", "tez", "increase",
                    "zyada", "jyada"
                )
            } -> "volume_up"
            words.any {
                it in setOf(
                    "down", "kam", "ghatao", "decrease", "dhire",
                    "dheere"
                )
            } -> "volume_down"
            else -> return null
        }
        return LocalCommand(
            "system_action", mapOf("action" to action)
        )
    }

    private fun battery(text: String): LocalCommand? {
        val mentions = text.contains("battery") ||
            text.contains("charge kitna") ||
            text.contains("charging")
        if (!mentions) return null
        // Only status questions, not e.g. "battery saver on karo"
        // (that is a panel/settings request, handled elsewhere).
        if (text.contains("saver")) return null
        return LocalCommand("get_device_context")
    }

    // v1.5.20 exact routes: alarm list/next, notification
    // summary, wifi/bluetooth toggle (read-before-toggle in
    // device_settings). No offline call/send/delete routes:
    // ambiguity + confirmation keep those on the model path.
    private fun v1520(
        text: String,
        words: List<String>
    ): LocalCommand? {
        if (text in setOf(
                "alarm list dikhao", "mere alarm batao",
                "alarms dikhao", "alarm dikhao",
                "alarm list", "show alarms"
            )
        ) {
            return LocalCommand(
                "alarm_control", mapOf("action" to "list")
            )
        }
        if (text in setOf(
                "next alarm kab hai", "next alarm batao",
                "agla alarm kab hai", "next alarm"
            )
        ) {
            return LocalCommand(
                "alarm_control", mapOf("action" to "next")
            )
        }
        if (text in setOf(
                "notifications dikhao",
                "notification summary",
                "notifications batao",
                "notification dikhao"
            )
        ) {
            return LocalCommand(
                "notification_control",
                mapOf("action" to "summary")
            )
        }
        val toggleKind = when {
            words.any { it == "wifi" } -> "wifi"
            text.contains("bluetooth") -> "bluetooth"
            else -> null
        }
        if (toggleKind != null &&
            !text.contains("panel") &&
            !text.contains("settings")
        ) {
            val on = hasOnOff(words)
            if (on != null && words.size <= 5) {
                return LocalCommand(
                    "device_settings",
                    mapOf(
                        "action" to "toggle",
                        "kind" to toggleKind,
                        "enable" to on.toString(),
                        "confirmed" to "true"
                    )
                )
            }
        }
        return null
    }

    // "alarm 7 baje", "7:30 ka alarm lagao", "set alarm for 6 am",
    // "subah 5 baje alarm". 24h when hour > 12 or pm/shaam/raat.
    private val alarmTime = Regex(
        """\b(\d{1,2})(?::(\d{2}))?\s*(am|pm|baje)?\b"""
    )

    private fun alarm(text: String): LocalCommand? {
        if (!text.contains("alarm")) return null
        val match = alarmTime.find(text) ?: return null
        var hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: 0
        if (hour !in 0..23 || minute !in 0..59) return null
        val marker = match.groupValues[3]
        val evening = marker == "pm" ||
            listOf("shaam", "sham", "raat", "dopahar")
                .any { text.contains(it) }
        val morning = marker == "am" || text.contains("subah")
        if (hour in 1..12) {
            when {
                evening && hour != 12 -> hour += 12
                morning && hour == 12 -> hour = 0
            }
        }
        return LocalCommand(
            "set_alarm",
            mapOf(
                "hour" to hour.toString(),
                "minute" to minute.toString()
            )
        )
    }

    // "5 minute ka timer", "timer 30 seconds", "2 ghante timer".
    private val timerAmount = Regex(
        """\b(\d{1,4})\s*(second|seconds|sec|minute|minutes|min|""" +
            """ghante|ghanta|hour|hours)\b"""
    )

    private fun timer(text: String): LocalCommand? {
        if (!text.contains("timer")) return null
        val match = timerAmount.find(text) ?: return null
        val amount = match.groupValues[1].toLongOrNull()
            ?: return null
        val unitSeconds = when (match.groupValues[2]) {
            "second", "seconds", "sec" -> 1L
            "minute", "minutes", "min" -> 60L
            else -> 3600L
        }
        val seconds = amount * unitSeconds
        if (seconds !in 1..86_400L) return null
        return LocalCommand(
            "set_timer", mapOf("seconds" to seconds.toString())
        )
    }

    private fun panel(
        text: String,
        words: List<String>
    ): LocalCommand? {
        val panel = when {
            words.any { it == "wifi" || it == "wi" } -> "wifi"
            text.contains("bluetooth") -> "bluetooth"
            text.contains("internet panel") -> "internet"
            text.contains("battery panel") ||
                text.contains("battery settings") -> "battery"
            text.contains("volume panel") -> "volume"
            else -> return null
        }
        // "wifi on karo" is a toggle request for Gemini/accessibility,
        // not a panel open — only explicit panel/settings phrasing.
        val wantsPanel = text.contains("panel") ||
            text.contains("settings") || text.contains("kholo") ||
            text.contains("open")
        if (!wantsPanel) return null
        if (hasOnOff(words) != null &&
            !text.contains("panel") && !text.contains("settings")
        ) {
            return null
        }
        return LocalCommand(
            "open_system_panel", mapOf("panel" to panel)
        )
    }

    // "whatsapp kholo", "open calculator", "camera kholo".
    private val openSuffix = Regex("""^(.+?)\s+(kholo|open karo|chalao)$""")
    private val openPrefix = Regex("""^(open|launch)\s+(.+)$""")

    private fun openApp(text: String): LocalCommand? {
        val name = openSuffix.matchEntire(text)?.groupValues?.get(1)
            ?: openPrefix.matchEntire(text)?.groupValues?.get(2)
            ?: return null
        val cleaned = name.trim()
        // App names are short; long phrases are conversation.
        if (cleaned.isEmpty() || cleaned.split(' ').size > 3) {
            return null
        }
        if (cleaned in setOf(
                "flashlight", "torch", "wifi", "bluetooth",
                "settings panel"
            )
        ) {
            return null
        }
        return LocalCommand(
            "open_app", mapOf("app_name" to cleaned)
        )
    }
}

/**
 * Jittered exponential backoff for Live reconnects: base delays
 * 1s/2s/4s/8s, max [MAX_ATTEMPTS] attempts, ±25% jitter so a whole
 * fleet never retries in lockstep. Pure and deterministic given the
 * jitter fraction, so it is unit-testable without clocks.
 */
object BackoffPolicy {

    const val MAX_ATTEMPTS = 4
    val BASE_DELAYS_MS = listOf(1_000L, 2_000L, 4_000L, 8_000L)

    /**
     * Delay before reconnect attempt [attempt] (1-based), or null
     * when attempts are exhausted. [jitterFraction] in [-1, 1]
     * scales the base by up to ±25%.
     */
    fun delayMs(attempt: Int, jitterFraction: Double): Long? {
        if (attempt !in 1..MAX_ATTEMPTS) return null
        val base = BASE_DELAYS_MS[attempt - 1]
        val clamped = jitterFraction.coerceIn(-1.0, 1.0)
        return (base * (1.0 + 0.25 * clamped)).roundToLong()
            .coerceAtLeast(250L)
    }

    /** True while another reconnect attempt is allowed. */
    fun canRetry(attemptsSoFar: Int): Boolean =
        attemptsSoFar in 0 until MAX_ATTEMPTS

    /**
     * Reconnect decision after a transport drop: retry only when the
     * user still wants the session, attempts remain, and we are not
     * knowingly offline (offline pauses instead of burning attempts).
     */
    fun shouldSchedule(
        userWantsSession: Boolean,
        attemptsSoFar: Int,
        online: Boolean
    ): Boolean = userWantsSession && online &&
        canRetry(attemptsSoFar)
}
