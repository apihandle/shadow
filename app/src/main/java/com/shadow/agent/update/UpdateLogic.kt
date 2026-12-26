package com.shadow.agent.update

import java.io.InputStream
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One release from the signed Shadow API (zero mock data). */
data class ReleaseInfo(
    val versionName: String,
    val versionCode: Int?,
    val channel: String,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val changelog: String,
    val rolloutPercentage: Int,
    val forceUpdate: Boolean
)

/** One Ed25519 public key from GET /api/v1/public/keys. */
data class SigningKeyInfo(
    val kid: String,
    /** Raw 32-byte Ed25519 public key, base64 (server format). */
    val publicKeyBase64: String,
    val status: String
)

/** Update lifecycle states (pure transitions, unit-tested). */
enum class UpdateState {
    IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING,
    VERIFYING, READY_TO_INSTALL, ERROR
}

enum class UpdateEvent {
    CHECK_REQUESTED, CHECK_UP_TO_DATE, CHECK_AVAILABLE, CHECK_FAILED,
    DOWNLOAD_REQUESTED, DOWNLOAD_DONE, VERIFY_OK, VERIFY_FAILED,
    DOWNLOAD_CANCELLED, DISMISSED, RESET
}

/** Pure reducer: next update state for an event. */
fun nextUpdateState(current: UpdateState, event: UpdateEvent): UpdateState =
    when (event) {
        UpdateEvent.CHECK_REQUESTED ->
            if (current == UpdateState.DOWNLOADING ||
                current == UpdateState.VERIFYING
            ) current else UpdateState.CHECKING
        UpdateEvent.CHECK_UP_TO_DATE ->
            if (current == UpdateState.CHECKING) {
                UpdateState.UP_TO_DATE
            } else current
        UpdateEvent.CHECK_AVAILABLE ->
            if (current == UpdateState.CHECKING) {
                UpdateState.AVAILABLE
            } else current
        UpdateEvent.CHECK_FAILED ->
            if (current == UpdateState.CHECKING) {
                UpdateState.ERROR
            } else current
        UpdateEvent.DOWNLOAD_REQUESTED ->
            if (current == UpdateState.AVAILABLE ||
                current == UpdateState.ERROR
            ) UpdateState.DOWNLOADING else current
        UpdateEvent.DOWNLOAD_DONE ->
            if (current == UpdateState.DOWNLOADING) {
                UpdateState.VERIFYING
            } else current
        UpdateEvent.VERIFY_OK ->
            if (current == UpdateState.VERIFYING) {
                UpdateState.READY_TO_INSTALL
            } else current
        UpdateEvent.VERIFY_FAILED ->
            if (current == UpdateState.VERIFYING ||
                current == UpdateState.DOWNLOADING
            ) UpdateState.ERROR else current
        UpdateEvent.DOWNLOAD_CANCELLED ->
            if (current == UpdateState.DOWNLOADING ||
                current == UpdateState.VERIFYING
            ) UpdateState.AVAILABLE else current
        UpdateEvent.DISMISSED, UpdateEvent.RESET -> UpdateState.IDLE
    }

object UpdateLogic {

    const val LATEST_URL =
        "https://shadowx-api-bice.vercel.app" +
            "/api/v1/public/releases/latest?channel=STABLE"
    const val KEYS_URL =
        "https://shadowx-api-bice.vercel.app/api/v1/public/keys"
    const val CHANNEL = "STABLE"
    const val AUTO_CHECK_THROTTLE_MS = 6L * 60 * 60 * 1000

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Parses the real API body:
     * {"release":{versionName,versionCode,channel,apkUrl,sha256,
     * sizeBytes(string),changelogMd,rolloutPercentage,isForceUpdate}}.
     * Tolerates version/releaseNotes/rolloutPercent/forceUpdate aliases.
     * Returns null when release is null/missing or fields are invalid.
     */
    fun parseRelease(body: String): ReleaseInfo? = runCatching {
        val root = json.parseToJsonElement(body).jsonObject
        val rel = (root["release"] as? JsonObject) ?: root
        fun str(vararg names: String): String? = names.firstNotNullOfOrNull {
            rel[it]?.jsonPrimitive?.contentOrNull
        }
        fun int(vararg names: String): Int? = names.firstNotNullOfOrNull {
            rel[it]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        }
        fun bool(vararg names: String): Boolean =
            names.any {
                rel[it]?.jsonPrimitive?.contentOrNull == "true"
            }
        val version = str("versionName", "version")
            ?.removePrefix("v")?.trim().orEmpty()
        val apkUrl = str("apkUrl", "downloadUrl").orEmpty()
        val sha = str("sha256", "sha").orEmpty().lowercase()
        if (version.isEmpty() || !apkUrl.startsWith("https://") ||
            !sha.matches(Regex("[a-f0-9]{64}"))
        ) return null
        ReleaseInfo(
            versionName = version,
            versionCode = int("versionCode"),
            channel = str("channel") ?: CHANNEL,
            apkUrl = apkUrl,
            sha256 = sha,
            sizeBytes = str("sizeBytes", "size")?.toLongOrNull() ?: 0L,
            changelog = str("changelogMd", "releaseNotes", "changelog")
                .orEmpty(),
            rolloutPercentage = int("rolloutPercentage", "rolloutPercent")
                ?: 100,
            forceUpdate = bool("isForceUpdate", "forceUpdate", "mandatory")
        )
    }.getOrNull()

