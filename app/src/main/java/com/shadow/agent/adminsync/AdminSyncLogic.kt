package com.shadow.agent.adminsync

import com.shadow.agent.diagnostics.CrashRingLogic
import com.shadow.agent.update.SigningKeyInfo
import com.shadow.agent.update.UpdateLogic
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * AdminSync pure logic (v1.5.19): signed-payload verification
 * decisions, ETag conditional-cache rules, and tolerant parsing
 * of the shadow-platform public sync payloads (catalog,
 * remote-config, announcements, safety-rules, flags, latest
 * release). No Android APIs — JVM unit-tested. Network + cache
 * files live in [AdminSyncManager].
 *
 * Trust rule: a payload is applied ONLY after its Ed25519
 * signature verifies against an ACTIVE/ROTATING key from a
 * ROOT-signed /public/keys list (root kid + fingerprint pinned in
 * [UpdateLogic]; kid must match X-Shadow-Key-Id, timestamp fresh).
 * Unsigned, unknown-kid, REVOKED-key or bad-signature payloads are
 * never trusted. Cached payloads are re-verified and expire; a
 * revoked key can never be resurrected from cache.
 */

data class RemoteConfigState(
    val defaultModel: String = "",
    val duplexBeta: Boolean = false,
    val wakeWordEnabled: Boolean = false,
    val studyModeEnabled: Boolean = false,
    val hudEnabled: Boolean = false,
    val screenControlEnabled: Boolean = false,
    val maintenanceBanner: String = "",
    val minSupportedVersionCode: Int? = null,
    val forceUpdateBelowVersionCode: Int? = null,
    /** versionRulesJson.perVersion[vc] boolean overrides. */
    val perVersionOverrides: Map<Int, Map<String, Boolean>> =
        emptyMap()
) {
    /** Per-version override wins over the global flag value. */
    fun flag(name: String, versionCode: Int, global: Boolean): Boolean =
        perVersionOverrides[versionCode]?.get(name) ?: global

    fun duplexBetaFor(versionCode: Int): Boolean =
        flag("duplexBeta", versionCode, duplexBeta)

    fun wakeWordFor(versionCode: Int): Boolean =
        flag("wakeWordEnabled", versionCode, wakeWordEnabled)

    fun studyModeFor(versionCode: Int): Boolean =
        flag("studyModeEnabled", versionCode, studyModeEnabled)

    fun hudFor(versionCode: Int): Boolean =
        flag("hudEnabled", versionCode, hudEnabled)

    fun screenControlFor(versionCode: Int): Boolean =
        flag("screenControlEnabled", versionCode, screenControlEnabled)
}

data class CatalogModel(
    val slug: String,
    val name: String,
    val type: String,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val minRamGb: Double,
    val isFeatured: Boolean
)

data class AnnouncementItem(
    val id: String,
    val title: String,
    val body: String,
    val severity: String
)

data class SafetyRuleRemote(
    val name: String,
    val category: String,
    val riskLevel: String,
    val matchType: String,
    val pattern: String,
    val priority: Int
)

data class FeatureFlagRemote(
    val key: String,
    val isEnabled: Boolean,
    val minVersionCode: Int?,
    val rolloutPercentage: Int
)

/** Dismissible broadcast banner shown by Home (state only here). */
data class BroadcastBanner(
    val id: String,
    val title: String,
    val body: String,
    val severity: String,
    val dismissible: Boolean = true
)

enum class SignatureVerdict {
    OK, MISSING_HEADERS, UNKNOWN_KID, BAD_SIGNATURE, STALE_TIMESTAMP,
    REVOKED_KEY, UNTRUSTED_KEY_LIST
}

object AdminSyncLogic {

