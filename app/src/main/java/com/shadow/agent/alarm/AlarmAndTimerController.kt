package com.shadow.agent.alarm

import com.shadow.agent.accessibility.AgentLogic
import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.orchestrator.ReceiptStatus
import java.time.DayOfWeek
import java.time.LocalDateTime

/**
 * Pure v1.5.20 alarm & timer logic (no Android APIs, JVM
 * unit-tested): parse the clock app's alarm list from
 * accessibility nodes, read-before-toggle for alarm switches,
 * OEM delete-flow plans with verify-gone, dismiss / snooze /
 * timer / stopwatch intent specs, and next-alarm maths.
 *
 * Android intent construction lives in AlarmIntents. Deleting
 * an alarm is destructive: the plan marks the confirmation
 * step so the parent runs it through SafetyGate / user
 * confirmation, and success is only claimed after the alarm
 * is verified gone from a fresh list parse.
 */

enum class AlarmDay(val dayOfWeek: DayOfWeek) {
    MON(DayOfWeek.MONDAY), TUE(DayOfWeek.TUESDAY),
    WED(DayOfWeek.WEDNESDAY), THU(DayOfWeek.THURSDAY),
    FRI(DayOfWeek.FRIDAY), SAT(DayOfWeek.SATURDAY),
    SUN(DayOfWeek.SUNDAY)
}

/** One alarm row parsed from the clock app's list screen. */
data class AlarmEntry(
    val hour: Int,
    val minute: Int,
    val label: String = "",
    /** Null when the switch state could not be read. */
    val enabled: Boolean? = null,
    /** Empty = one-time / unknown repeat. */
    val days: Set<AlarmDay> = emptySet(),
    /** Node id of the row (tap target to open/edit). */
    val nodeId: Int? = null,
    /** Node id of the on/off switch, when separate. */
    val switchNodeId: Int? = null,
    val rawText: String = ""
) {
    /** "6:00 AM" style, matching clock-app display. */
    fun formatTime(): String {
        val suffix = if (hour < 12) "AM" else "PM"
        val hour12 = when {
            hour == 0 -> 12
            hour > 12 -> hour - 12
            else -> hour
        }
        return "%d:%02d %s".format(hour12, minute, suffix)
    }

    fun describe(): String =
        formatTime() +
            (if (label.isNotBlank()) " \"$label\"" else "") +
            when (enabled) {
                true -> " on"
                false -> " off"
                null -> " (state unknown)"
            } +
            if (days.isNotEmpty()) {
                " " + days.sortedBy { it.ordinal }
                    .joinToString(",") { it.name }
            } else {
                ""
            }
}

enum class AlarmToggleDecision {
    TAP_SWITCH,
    ALREADY_IN_DESIRED_STATE,
    STATE_UNKNOWN_OBSERVE,
    ALARM_NOT_FOUND
}

data class AlarmTogglePlan(
    val decision: AlarmToggleDecision,
    val entry: AlarmEntry?,
    val desiredEnabled: Boolean,
    val detail: String
) {
    fun receiptStatusOrNull(): ReceiptStatus? = when (decision) {
        AlarmToggleDecision.ALREADY_IN_DESIRED_STATE ->
            ReceiptStatus.ALREADY_IN_DESIRED_STATE
        AlarmToggleDecision.ALARM_NOT_FOUND ->
            ReceiptStatus.FAILED_NO_EFFECT
        AlarmToggleDecision.TAP_SWITCH,
        AlarmToggleDecision.STATE_UNKNOWN_OBSERVE -> null
    }
}

/** One step of the OEM alarm-delete flow. */
data class AlarmDeleteStep(
    val toolHint: String,
    val instruction: String,
    val query: String = "",
    /** Destructive confirmation: ask the user first. */
    val needsConfirmation: Boolean = false
)

/**
 * Typed intent spec (AlarmClock extras are Int/Boolean/
 * ArrayList, so the String-only ReliabilityLogic.IntentSpec
 * cannot carry them). AlarmIntents turns this into an Intent.
 */
data class AlarmIntentSpec(
    val action: String,
    val extras: Map<String, Any> = emptyMap()
)

object AlarmAndTimerController {

