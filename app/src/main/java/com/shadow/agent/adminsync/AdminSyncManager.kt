package com.shadow.agent.adminsync

import android.content.Context
import android.os.Build
import com.shadow.agent.BuildConfig
import com.shadow.agent.core.PreferencesStore
import com.shadow.agent.diagnostics.CrashRing
import com.shadow.agent.diagnostics.CrashRingLogic
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.update.SigningKeyInfo
import com.shadow.agent.update.UpdateLogic
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Immutable AdminSync snapshot the UI renders. */
data class AdminSyncState(
    val config: RemoteConfigState = RemoteConfigState(),
    val catalog: List<CatalogModel> = emptyList(),
    val announcements: List<AnnouncementItem> = emptyList(),
    val banner: BroadcastBanner? = null,
    /** Effective feature flags for this versionCode + bucket. */
    val flags: Map<String, Boolean> = emptyMap(),
    val maintenanceMode: Boolean = false,
    val forceUpdateRequired: Boolean = false,
    /** Server latest is older than this install (rollback). */
    val rollbackNotice: Boolean = false,
    val safetyRulesVersion: Int = 0,
    val safetyRuleCount: Int = 0,
    val lastSyncAtMs: Long = 0L,
    val syncing: Boolean = false,
    val lastError: String? = null
) {
    fun flag(key: String): Boolean = flags[key] ?: false
}

/**
 * AdminSync (v1.5.19): fetches catalog + remote-config +
 * announcements + safety-rules + flags + latest-release from
 * shadow-platform, ETag-conditional, and applies ONLY payloads
 * whose Ed25519 signature verifies locally (X-Shadow-Signature /
 * X-Shadow-Key-Id / X-Shadow-Timestamp against /public/keys) —
 * on every API level via [Ed25519Verifier]. Unverified or failed
 * payloads leave the last verified cache in force.
 *
 * Applies: feature flags (version floor + rollout bucket),
 * default model (only known Live models), maintenance banner,
 * dismissible broadcast banner, SafetyGate remote rules
 * (escalate-only), force-update / min-supported and rollback
 * detection via the existing updater callback. Opt-in anonymous
 * telemetry heartbeat + crash POST (strict no-PII payloads) run
 * only when the user enabled telemetry in preferences.
 *
 * Sync on launch (throttled) + manual [syncNow]. No WorkManager
 * dependency: launch/manual only, per scope.
 */