    const val BASE_URL = "https://shadowx-api-bice.vercel.app"
    const val KEYS_PATH = "/api/v1/public/keys"
    const val CATALOG_PATH = "/api/v1/public/catalog"
    const val REMOTE_CONFIG_PATH = "/api/v1/public/remote-config"
    const val ANNOUNCEMENTS_PATH = "/api/v1/public/announcements"
    const val SAFETY_RULES_PATH = "/api/v1/public/safety-rules"
    const val FLAGS_PATH = "/api/v1/public/flags"
    const val LATEST_RELEASE_PATH =
        "/api/v1/public/releases/latest?channel=STABLE"
    const val HEARTBEAT_PATH = "/api/v1/public/heartbeat"
    const val CRASHES_PATH = "/api/v1/public/crashes"

    /** Fresh network payloads: signed timestamp must be within this
     *  window (replay of a pre-kill-switch payload dies in an hour;
     *  CDN s-maxage+SWR keeps legit timestamps minutes old). */
    const val MAX_TIMESTAMP_SKEW_SECONDS = 3600L

    /** Cached payloads are re-verified on every apply and dropped
     *  after this age — never applied unverified forever. */
    const val MAX_CACHE_AGE_SECONDS = 7L * 24 * 3600

    /** Cached root-signed key list expiry: bounds how long a key
     *  revoked while offline can stay trusted from cache. */
    const val MAX_KEYS_CACHE_AGE_SECONDS = 24L * 3600

    const val MAX_SAFETY_RULES = 200
    const val MAX_PATTERN_CHARS = 200
    const val MAX_ANNOUNCEMENTS = 20
    const val MAX_CATALOG_MODELS = 200

    private val json = Json { ignoreUnknownKeys = true }

    // ---- Signature + ETag decisions -------------------------------

    /**
     * Verifies one signed payload exactly as the server signs it:
     * Ed25519 over "<timestamp>.<body>" with the key named by
     * X-Shadow-Key-Id. Missing headers are a failure here (unlike
     * the legacy updater path) — AdminSync never trusts unsigned.
     */
    fun verifySigned(
        body: String,
        kid: String?,
        timestamp: String?,
        signatureBase64: String?,
        keys: List<SigningKeyInfo>,
        nowSeconds: Long,
        maxSkewSeconds: Long = MAX_TIMESTAMP_SKEW_SECONDS
    ): SignatureVerdict {
        if (kid.isNullOrBlank() || timestamp.isNullOrBlank() ||
            signatureBase64.isNullOrBlank()
        ) {
            return SignatureVerdict.MISSING_HEADERS
        }
        val ts = timestamp.toLongOrNull()
            ?: return SignatureVerdict.MISSING_HEADERS
        if (kotlin.math.abs(nowSeconds - ts) > maxSkewSeconds) {
            return SignatureVerdict.STALE_TIMESTAMP
        }
        val key = keys.firstOrNull { it.kid == kid }
            ?: return SignatureVerdict.UNKNOWN_KID
        // Status is honored: REVOKED (or unknown-status) keys never
        // verify anything, even with a mathematically valid signature.
        if (key.status != "ACTIVE" && key.status != "ROTATING") {
            return SignatureVerdict.REVOKED_KEY
        }
        val publicKey = runCatching {
            Base64.getDecoder().decode(key.publicKeyBase64)
        }.getOrNull() ?: return SignatureVerdict.BAD_SIGNATURE
        val signature = runCatching {
            Base64.getDecoder().decode(signatureBase64)
        }.getOrNull() ?: return SignatureVerdict.BAD_SIGNATURE
        val ok = Ed25519Verifier.verify(
            publicKey,
            "$timestamp.$body".toByteArray(Charsets.UTF_8),
            signature
        )
        return if (ok) {
            SignatureVerdict.OK
        } else {
            SignatureVerdict.BAD_SIGNATURE
        }
    }