    // AlarmClock action / extra strings (android.provider
    // .AlarmClock). Literals keep this file Android-free; the
    // builder file cross-checks them against the constants.
    const val ACTION_SET_ALARM = "android.intent.action.SET_ALARM"
    const val ACTION_SHOW_ALARMS =
        "android.intent.action.SHOW_ALARMS"
    const val ACTION_DISMISS_ALARM =
        "android.intent.action.DISMISS_ALARM"
    const val ACTION_SNOOZE_ALARM =
        "android.intent.action.SNOOZE_ALARM"
    const val ACTION_SET_TIMER = "android.intent.action.SET_TIMER"
    const val ACTION_SHOW_TIMERS =
        "android.intent.action.SHOW_TIMERS"
    const val ACTION_DISMISS_TIMER =
        "android.intent.action.DISMISS_TIMER"

    private val TIME_REGEX = Regex(
        """\b(\d{1,2}):(\d{2})\s*([AaPp][Mm])?\b"""
    )

    private val DAY_WORDS: List<Pair<AlarmDay, List<String>>> =
        listOf(
            AlarmDay.MON to listOf("mon", "monday"),
            AlarmDay.TUE to listOf("tue", "tues", "tuesday"),
            AlarmDay.WED to listOf("wed", "wednesday"),
            AlarmDay.THU to listOf("thu", "thur", "thurs", "thursday"),
            AlarmDay.FRI to listOf("fri", "friday"),
            AlarmDay.SAT to listOf("sat", "saturday"),
            AlarmDay.SUN to listOf("sun", "sunday")
        )

    // ---- List parsing --------------------------------------------------

    /**
     * Parses alarm rows from clock-app nodes. A row is any node
     * whose text/description contains a time; the on/off state
     * comes from a checkable node in the same vertical band
     * (or the row itself), days and label from the row text.
     * Duplicate parses of the same alarm (row + aggregated
     * parent) are merged, preferring the one with a known
     * switch state.
     */
    fun parseAlarmList(nodes: List<RawNode>): List<AlarmEntry> {
        val switches = nodes.filter { it.isCheckable }
        val entries = mutableListOf<AlarmEntry>()
        for (node in nodes) {
            if (node.isPassword || node.occludedByKeyboard) {
                continue
            }
            val text = listOf(
                node.text, node.contentDescription,
                node.aggregatedLabel
            ).firstOrNull { TIME_REGEX.containsMatchIn(it) }
                ?: continue
            val match = TIME_REGEX.find(text) ?: continue
            val (hour, minute) = parseTimeMatch(match)
                ?: continue
            val rowSwitch = when {
                node.isCheckable -> node
                else -> switches.firstOrNull { switch ->
                    switch.id != node.id &&
                        verticalOverlap(node, switch)
                }
            }
            val enabled = rowSwitch?.let {
                ReliabilityLogic.tileState(it)
            } ?: stateFromText(text)
            entries += AlarmEntry(
                hour = hour,
                minute = minute,
                label = extractLabel(text, match.value),
                enabled = enabled,
                days = parseDays(text),
                nodeId = node.id,
                switchNodeId = rowSwitch?.id,
                rawText = text.trim()
            )
        }
        return dedupe(entries)
    }

    /** (hour24, minute) from a TIME_REGEX match, or null. */
    fun parseTimeMatch(match: MatchResult): Pair<Int, Int>? {
        val rawHour = match.groupValues[1].toIntOrNull()
            ?: return null
        val minute = match.groupValues[2].toIntOrNull()
            ?: return null
        if (minute !in 0..59) return null
        val amPm = match.groupValues[3].uppercase()
        val hour = when {
            amPm == "AM" -> if (rawHour == 12) 0 else rawHour
            amPm == "PM" ->
                if (rawHour == 12) 12 else rawHour + 12
            else -> rawHour
        }
        return if (hour in 0..23) hour to minute else null
    }

    /** Parses "6:00 AM" / "18:30" user/model text, or null. */
    fun parseTimeText(raw: String?): Pair<Int, Int>? {
        val match = TIME_REGEX.find(raw.orEmpty()) ?: return null
        return parseTimeMatch(match)
    }

