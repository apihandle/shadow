package com.shadow.agent.focus

import java.time.Instant
import java.time.ZoneId

/**
 * Pure logic for on-demand Focus Insights (v1.5.7): AppOps
 * branching, local-midnight window, usage aggregation and the
 * summary the model reads aloud. No Android APIs, no polling, no
 * stored history — the Android read lives in [FocusStatsReader]
 * and runs only when the user asks.
 */
object FocusLogic {

    /** Which AppOpsManager call verifies PACKAGE_USAGE_STATS. */
    enum class AppOpsCheck {
        /** API 29+: AppOpsManager.unsafeCheckOpNoThrow. */
        UNSAFE_CHECK_OP_NO_THROW,
        /** API 26-28: AppOpsManager.checkOpNoThrow. */
        CHECK_OP_NO_THROW
    }

    /**
     * PACKAGE_USAGE_STATS is an app-op, not a runtime permission:
     * checkSelfPermission always returns PERMISSION_DENIED for it
     * and must never be used. API 29+ uses unsafeCheckOpNoThrow;
     * API 26-28 uses checkOpNoThrow.
     */
    fun appOpsCheckFor(sdkInt: Int): AppOpsCheck =
        if (sdkInt >= 29) {
            AppOpsCheck.UNSAFE_CHECK_OP_NO_THROW
        } else {
            AppOpsCheck.CHECK_OP_NO_THROW
        }

    /**
     * Local midnight (00:00) of the day containing [nowMs] in
     * [zone], matching Android Digital Wellbeing's "today".
     */
    fun localMidnightMs(nowMs: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(nowMs)
            .atZone(zone)
            .toLocalDate()
            .atStartOfDay(zone)
            .toInstant()
            .toEpochMilli()

    /** One app's foreground time today. */
    data class AppUsage(
        val packageName: String,
        val label: String,
        val foregroundMs: Long
    )

    /**
     * Merges INTERVAL_DAILY buckets per package (the same package
     * can appear in several buckets), drops zero/negative time and
     * Nova itself, sorts most-used first and caps the list.
     */
    fun aggregate(
        entries: List<AppUsage>,
        excludePackage: String = "",
        limit: Int = 5
    ): List<AppUsage> =
        entries
            .filter { it.foregroundMs > 0 }
            .filter { it.packageName != excludePackage }
            .groupBy { it.packageName }
            .map { (pkg, group) ->
                AppUsage(
                    packageName = pkg,
                    label = group.firstOrNull {
                        it.label.isNotBlank()
                    }?.label ?: pkg,
                    foregroundMs = group.sumOf { it.foregroundMs }
                )
            }
            .sortedByDescending { it.foregroundMs }
            .take(limit.coerceIn(1, 20))

    /** "2h 15m", "45m", "30s" — short spoken-friendly duration. */
    fun formatDuration(ms: Long): String {
        val totalMinutes = (ms.coerceAtLeast(0) / 60_000L)
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return when {
            hours > 0 && minutes > 0 -> "${hours}h ${minutes}m"
            hours > 0 -> "${hours}h"
            minutes > 0 -> "${minutes}m"
            else -> "${(ms.coerceAtLeast(0) / 1_000L)}s"
        }
    }

    /** Suggest Study Time after a heavy screen-time day. */
    fun shouldSuggestStudyTime(topApps: List<AppUsage>): Boolean {
        val total = topApps.sumOf { it.foregroundMs }
        val top = topApps.firstOrNull()?.foregroundMs ?: 0L
        return total >= 2 * 60 * 60_000L ||
            top >= 45 * 60_000L
    }

    /** Model-facing summary of today's top apps. */
    fun summarize(topApps: List<AppUsage>): String {
        if (topApps.isEmpty()) {
            return "Focus stats (today since local midnight): " +
                "no foreground app usage recorded yet today."
        }
        val total = topApps.sumOf { it.foregroundMs }
        val lines = topApps.mapIndexed { index, app ->
            "${index + 1}. ${app.label} — " +
                formatDuration(app.foregroundMs)
        }
        val suggestion = if (shouldSuggestStudyTime(topApps)) {
            " Screen time aaj zyada hai — user ko Study Time " +
                "routine suggest karo (run_routine name=" +
                "\"Study Time\") agar woh padhna chahe; zabardasti " +
                "mat karo."
        } else {
            ""
        }
        return "Focus stats (today since local midnight, " +
            "top apps total ${formatDuration(total)}):\n" +
            lines.joinToString("\n") + suggestion
    }

    /** Honest opt-in message when usage access is not granted. */
    const val NOT_GRANTED_MESSAGE =
        "Focus Insights is opt-in and usage access is not " +
            "granted yet, so I cannot read today's app usage. " +
            "Tell the user: Nova Settings -> Focus Insights -> " +
            "Usage access on karo (system screen khulegi, Nova " +
            "ko allow karo), phir dobara poochho. Do not claim " +
            "any usage numbers."
}