    /**
     * Trust anchor for the key list itself: /public/keys must be
     * signed by the PINNED ROOT key (kid + fingerprint baked into
     * the app), fresh within [maxSkewSeconds], and the list must
     * contain that exact root as ACTIVE/ROTATING. Returns only the
     * ACTIVE/ROTATING keys from the list (REVOKED entries are how
     * revocation is learned — they are dropped, never trusted), or
     * null when the list is unsigned/stale/not root-signed. Pin
     * parameters exist for unit tests; production uses the defaults.
     */
    fun trustedKeysFromSignedList(
        body: String,
        kid: String?,
        timestamp: String?,
        signatureBase64: String?,
        nowSeconds: Long,
        maxSkewSeconds: Long = MAX_TIMESTAMP_SKEW_SECONDS,
        pinnedKid: String = UpdateLogic.PINNED_ROOT_KID,
        pinnedPublicKeyBase64: String =
            UpdateLogic.PINNED_ROOT_PUBLIC_KEY_BASE64
    ): List<SigningKeyInfo>? {
        if (kid != pinnedKid) return null
        val root = SigningKeyInfo(
            kid = pinnedKid,
            publicKeyBase64 = pinnedPublicKeyBase64,
            status = "ACTIVE"
        )
        val verdict = verifySigned(
            body, kid, timestamp, signatureBase64,
            listOf(root), nowSeconds, maxSkewSeconds
        )
        if (verdict != SignatureVerdict.OK) return null
        val listed = UpdateLogic.parseKeys(body)
        val listedRoot = listed.firstOrNull { it.kid == pinnedKid }
            ?: return null
        if (listedRoot.publicKeyBase64 != pinnedPublicKeyBase64 ||
            (listedRoot.status != "ACTIVE" &&
                listedRoot.status != "ROTATING")
        ) {
            return null
        }
        return listed.filter {
            it.status == "ACTIVE" || it.status == "ROTATING"
        }
    }

    /** Cached payload verdict: signature re-verified, key status
     *  honored, age capped at [MAX_CACHE_AGE_SECONDS]. */
    fun verifyCached(
        body: String,
        kid: String?,
        timestamp: String?,
        signatureBase64: String?,
        keys: List<SigningKeyInfo>,
        nowSeconds: Long
    ): SignatureVerdict = verifySigned(
        body, kid, timestamp, signatureBase64, keys, nowSeconds,
        maxSkewSeconds = MAX_CACHE_AGE_SECONDS
    )

    /** Send If-None-Match only with a real cached tag. */
    fun conditionalHeader(cachedEtag: String?): String? =
        cachedEtag?.trim()?.takeIf { it.isNotEmpty() }

    fun isNotModified(httpCode: Int): Boolean = httpCode == 304

    /** Normalizes an ETag header value for storage/compare. */
    fun normalizeEtag(raw: String?): String? =
        raw?.trim()?.removePrefix("W/")?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun etagMatches(cachedEtag: String?, responseEtag: String?): Boolean {
        val cached = normalizeEtag(cachedEtag) ?: return false
        val response = normalizeEtag(responseEtag) ?: return false
        return cached == response
    }

    // ---- Payload parsing (tolerant, capped) ------------------------

    private fun root(body: String): JsonObject? = runCatching {
        json.parseToJsonElement(body).jsonObject
    }.getOrNull()

    private fun JsonObject.str(name: String): String =
        this[name]?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun JsonObject.bool(name: String): Boolean =
        this[name]?.jsonPrimitive?.booleanOrNull ?: false

    private fun JsonObject.intOrNull(name: String): Int? =
        this[name]?.jsonPrimitive?.intOrNull
            ?: this[name]?.jsonPrimitive?.contentOrNull?.toIntOrNull()