    /** Parses {"keys":[{kid,publicKeyBase64,status,algorithm}]}. */
    fun parseKeys(body: String): List<SigningKeyInfo> = runCatching {
        val root = json.parseToJsonElement(body).jsonObject
        root["keys"]?.jsonArray.orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val kid = o["kid"]?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            val key = o["publicKeyBase64"]?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            SigningKeyInfo(
                kid = kid,
                publicKeyBase64 = key,
                status = o["status"]?.jsonPrimitive?.contentOrNull
                    ?: "ACTIVE"
            )
        }
    }.getOrDefault(emptyList())

    /** Semver compare, "v" prefix safe. Negative/0/positive. */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String): List<Int> = v.trim().removePrefix("v")
            .removePrefix("V").substringBefore('-').split('.')
            .map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val pa = parts(a)
        val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrElse(i) { 0 }) - (pb.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    /**
     * Newer when versionCode is higher (authoritative when present),
     * else when semver is higher. Equal versionCode + higher semver
     * still counts (re-release safety); lower versionCode never does.
     */
    fun isNewer(
        currentVersionName: String,
        currentVersionCode: Int,
        release: ReleaseInfo
    ): Boolean {
        val remoteCode = release.versionCode
        if (remoteCode != null) {
            if (remoteCode > currentVersionCode) return true
            if (remoteCode < currentVersionCode) return false
        }
        return compareVersions(release.versionName, currentVersionName) > 0
    }

    /** Auto-check at most once per 6 hours. */
    fun shouldAutoCheck(lastCheckedAtMs: Long, nowMs: Long): Boolean =
        lastCheckedAtMs <= 0L ||
            nowMs - lastCheckedAtMs >= AUTO_CHECK_THROTTLE_MS

    /** Banner hidden for a dismissed version unless forced/manual. */
    fun shouldShowBanner(
        release: ReleaseInfo?,
        dismissedVersion: String?,
        manualCheck: Boolean
    ): Boolean {
        if (release == null) return false
        if (release.forceUpdate || manualCheck) return true
        return dismissedVersion != release.versionName
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Case-insensitive SHA-256 match; blank expected never matches. */
    fun shaMatches(actualHex: String, expectedHex: String): Boolean =
        expectedHex.isNotBlank() &&
            actualHex.equals(expectedHex.trim(), ignoreCase = true)

    /**
     * Release notes for display: strip markdown headings, bullets,
     * bold/italic/code markers and links so the update sheet never
     * shows raw "## Shadow vX" / "-" symbols.
     */
    fun cleanReleaseNotes(markdown: String): String = markdown
        .lines()
        .map { raw ->
            var line = raw.trim()
            line = line.replace(Regex("^#{1,6}\\s*"), "")
            line = line.replace(Regex("^[-*+]\\s+"), "• ")
            line = line.replace(Regex("^\\d+[.)]\\s+"), "• ")
            line = line.replace(Regex("\\[(.+?)]\\([^)]*\\)"), "$1")
            line = line.replace("**", "").replace("__", "")
            line = line.replace("`", "")
            line = line.replace(Regex("(?<!\\w)\\*([^*]+)\\*(?!\\w)"), "$1")
            line.trim()
        }
        .filter { it.isNotBlank() }
        .joinToString("\n")

    fun formatMb(bytes: Long): String =
        if (bytes <= 0) "—" else "%.1f MB".format(bytes / 1_048_576.0)

    fun progressPercent(downloaded: Long, total: Long): Int =
        if (total <= 0) 0 else
            ((downloaded * 100) / total).toInt().coerceIn(0, 100)
}
