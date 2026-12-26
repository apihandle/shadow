package com.shadow.agent.accessibility

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/** A launchable app as the user would name it out loud. */
data class LaunchableApp(
    val label: String,
    val packageName: String,
    val activityName: String
)

/**
 * Resolves spoken app names to installed packages.
 *
 * Matching is fuzzy on purpose: voice transcripts arrive with English,
 * Hindi and Hinglish spellings ("setings", "kamera", "ghadi"), so names
 * are normalized, checked against a Hinglish alias table, and finally
 * compared with Levenshtein distance. Only launchable apps are queried,
 * through the manifest `<queries>` launcher intent, never a broad
 * package scan.
 */
class AppLauncherResolver(context: Context) {

    private val appContext: Context = context.applicationContext

    fun launchableApps(): List<LaunchableApp> {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val packageManager = appContext.packageManager
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(0L)
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(intent, 0)
        }
        return resolved.map { info ->
            LaunchableApp(
                label = info.loadLabel(packageManager).toString(),
                packageName = info.activityInfo.packageName,
                activityName = info.activityInfo.name
            )
        }.distinctBy { it.packageName }
    }

    /** Best matching app for a spoken name, or null when nothing is close. */
    fun resolve(spokenName: String): LaunchableApp? =
        matchApp(spokenName, launchableApps())

    /**
     * Ranked close matches. When several apps are equally close the
     * caller returns these candidate names instead of guessing.
     */
    fun candidates(spokenName: String): List<LaunchableApp> =
        rankedCandidates(spokenName, launchableApps())

    /** Launches [app] as a new task. Returns false when Android refuses. */
    fun launch(app: LaunchableApp): Boolean {
        val intent = appContext.packageManager
            .getLaunchIntentForPackage(app.packageName)
            ?: Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(app.packageName, app.activityName)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    companion object {

        /**
         * Pure matching core, separated from PackageManager so it can be
         * unit-tested against a sample installed-app list.
         */
        internal fun scoreApp(
            normalized: String,
            aliasTarget: String?,
            app: LaunchableApp
        ): Int {
            val label = normalize(app.label)
            val compactLabel = label.replace(" ", "")
            val compactQuery = normalized.replace(" ", "")
            return when {
                label == normalized || compactLabel == compactQuery -> 0
                aliasTarget != null && label == aliasTarget -> 0
                aliasTarget != null && label.contains(aliasTarget) -> 1
                label.startsWith(normalized) -> 1
                label.contains(normalized) ||
                    normalized.contains(label) -> 2
                else -> minOf(
                    levenshtein(normalized, label),
                    levenshtein(compactQuery, compactLabel)
                )
            }
        }

        internal fun matchApp(
            spokenName: String,
            apps: List<LaunchableApp>
        ): LaunchableApp? {
            val ranked = rankedCandidates(spokenName, apps)
            return ranked.firstOrNull()
        }

        /**
         * Close matches ranked by score. A unique exact/alias match
         * returns just that app; ties within the acceptance
         * threshold return every tied candidate (max 5) so the
         * model can ask/choose instead of failing.
         */
        internal fun rankedCandidates(
            spokenName: String,
            apps: List<LaunchableApp>
        ): List<LaunchableApp> {
            val normalized = normalize(spokenName)
            if (normalized.isBlank() || apps.isEmpty()) return emptyList()
            val aliasTarget = ALIASES[normalized]
            val threshold = maxOf(2, normalized.length / 3)
            val scored = apps
                .map { it to scoreApp(normalized, aliasTarget, it) }
                .filter { it.second <= threshold }
                .sortedWith(
                    compareBy({ it.second }, { it.first.label })
                )
            if (scored.isEmpty()) return emptyList()
            val bestScore = scored.first().second
            val tied = scored.filter { it.second == bestScore }
            return if (tied.size == 1) {
                listOf(tied.first().first)
            } else {
                tied.take(5).map { it.first }
            }
        }

        internal fun normalize(value: String): String =
        value.lowercase()
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        internal fun levenshtein(first: String, second: String): Int {
        if (first == second) return 0
        if (first.isEmpty()) return second.length
        if (second.isEmpty()) return first.length
        var previous = IntArray(second.length + 1) { it }
        var current = IntArray(second.length + 1)
        for (i in 1..first.length) {
            current[0] = i
            for (j in 1..second.length) {
                val cost = if (first[i - 1] == second[j - 1]) 0 else 1
                current[j] = minOf(
                    current[j - 1] + 1,
                    previous[j] + 1,
                    previous[j - 1] + cost
                )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[second.length]
    }

        // Hinglish and common mishearings mapped to the English label the
        // launcher usually shows.
        private val ALIASES = mapOf(
            "setings" to "settings",
            "setting" to "settings",
            "kamera" to "camera",
            "camra" to "camera",
            "hisab" to "calculator",
            "calc" to "calculator",
            "tasveer" to "photos",
            "gallery" to "photos",
            "ghadi" to "clock",
            "samay" to "clock",
            "phone" to "phone",
            "call" to "phone",
            "sms" to "messages",
            "message" to "messages",
            "browser" to "chrome",
            "play store" to "play store",
            "dukaan" to "play store",
            "naksha" to "maps",
            "map" to "maps",
            "gaana" to "music",
            "sangeet" to "music",
            "video" to "youtube",
            "whats app" to "whatsapp",
            "wa" to "whatsapp",
            "insta" to "instagram",
            "fb" to "facebook",
            "yt" to "youtube",
            "maps" to "maps",
            "google maps" to "maps",
            "mail" to "gmail",
            "email" to "gmail",
        )
    }
}