    fun parseRemoteConfig(body: String): RemoteConfigState? {
        val config = root(body)?.get("remoteConfig")
            ?.let { it as? JsonObject } ?: return null
        val rules = config["versionRulesJson"]
            ?.let { it as? JsonObject }
        val perVersion = mutableMapOf<Int, Map<String, Boolean>>()
        (rules?.get("perVersion") as? JsonObject)
            ?.forEach { (vcKey, value) ->
                val vc = vcKey.toIntOrNull() ?: return@forEach
                val overrides = (value as? JsonObject)
                    ?.entries?.mapNotNull { (name, flagValue) ->
                        flagValue.jsonPrimitive.booleanOrNull
                            ?.let { name to it }
                    }?.toMap().orEmpty()
                if (overrides.isNotEmpty()) perVersion[vc] = overrides
            }
        return RemoteConfigState(
            defaultModel = config.str("defaultModel").take(200),
            duplexBeta = config.bool("duplexBeta"),
            wakeWordEnabled = config.bool("wakeWordEnabled"),
            studyModeEnabled = config.bool("studyModeEnabled"),
            hudEnabled = config.bool("hudEnabled"),
            screenControlEnabled =
                config.bool("screenControlEnabled"),
            // safetyEnabled is intentionally NOT parsed: remote
            // config can never disable the Zero-Harm SafetyGate.
            maintenanceBanner =
                config.str("maintenanceBanner").take(500),
            minSupportedVersionCode =
                rules?.intOrNull("minSupportedVersionCode"),
            forceUpdateBelowVersionCode =
                rules?.intOrNull("forceUpdateBelowVersionCode"),
            perVersionOverrides = perVersion
        )
    }