class AdminSyncManager(
    context: Context,
    private val scope: CoroutineScope,
    private val preferencesStore: PreferencesStore,
    /** Force-update/min-supported hit: run existing updater. */
    private val onForceUpdate: () -> Unit = {}
) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(
        PREFS_NAME, Context.MODE_PRIVATE
    )
    private val cacheDir = File(appContext.filesDir, "adminsync")
        .apply { mkdirs() }
    private val syncMutex = Mutex()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(
        AdminSyncState(
            lastSyncAtMs = prefs.getLong(KEY_LAST_SYNC, 0L)
        )
    )
    val state: StateFlow<AdminSyncState> = _state.asStateFlow()

    private val versionCode: Int = BuildConfig.VERSION_CODE

    init {
        // Warm state from last verified cache (re-verified on load).
        scope.launch(Dispatchers.IO) {
            runCatching { loadCachedAndApply() }
        }
    }

    /** Launch sync: throttled, silent offline. */
    fun syncOnLaunch() {
        val last = prefs.getLong(KEY_LAST_SYNC, 0L)
        if (last > 0L &&
            System.currentTimeMillis() - last < LAUNCH_THROTTLE_MS
        ) {
            return
        }
        scope.launch(Dispatchers.IO) { sync() }
    }

    /** Manual sync (Settings button): always runs. */
    fun syncNow() {
        scope.launch(Dispatchers.IO) { sync() }
    }

    /** Dismisses the current broadcast banner (persisted). */
    fun dismissBanner() {
        val banner = _state.value.banner ?: return
        if (!banner.dismissible) return
        val dismissed = dismissedIds() + banner.id
        prefs.edit().putStringSet(KEY_DISMISSED, dismissed).apply()
        _state.update { current ->
            current.copy(
                banner = AdminSyncLogic.pickBanner(
                    current.announcements, dismissed,
                    current.maintenanceMode,
                    current.config.maintenanceBanner
                )
            )
        }
    }

    // ---- Sync core ---------------------------------------------------

    private suspend fun sync() {
        if (!syncMutex.tryLock()) return
        try {
            _state.update { it.copy(syncing = true) }
            val keys = fetchKeys()
            val errors = mutableListOf<String>()
            val bodies = mutableMapOf<String, String>()
            for ((name, path) in ENDPOINTS) {
                val body = fetchVerified(name, path, keys)
                if (body != null) {
                    bodies[name] = body
                } else if (cachedBody(name) == null) {
                    errors += name
                } else {
                    bodies[name] = cachedBody(name)!!
                }
            }
            applyBodies(bodies)
            val now = System.currentTimeMillis()
            prefs.edit().putLong(KEY_LAST_SYNC, now).apply()
            _state.update {
                it.copy(
                    syncing = false,
                    lastSyncAtMs = now,
                    lastError = if (errors.isEmpty()) {
                        null
                    } else {
                        "Sync incomplete: " +
                            errors.joinToString(", ")
                    }
                )
            }
            maybeSendTelemetry()
        } catch (error: Exception) {
            _state.update {
                it.copy(
                    syncing = false,
                    lastError = "Sync failed: " +
                        (error.message ?: "network error")
                )
            }
        } finally {
            syncMutex.unlock()
        }
    }

    private fun endpoints(): List<Pair<String, String>> = listOf(
        "catalog" to AdminSyncLogic.CATALOG_PATH,
        "remote-config" to AdminSyncLogic.REMOTE_CONFIG_PATH,
        "announcements" to
            AdminSyncLogic.ANNOUNCEMENTS_PATH +
            "?versionCode=$versionCode",
        "safety-rules" to AdminSyncLogic.SAFETY_RULES_PATH,
        "flags" to AdminSyncLogic.FLAGS_PATH,
        "latest-release" to AdminSyncLogic.LATEST_RELEASE_PATH
    )

    private val ENDPOINTS get() = endpoints()

    /** Keys from network, falling back to the cached key set. */
    private fun fetchKeys(): List<SigningKeyInfo> {
        val fresh = runCatching {
            val request = Request.Builder()
                .url(AdminSyncLogic.BASE_URL + AdminSyncLogic.KEYS_PATH)
                .header("Accept", "application/json")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.body?.string()
            }
        }.getOrNull()
        if (!fresh.isNullOrBlank()) {
            val parsed = UpdateLogic.parseKeys(fresh)
            if (parsed.isNotEmpty()) {
                runCatching {
                    File(cacheDir, "keys.body").writeText(fresh)
                }
                return parsed
            }
        }
        val cached = runCatching {
            File(cacheDir, "keys.body").takeIf { it.exists() }
                ?.readText()
        }.getOrNull()
        return cached?.let { UpdateLogic.parseKeys(it) }
            ?: emptyList()
    }

    /**
     * Conditional GET for one payload. Returns the verified body
     * (fresh 200 after signature check, or cached body on 304).
     * Null = fetch/verify failed; caller falls back to cache.
     */
    private fun fetchVerified(
        name: String,
        path: String,
        keys: List<SigningKeyInfo>
    ): String? = runCatching {
        val cachedEtag = cachedMeta(name)?.etag
        val builder = Request.Builder()
            .url(AdminSyncLogic.BASE_URL + path)
            .header("Accept", "application/json")
            .header(
                "User-Agent",
                "Nova/${BuildConfig.VERSION_NAME} " +
                    "(vc$versionCode)"
            )
        AdminSyncLogic.conditionalHeader(cachedEtag)?.let {
            builder.header("If-None-Match", it)
        }
        httpClient.newCall(builder.build()).execute()
            .use { response ->
                when {
                    AdminSyncLogic.isNotModified(response.code) ->
                        cachedBody(name)
                    !response.isSuccessful -> null
                    else -> {
                        val body = response.body?.string()
                            ?: return@use null
                        val verdict = AdminSyncLogic.verifySigned(
                            body = body,
                            kid = response.header("X-Shadow-Key-Id"),
                            timestamp =
                                response.header("X-Shadow-Timestamp"),
                            signatureBase64 =
                                response.header("X-Shadow-Signature"),
                            keys = keys,
                            nowSeconds =
                                System.currentTimeMillis() / 1000
                        )
                        if (verdict != SignatureVerdict.OK) {
                            // Never trust unverified payloads.
                            return@use null
                        }
                        storeCache(
                            name, body,
                            etag = AdminSyncLogic.normalizeEtag(
                                response.header("ETag")
                            ),
                            kid = response.header("X-Shadow-Key-Id"),
                            timestamp =
                                response.header("X-Shadow-Timestamp"),
                            signature =
                                response.header("X-Shadow-Signature")
                        )
                        body
                    }
                }
            }
    }.getOrNull()

    // ---- Cache (verified bodies + signature sidecar) -----------------

    private data class CacheMeta(
        val etag: String?,
        val kid: String?,
        val timestamp: String?,
        val signature: String?
    )

    private fun storeCache(
        name: String,
        body: String,
        etag: String?,
        kid: String?,
        timestamp: String?,
        signature: String?
    ) {
        runCatching {
            File(cacheDir, "$name.body").writeText(body)
            File(cacheDir, "$name.meta").writeText(
                listOf(etag, kid, timestamp, signature)
                    .joinToString("\n") { it.orEmpty() }
            )
        }
    }

    private fun cachedBody(name: String): String? = runCatching {
        File(cacheDir, "$name.body").takeIf { it.exists() }
            ?.readText()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun cachedMeta(name: String): CacheMeta? = runCatching {
        val lines = File(cacheDir, "$name.meta")
            .takeIf { it.exists() }?.readText()?.lines()
            ?: return null
        CacheMeta(
            etag = lines.getOrNull(0)?.ifBlank { null },
            kid = lines.getOrNull(1)?.ifBlank { null },
            timestamp = lines.getOrNull(2)?.ifBlank { null },
            signature = lines.getOrNull(3)?.ifBlank { null }
        )
    }.getOrNull()

    /**
     * Loads cached payloads at startup, re-verifying each
     * signature against cached keys before applying. A tampered
     * or stale cache is dropped, never applied.
     */
    private fun loadCachedAndApply() {
        val keys = runCatching {
            File(cacheDir, "keys.body").takeIf { it.exists() }
                ?.readText()?.let { UpdateLogic.parseKeys(it) }
        }.getOrNull().orEmpty()
        if (keys.isEmpty()) return
        val bodies = mutableMapOf<String, String>()
        for ((name, _) in ENDPOINTS) {
            val body = cachedBody(name) ?: continue
            val meta = cachedMeta(name) ?: continue
            val verdict = AdminSyncLogic.verifySigned(
                body, meta.kid, meta.timestamp, meta.signature,
                keys, System.currentTimeMillis() / 1000
            )
            if (verdict == SignatureVerdict.OK) {
                bodies[name] = body
            }
        }
        if (bodies.isNotEmpty()) applyBodies(bodies)
    }

    // ---- Apply --------------------------------------------------------

    private fun applyBodies(bodies: Map<String, String>) {
        val config = bodies["remote-config"]
            ?.let { AdminSyncLogic.parseRemoteConfig(it) }
            ?: _state.value.config
        val catalog = bodies["catalog"]
            ?.let { AdminSyncLogic.parseCatalog(it) }
            ?: _state.value.catalog
        val announcements = bodies["announcements"]
            ?.let { AdminSyncLogic.parseAnnouncements(it) }
            ?: _state.value.announcements
        val flagList = bodies["flags"]
            ?.let { AdminSyncLogic.parseFlags(it) }
            ?: emptyList()
        val bucket = rolloutBucket()
        val effectiveFlags = flagList.associate { flag ->
            flag.key to AdminSyncLogic.flagEnabledFor(
                flag, versionCode, bucket
            )
        }
        val maintenanceMode =
            effectiveFlags["maintenance_mode"] ?: false

        bodies["safety-rules"]?.let { body ->
            val rules = AdminSyncLogic.parseSafetyRules(body)
            SafetyGate.applyRemoteRules(
                rules.map { rule ->
                    SafetyGate.Companion.RemoteSafetyRule(
                        name = rule.name,
                        riskLevel = rule.riskLevel,
                        matchType = rule.matchType,
                        pattern = rule.pattern,
                        priority = rule.priority
                    )
                }
            )
        }
        val safetyVersion = bodies["safety-rules"]
            ?.let { AdminSyncLogic.parseSafetyRulesVersion(it) }
            ?: _state.value.safetyRulesVersion

        val latestRelease = bodies["latest-release"]
            ?.let { UpdateLogic.parseRelease(it) }
        val rollback = AdminSyncLogic.rollbackDetected(
            latestRelease?.versionCode, versionCode
        )
        val forceUpdate = AdminSyncLogic.forceUpdateRequired(
            config, versionCode
        ) || (latestRelease?.forceUpdate == true &&
            UpdateLogic.isNewer(
                BuildConfig.VERSION_NAME, versionCode, latestRelease
            ))

        _state.update { current ->
            current.copy(
                config = config,
                catalog = catalog,
                announcements = announcements,
                banner = AdminSyncLogic.pickBanner(
                    announcements, dismissedIds(),
                    maintenanceMode, config.maintenanceBanner
                ),
                flags = if (flagList.isEmpty()) {
                    current.flags
                } else {
                    effectiveFlags
                },
                maintenanceMode = maintenanceMode,
                forceUpdateRequired = forceUpdate,
                rollbackNotice = rollback,
                safetyRulesVersion = safetyVersion,
                safetyRuleCount = SafetyGate.remoteRuleCount
            )
        }

        // Default model: only known Live models, never a surprise
        // switch to an unlisted/paid model id from the wire.
        val defaultModel = config.defaultModel
        if (defaultModel.isNotBlank() &&
            defaultModel in LiveProtocol.MODEL_OPTIONS
        ) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val prefsNow =
                        preferencesStore.preferences.first()
                    if (prefsNow.liveModel != defaultModel) {
                        preferencesStore.setLiveModel(defaultModel)
                    }
                }
            }
        }
        if (forceUpdate) {
            // Existing updater owns download/SHA/install; a
            // rollback (older latest) never triggers it.
            if (!rollback) onForceUpdate()
        }
    }

    private fun dismissedIds(): Set<String> =
        prefs.getStringSet(KEY_DISMISSED, emptySet())
            ?.toSet() ?: emptySet()

    /** Local rollout bucket 0-99; generated once, never sent. */
    private fun rolloutBucket(): Int {
        val existing = prefs.getInt(KEY_BUCKET, -1)
        if (existing in 0..99) return existing
        val bucket = (UUID.randomUUID().hashCode()
            .mod(100) + 100) % 100
        prefs.edit().putInt(KEY_BUCKET, bucket).apply()
        return bucket
    }

    // ---- Opt-in anonymous telemetry -----------------------------------

    private suspend fun maybeSendTelemetry() {
        val optedIn: Boolean = runCatching {
            preferencesStore.preferences.first().telemetryOptIn
        }.getOrDefault(false)
        if (!optedIn) return
        withContext(Dispatchers.IO) {
            runCatching { sendHeartbeatIfDue() }
            runCatching { sendUnsentCrashes() }
        }
    }

    private fun installHash(): String {
        var installId = prefs.getString(KEY_INSTALL_ID, null)
        if (installId.isNullOrBlank()) {
            installId = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_INSTALL_ID, installId)
                .apply()
        }
        return UpdateLogic.sha256Hex(
            installId.toByteArray(Charsets.UTF_8)
        )
    }

    private fun abi(): String =
        Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()

    private fun sendHeartbeatIfDue() {
        val last = prefs.getLong(KEY_LAST_HEARTBEAT, 0L)
        val now = System.currentTimeMillis()
        if (last > 0L && now - last < HEARTBEAT_THROTTLE_MS) return
        val payload = AdminSyncLogic.heartbeatPayload(
            installHash = installHash(),
            appVersionCode = versionCode,
            androidApi = Build.VERSION.SDK_INT,
            abi = abi()
        )
        if (postJson(AdminSyncLogic.HEARTBEAT_PATH, payload)) {
            prefs.edit().putLong(KEY_LAST_HEARTBEAT, now).apply()
        }
    }

    private fun sendUnsentCrashes() {
        val entries = CrashRingLogic.splitEntries(
            CrashRing.read(appContext)
        )
        if (entries.isEmpty()) return
        val sent = prefs.getStringSet(KEY_SENT_CRASHES, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        for (entry in entries) {
            val summary = AdminSyncLogic.crashSummary(entry)
            if (summary.isBlank()) continue
            val key = AdminSyncLogic.crashLocalKey(summary)
            if (key in sent) continue
            val payload = AdminSyncLogic.crashPayload(
                summary = summary,
                appVersionCode = versionCode,
                androidApi = Build.VERSION.SDK_INT,
                abi = abi()
            )
            if (postJson(AdminSyncLogic.CRASHES_PATH, payload)) {
                sent += key
            }
        }
        prefs.edit()
            .putStringSet(KEY_SENT_CRASHES, sent.toList().takeLast(50).toSet())
            .apply()
    }

    private fun postJson(path: String, payload: String): Boolean =
        runCatching {
            val request = Request.Builder()
                .url(AdminSyncLogic.BASE_URL + path)
                .post(
                    payload.toRequestBody(
                        "application/json".toMediaType()
                    )
                )
                .build()
            httpClient.newCall(request).execute().use { response ->
                response.isSuccessful
            }
        }.getOrDefault(false)

    private companion object {
        const val PREFS_NAME = "admin_sync"
        const val KEY_LAST_SYNC = "last_sync_at_ms"
        const val KEY_DISMISSED = "dismissed_banner_ids"
        const val KEY_BUCKET = "rollout_bucket"
        const val KEY_INSTALL_ID = "telemetry_install_id"
        const val KEY_LAST_HEARTBEAT = "last_heartbeat_at_ms"
        const val KEY_SENT_CRASHES = "sent_crash_keys"
        const val LAUNCH_THROTTLE_MS = 15L * 60 * 1000
        const val HEARTBEAT_THROTTLE_MS = 6L * 60 * 60 * 1000
    }
}
