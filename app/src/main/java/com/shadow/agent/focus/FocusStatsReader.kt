package com.shadow.agent.focus

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.provider.Settings
import java.time.ZoneId

/**
 * On-demand UsageStats read for Focus Insights (v1.5.7).
 *
 * Strictly opt-in: the user grants usage access from Settings ->
 * Focus Insights (ACTION_USAGE_ACCESS_SETTINGS); nothing here
 * runs in onboarding, in the background, or on a poll, and no
 * usage history is stored. Each read is one
 * queryUsageStats(INTERVAL_DAILY, localMidnight, now) call.
 */
object FocusStatsReader {

    /**
     * True when the user has granted PACKAGE_USAGE_STATS.
     * Verified via AppOpsManager only — checkSelfPermission
     * always returns PERMISSION_DENIED for this app-op and is
     * never used here.
     */
    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(
            Context.APP_OPS_SERVICE
        ) as? AppOpsManager ?: return false
        val mode = runCatching {
            when (FocusLogic.appOpsCheckFor(Build.VERSION.SDK_INT)) {
                FocusLogic.AppOpsCheck.UNSAFE_CHECK_OP_NO_THROW ->
                    if (Build.VERSION.SDK_INT >= 29) {
                        appOps.unsafeCheckOpNoThrow(
                            AppOpsManager.OPSTR_GET_USAGE_STATS,
                            Process.myUid(),
                            context.packageName
                        )
                    } else {
                        AppOpsManager.MODE_IGNORED
                    }
                FocusLogic.AppOpsCheck.CHECK_OP_NO_THROW ->
                    @Suppress("DEPRECATION")
                    appOps.checkOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(),
                        context.packageName
                    )
            }
        }.getOrDefault(AppOpsManager.MODE_IGNORED)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** Opens the system usage-access screen (user tap only). */
    fun openUsageAccessSettings(context: Context): Boolean =
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)

    /**
     * Today's top foreground apps since local midnight, or null
     * when usage access is not granted. Labels are resolved via
     * PackageManager; unknown packages fall back to the package
     * name. Nova itself is excluded from the ranking.
     */
    fun topAppsToday(
        context: Context,
        limit: Int = 5,
        nowMs: Long = System.currentTimeMillis()
    ): List<FocusLogic.AppUsage>? {
        if (!hasUsageAccess(context)) return null
        val usageStats = context.getSystemService(
            Context.USAGE_STATS_SERVICE
        ) as? UsageStatsManager ?: return emptyList()
        val midnight = FocusLogic.localMidnightMs(
            nowMs, ZoneId.systemDefault()
        )
        val stats = runCatching {
            usageStats.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY, midnight, nowMs
            )
        }.getOrNull().orEmpty()
        val pm = context.packageManager
        val entries = stats.mapNotNull { stat ->
            val pkg = stat.packageName ?: return@mapNotNull null
            val label = runCatching {
                pm.getApplicationLabel(
                    pm.getApplicationInfo(pkg, 0)
                ).toString()
            }.getOrDefault(pkg)
            FocusLogic.AppUsage(
                packageName = pkg,
                label = label,
                foregroundMs = stat.totalTimeInForeground
            )
        }
        return FocusLogic.aggregate(
            entries,
            excludePackage = context.packageName,
            limit = limit
        )
    }
}