    fun parseDays(text: String): Set<AlarmDay> {
        val lower = text.lowercase()
        if ("every day" in lower || "daily" in lower) {
            return AlarmDay.entries.toSet()
        }
        if ("weekday" in lower) {
            return setOf(
                AlarmDay.MON, AlarmDay.TUE, AlarmDay.WED,
                AlarmDay.THU, AlarmDay.FRI
            )
        }
        if ("weekend" in lower) {
            return setOf(AlarmDay.SAT, AlarmDay.SUN)
        }
        return DAY_WORDS.filter { (_, words) ->
            words.any { word ->
                Regex("\\b${Regex.escape(word)}\\b")
                    .containsMatchIn(lower)
            }
        }.map { it.first }.toSet()
    }

    private fun stateFromText(text: String): Boolean? {
        val lower = text.lowercase()
        return when {
            Regex("\\b(alarm on|turned on|enabled)\\b")
                .containsMatchIn(lower) -> true
            Regex("\\b(alarm off|turned off|disabled)\\b")
                .containsMatchIn(lower) -> false
            else -> null
        }
    }

    private fun extractLabel(
        text: String,
        timeText: String
    ): String {
        var rest = text.replace(timeText, " ")
        for ((_, words) in DAY_WORDS) {
            for (word in words) {
                rest = rest.replace(
                    Regex(
                        "\\b${Regex.escape(word)}\\b",
                        RegexOption.IGNORE_CASE
                    ),
                    " "
                )
            }
        }
        rest = rest.replace(
            Regex(
                "\\b(alarm|on|off|enabled|disabled|every day|" +
                    "daily|weekdays?|weekends?|am|pm)\\b",
                RegexOption.IGNORE_CASE
            ),
            " "
        )
        return rest.replace(Regex("[,|·•\\-–]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(60)
    }

    private fun verticalOverlap(a: RawNode, b: RawNode): Boolean {
        val top = maxOf(a.boundsTop, b.boundsTop)
        val bottom = minOf(a.boundsBottom, b.boundsBottom)
        val minHeight = minOf(
            a.boundsBottom - a.boundsTop,
            b.boundsBottom - b.boundsTop
        )
        return minHeight > 0 && bottom - top >= minHeight / 2
    }

    private fun dedupe(
        entries: List<AlarmEntry>
    ): List<AlarmEntry> {
        val byKey = LinkedHashMap<String, AlarmEntry>()
        for (entry in entries) {
            val key = "${entry.hour}:${entry.minute}:" +
                entry.label.lowercase()
            val existing = byKey[key]
            byKey[key] = when {
                existing == null -> entry
                existing.enabled == null &&
                    entry.enabled != null -> entry
                existing.switchNodeId == null &&
                    entry.switchNodeId != null -> entry
                else -> existing
            }
        }
        return byKey.values.sortedWith(
            compareBy({ it.hour }, { it.minute })
        )
    }

    /** Finds one alarm by time, label breaking ties. */
    fun findAlarm(
        entries: List<AlarmEntry>,
        hour: Int,
        minute: Int,
        label: String? = null
    ): AlarmEntry? {
        val atTime = entries.filter {
            it.hour == hour && it.minute == minute
        }
        if (atTime.isEmpty()) return null
        if (!label.isNullOrBlank()) {
            atTime.firstOrNull {
                it.label.equals(label, ignoreCase = true)
            }?.let { return it }
            atTime.firstOrNull {
                it.label.contains(label, ignoreCase = true)
            }?.let { return it }
        }
        return atTime.first()
    }

    fun formatAlarmList(entries: List<AlarmEntry>): String =
        if (entries.isEmpty()) {
            "No alarms found in the clock app list."
        } else {
            entries.joinToString("\n") { "- ${it.describe()}" }
        }

    /**
     * Next enabled alarm at/after [from], honouring repeat
     * days when present (empty days = next occurrence of the
     * time, today or tomorrow). Null when none is enabled.
     */
    fun nextEnabledAlarm(
        entries: List<AlarmEntry>,
        from: LocalDateTime
    ): Pair<AlarmEntry, LocalDateTime>? {
        var best: Pair<AlarmEntry, LocalDateTime>? = null
        for (entry in entries) {
            if (entry.enabled != true) continue
            for (dayOffset in 0..7) {
                val date = from.toLocalDate().plusDays(
                    dayOffset.toLong()
                )
                if (entry.days.isNotEmpty() &&
                    entry.days.none {
                        it.dayOfWeek == date.dayOfWeek
                    }
                ) {
                    continue
                }
                val candidate = date.atTime(
                    entry.hour, entry.minute
                )
                if (candidate.isAfter(from)) {
                    if (best == null ||
                        candidate.isBefore(best.second)
                    ) {
                        best = entry to candidate
                    }
                    break
                }
            }
        }
        return best
    }

    // ---- Read-before-toggle ----------------------------------------------

    /**
     * Toggle decision for one alarm. Already-desired means no
     * tap; unknown switch state observes first (a blind tap
     * could silence tomorrow's wake-up alarm).
     */
    fun togglePlan(
        entry: AlarmEntry?,
        desiredEnabled: Boolean,
        allowBlindTap: Boolean = false
    ): AlarmTogglePlan {
        if (entry == null) {
            return AlarmTogglePlan(
                AlarmToggleDecision.ALARM_NOT_FOUND, null,
                desiredEnabled,
                "Alarm not found in the list; re-open the " +
                    "clock app and re-read before claiming."
            )
        }
        return when {
            entry.enabled == desiredEnabled -> AlarmTogglePlan(
                AlarmToggleDecision.ALREADY_IN_DESIRED_STATE,
                entry, desiredEnabled,
                "Alarm ${entry.formatTime()} already " +
                    (if (desiredEnabled) "on" else "off") +
                    "; not tapping."
            )
            entry.enabled == null && !allowBlindTap ->
                AlarmTogglePlan(
                    AlarmToggleDecision.STATE_UNKNOWN_OBSERVE,
                    entry, desiredEnabled,
                    "Alarm ${entry.formatTime()} switch state " +
                        "unreadable; observe before tapping."
                )
            else -> AlarmTogglePlan(
                AlarmToggleDecision.TAP_SWITCH, entry,
                desiredEnabled,
                "Tap the ${entry.formatTime()} alarm switch " +
                    "once, then re-read the list."
            )
        }
    }

    /** Post-tap proof from a fresh list parse. */
    fun verifyToggled(
        afterEntries: List<AlarmEntry>,
        target: AlarmEntry,
        desiredEnabled: Boolean
    ): ReceiptStatus {
        val after = findAlarm(
            afterEntries, target.hour, target.minute,
            target.label.ifBlank { null }
        ) ?: return ReceiptStatus.FAILED_NO_EFFECT
        return if (after.enabled == desiredEnabled) {
            ReceiptStatus.VERIFIED_SUCCESS
        } else {
            ReceiptStatus.FAILED_NO_EFFECT
        }
    }

    // ---- Delete flow + verify-gone ----------------------------------------

    /**
     * OEM delete flow. Google Clock: tap row -> trash icon.
     * Samsung/Xiaomi/Infinix: long-press row -> Delete, or open
     * edit -> Delete. The plan tries in that order, marks the
     * destructive confirmation for user approval, and ends
     * with verify-gone on a fresh list parse.
     */
    fun deletePlan(
        entry: AlarmEntry,
        manufacturer: String? = null
    ): List<AlarmDeleteStep> {
        val time = entry.formatTime()
        val longPressFirst = when (
            manufacturer?.lowercase()?.trim()
        ) {
            "samsung", "xiaomi", "redmi", "poco", "infinix",
            "tecno", "vivo", "oppo", "realme" -> true
            else -> false
        }
        val openStep = if (longPressFirst) {
            AlarmDeleteStep(
                "long_press",
                "Long-press the $time alarm row to enter " +
                    "selection mode",
                time
            )
        } else {
            AlarmDeleteStep(
                "tap_element",
                "Tap the $time alarm row to open its edit " +
                    "screen",
                time
            )
        }
        return listOf(
            AlarmDeleteStep(
                "alarm_control",
                "Open the clock app alarm list and re-read " +
                    "it; confirm the $time alarm is present " +
                    "before deleting anything",
                "list"
            ),
            openStep,
            AlarmDeleteStep(
                "tap_element",
                "Tap Delete / trash icon (labels: Delete, " +
                    "Remove, trash). If absent, long-press the " +
                    "row instead and look again — one retry " +
                    "maximum",
                "Delete"
            ),
            AlarmDeleteStep(
                "tap_element",
                "Confirmation dialog: tap Delete/OK only " +
                    "after user confirmation",
                "Delete",
                needsConfirmation = true
            ),
            AlarmDeleteStep(
                "get_screen_elements",
                "Re-read the alarm list and verify the " +
                    "$time alarm is gone (verifyDeleted); " +
                    "still present = FAILED_NO_EFFECT, do " +
                    "not claim deleted",
                "verify_gone"
            )
        )
    }

    /**
     * Verify-gone: the target alarm must be absent from the
     * after-list. Same time with a different label still
     * present counts as present only when labels match (or the
     * target had no label, where time alone identifies it).
     */
    fun verifyDeleted(
        afterEntries: List<AlarmEntry>,
        target: AlarmEntry
    ): ReceiptStatus {
        val stillThere = afterEntries.any { entry ->
            entry.hour == target.hour &&
                entry.minute == target.minute &&
                (target.label.isBlank() ||
                    entry.label.equals(
                        target.label, ignoreCase = true
                    ))
        }
        return if (stillThere) {
            ReceiptStatus.FAILED_NO_EFFECT
        } else {
            ReceiptStatus.VERIFIED_SUCCESS
        }
    }

    // ---- Intent specs -------------------------------------------------------

    /**
     * SET_ALARM spec. [days] uses Calendar day numbers
     * (1=Sunday..7=Saturday) as AlarmClock.EXTRA_DAYS expects.
     * Null when hour/minute are invalid (reuses AgentLogic).
     */
    fun setAlarmSpec(
        hour: Int,
        minute: Int,
        label: String = "",
        skipUi: Boolean = false,
        days: Set<AlarmDay> = emptySet()
    ): AlarmIntentSpec? {
        AgentLogic.validAlarm(
            hour.toString(), minute.toString()
        ) ?: return null
        val extras = mutableMapOf<String, Any>(
            "android.intent.extra.alarm.HOUR" to hour,
            "android.intent.extra.alarm.MINUTES" to minute,
            "android.intent.extra.alarm.MESSAGE" to label,
            "android.intent.extra.alarm.SKIP_UI" to skipUi
        )
        if (days.isNotEmpty()) {
            extras["android.intent.extra.alarm.DAYS"] =
                ArrayList(days.map { calendarDay(it) })
        }
        return AlarmIntentSpec(ACTION_SET_ALARM, extras)
    }

    fun showAlarmsSpec(): AlarmIntentSpec =
        AlarmIntentSpec(ACTION_SHOW_ALARMS)

    /**
     * DISMISS_ALARM spec: by label, by time, next upcoming, or
     * all. Exactly the search mode AlarmClock defines; the
     * parent verifies by re-reading the list afterwards.
     */
    fun dismissAlarmSpec(
        label: String? = null,
        hour: Int? = null,
        minute: Int? = null,
        all: Boolean = false
    ): AlarmIntentSpec {
        val extras = mutableMapOf<String, Any>(
            "android.intent.extra.alarm.SKIP_UI" to true
        )
        when {
            all -> extras[
                "android.intent.extra.alarm.SEARCH_MODE"
            ] = 3 // VALUE_ALARM_SEARCH_MODE_ALL
            !label.isNullOrBlank() -> {
                extras["android.intent.extra.alarm.SEARCH_MODE"] =
                    0 // VALUE_ALARM_SEARCH_MODE_LABEL
                extras["android.intent.extra.alarm.MESSAGE"] =
                    label
            }
            hour != null && minute != null -> {
                extras["android.intent.extra.alarm.SEARCH_MODE"] =
                    1 // VALUE_ALARM_SEARCH_MODE_TIME
                extras["android.intent.extra.alarm.HOUR"] = hour
                extras["android.intent.extra.alarm.MINUTES"] =
                    minute
            }
            else -> extras[
                "android.intent.extra.alarm.SEARCH_MODE"
            ] = 2 // VALUE_ALARM_SEARCH_MODE_NEXT
        }
        return AlarmIntentSpec(ACTION_DISMISS_ALARM, extras)
    }

    /** SNOOZE_ALARM spec; duration 1..60 minutes when given. */
    fun snoozeAlarmSpec(
        label: String? = null,
        durationMinutes: Int? = null
    ): AlarmIntentSpec {
        val extras = mutableMapOf<String, Any>(
            "android.intent.extra.alarm.SKIP_UI" to true
        )
        if (!label.isNullOrBlank()) {
            extras["android.intent.extra.alarm.SEARCH_MODE"] = 0
            extras["android.intent.extra.alarm.MESSAGE"] = label
        } else {
            extras["android.intent.extra.alarm.SEARCH_MODE"] = 2
        }
        durationMinutes?.takeIf { it in 1..60 }?.let {
            extras[
                "android.intent.extra.alarm.SNOOZE_DURATION"
            ] = it
        }
        return AlarmIntentSpec(ACTION_SNOOZE_ALARM, extras)
    }

    /** SET_TIMER spec; null outside 1..86400 seconds. */
    fun setTimerSpec(
        seconds: Int,
        label: String = "",
        skipUi: Boolean = false
    ): AlarmIntentSpec? {
        AgentLogic.validTimerSeconds(seconds.toString())
            ?: return null
        return AlarmIntentSpec(
            ACTION_SET_TIMER,
            mapOf(
                "android.intent.extra.alarm.LENGTH" to seconds,
                "android.intent.extra.alarm.MESSAGE" to label,
                "android.intent.extra.alarm.SKIP_UI" to skipUi
            )
        )
    }

    fun showTimersSpec(): AlarmIntentSpec =
        AlarmIntentSpec(ACTION_SHOW_TIMERS)

    /** DISMISS_TIMER spec: by label or all timers. */
    fun dismissTimerSpec(
        label: String? = null,
        all: Boolean = false
    ): AlarmIntentSpec {
        val extras = mutableMapOf<String, Any>(
            "android.intent.extra.alarm.SKIP_UI" to true
        )
        when {
            all -> extras[
                "android.intent.extra.alarm.TIMER_SEARCH_MODE"
            ] = 1 // VALUE_TIMER_SEARCH_MODE_ALL
            !label.isNullOrBlank() -> {
                extras[
                    "android.intent.extra.alarm.TIMER_SEARCH_MODE"
                ] = 0 // VALUE_TIMER_SEARCH_MODE_LABEL
                extras["android.intent.extra.alarm.MESSAGE"] =
                    label
            }
            else -> extras[
                "android.intent.extra.alarm.TIMER_SEARCH_MODE"
            ] = 1
        }
        return AlarmIntentSpec(ACTION_DISMISS_TIMER, extras)
    }

    /**
     * Stopwatch has no public AlarmClock intent. Honest plan:
     * open the clock app, tap the Stopwatch tab, then the
     * Start/Pause/Reset control, verifying the elapsed-time
     * text changes. Never claim an intent did it.
     */
    fun stopwatchPlan(
        action: String
    ): List<AlarmDeleteStep> {
        val control = when (action.lowercase().trim()) {
            "start", "resume" -> "Start"
            "pause", "stop" -> "Pause"
            "reset" -> "Reset"
            "lap" -> "Lap"
            else -> "Start"
        }
        return listOf(
            AlarmDeleteStep(
                "alarm_control",
                "Open the clock app (SHOW_ALARMS)",
                "show_alarms"
            ),
            AlarmDeleteStep(
                "tap_element",
                "Tap the Stopwatch tab",
                "Stopwatch"
            ),
            AlarmDeleteStep(
                "tap_element",
                "Tap $control; if the label differs on this " +
                    "OEM clock, read the screen first",
                control
            ),
            AlarmDeleteStep(
                "get_screen_elements",
                "Verify elapsed-time text " +
                    if (control == "Start") {
                        "is counting up"
                    } else {
                        "matches the requested state"
                    },
                "verify"
            )
        )
    }

    /** "25 min" / "1 h 5 min" / "45 sec" for timer speech. */
    fun formatDuration(seconds: Int): String {
        val total = seconds.coerceAtLeast(0)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val secs = total % 60
        return when {
            hours > 0 && minutes > 0 -> "$hours h $minutes min"
            hours > 0 -> "$hours h"
            minutes > 0 && secs > 0 -> "$minutes min $secs sec"
            minutes > 0 -> "$minutes min"
            else -> "$secs sec"
        }
    }

    /** AlarmDay -> java.util.Calendar day number (Sun=1). */
    fun calendarDay(day: AlarmDay): Int = when (day) {
        AlarmDay.SUN -> 1
        AlarmDay.MON -> 2
        AlarmDay.TUE -> 3
        AlarmDay.WED -> 4
        AlarmDay.THU -> 5
        AlarmDay.FRI -> 6
        AlarmDay.SAT -> 7
    }
}