    fun parseCatalog(body: String): List<CatalogModel> {
        val models = root(body)?.get("models")?.jsonArray
            ?: return emptyList()
        return models.take(MAX_CATALOG_MODELS).mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val slug = obj.str("slug")
            val name = obj.str("name")
            if (slug.isBlank() || name.isBlank()) {
                return@mapNotNull null
            }
            CatalogModel(
                slug = slug,
                name = name,
                type = obj.str("type"),
                downloadUrl = obj.str("downloadUrl"),
                sha256 = obj.str("sha256"),
                sizeBytes = obj["sizeBytes"]?.jsonPrimitive
                    ?.longOrNull
                    ?: obj.str("sizeBytes").toLongOrNull() ?: 0L,
                minRamGb = obj["minRamGb"]?.jsonPrimitive
                    ?.doubleOrNull ?: 0.0,
                isFeatured = obj.bool("isFeatured")
            )
        }
    }

    fun parseAnnouncements(body: String): List<AnnouncementItem> {
        val items = root(body)?.get("announcements")?.jsonArray
            ?: return emptyList()
        return items.take(MAX_ANNOUNCEMENTS).mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id")
            val title = obj.str("title")
            if (id.isBlank() || title.isBlank()) {
                return@mapNotNull null
            }
            AnnouncementItem(
                id = id,
                title = title.take(200),
                body = obj.str("bodyMd").take(1000),
                severity = obj.str("severity")
                    .ifBlank { "INFO" }
            )
        }
    }

    fun parseSafetyRules(body: String): List<SafetyRuleRemote> {
        val rules = root(body)?.get("rules")?.jsonArray
            ?: return emptyList()
        return rules.take(MAX_SAFETY_RULES).mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val pattern = obj.str("pattern").trim()
            if (pattern.isEmpty() ||
                pattern.length > MAX_PATTERN_CHARS
            ) {
                return@mapNotNull null
            }
            SafetyRuleRemote(
                name = obj.str("name").take(120),
                category = obj.str("category"),
                riskLevel = obj.str("riskLevel")
                    .ifBlank { "CONFIRM_REQUIRED" },
                matchType = obj.str("matchType")
                    .ifBlank { "KEYWORD" },
                pattern = pattern,
                priority = obj.intOrNull("priority") ?: 0
            )
        }.sortedByDescending { it.priority }
    }

    fun parseSafetyRulesVersion(body: String): Int =
        root(body)?.intOrNull("version") ?: 0

    fun parseFlags(body: String): List<FeatureFlagRemote> {
        val flags = root(body)?.get("flags")?.jsonArray
            ?: return emptyList()
        return flags.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val key = obj.str("key")
            if (key.isBlank()) return@mapNotNull null
            FeatureFlagRemote(
                key = key,
                isEnabled = obj.bool("isEnabled"),
                minVersionCode = obj.intOrNull("minVersionCode"),
                rolloutPercentage =
                    (obj.intOrNull("rolloutPercentage") ?: 100)
                        .coerceIn(0, 100)
            )
        }
    }

    /**
     * Flag gate: enabled + version floor + deterministic rollout
     * bucket (0-99, derived locally, never sent anywhere).
     */
    fun flagEnabledFor(
        flag: FeatureFlagRemote,
        versionCode: Int,
        bucket: Int
    ): Boolean {
        if (!flag.isEnabled) return false
        if (flag.minVersionCode != null &&
            versionCode < flag.minVersionCode
        ) {
            return false
        }
        return bucket.coerceIn(0, 99) < flag.rolloutPercentage
    }

    // ---- Update / banner decisions ----------------------------------

    /** Force-update when below min-supported or the force floor. */
    fun forceUpdateRequired(
        config: RemoteConfigState,
        versionCode: Int
    ): Boolean {
        val minSupported = config.minSupportedVersionCode
        if (minSupported != null && versionCode < minSupported) {
            return true
        }
        val forceBelow = config.forceUpdateBelowVersionCode
        return forceBelow != null && versionCode < forceBelow
    }

    /**
     * Server rolled back: latest published is older than this
     * install. Android cannot downgrade, so this only surfaces a
     * notice — the updater must not attempt an install.
     */
    fun rollbackDetected(
        latestVersionCode: Int?,
        currentVersionCode: Int
    ): Boolean =
        latestVersionCode != null &&
            latestVersionCode < currentVersionCode

    /**
     * Banner priority: maintenance (not dismissible while active)
     * > first undismissed announcement > maintenanceBanner text.
     */
    fun pickBanner(
        announcements: List<AnnouncementItem>,
        dismissedIds: Set<String>,
        maintenanceMode: Boolean,
        maintenanceBanner: String
    ): BroadcastBanner? {
        if (maintenanceMode) {
            return BroadcastBanner(
                id = "maintenance",
                title = "Maintenance",
                body = maintenanceBanner.ifBlank {
                    "Nova services are under maintenance. " +
                        "On-device features still work."
                },
                severity = "WARNING",
                dismissible = false
            )
        }
        announcements.firstOrNull { it.id !in dismissedIds }
            ?.let { announcement ->
                return BroadcastBanner(
                    id = announcement.id,
                    title = announcement.title,
                    body = announcement.body,
                    severity = announcement.severity,
                    dismissible = true
                )
            }
        if (maintenanceBanner.isNotBlank() &&
            "maintenance-banner" !in dismissedIds
        ) {
            return BroadcastBanner(
                id = "maintenance-banner",
                title = "Notice",
                body = maintenanceBanner,
                severity = "INFO",
                dismissible = true
            )
        }
        return null
    }

    // ---- Anonymous telemetry payloads (opt-in only) ------------------
    // Strict server schemas: exactly these fields, no PII, no
    // device identifiers. installHash is SHA-256 of a random
    // install id generated only after opt-in.

    fun heartbeatPayload(
        installHash: String,
        appVersionCode: Int,
        androidApi: Int,
        abi: String
    ): String = buildJsonObject {
        put("installHash", installHash)
        put("appVersionCode", appVersionCode)
        put("androidApi", androidApi)
        put("abi", abi.take(64))
    }.toString()

    /** Sanitized one-crash summary (<=500 chars, secrets stripped). */
    fun crashSummary(rawEntry: String): String =
        CrashRingLogic.sanitize(rawEntry)
            .lines()
            .filter { it.isNotBlank() }
            .take(6)
            .joinToString(" | ")
            .replace(Regex("""\s+"""), " ")
            .take(500)
            .trim()

    fun crashPayload(
        summary: String,
        appVersionCode: Int,
        androidApi: Int,
        abi: String
    ): String = buildJsonObject {
        put("appVersionCode", appVersionCode)
        put("androidApi", androidApi)
        put("abi", abi.take(64))
        put("summary", summary.take(2000))
    }.toString()

    /** Stable local dedupe key for "already reported this crash". */
    fun crashLocalKey(summary: String): String =
        UpdateLogic.sha256Hex(summary.toByteArray(Charsets.UTF_8))
}
