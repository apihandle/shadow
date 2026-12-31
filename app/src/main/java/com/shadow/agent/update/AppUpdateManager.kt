package com.shadow.agent.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.shadow.agent.BuildConfig
import com.shadow.agent.core.PreferencesStore
import com.shadow.agent.adminsync.AdminSyncLogic
import com.shadow.agent.adminsync.SignatureVerdict
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** Immutable snapshot the update UI renders. */
data class UpdateUiState(
    val state: UpdateState = UpdateState.IDLE,
    val release: ReleaseInfo? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null,
    val signatureWarning: String? = null,
    val lastCheckedAtMs: Long = 0L,
    val dismissedVersion: String? = null,
    val manualCheck: Boolean = false,
    val needsInstallPermission: Boolean = false
) {
    val showBanner: Boolean
        get() = state == UpdateState.AVAILABLE &&
            UpdateLogic.shouldShowBanner(
                release, dismissedVersion, manualCheck
            )
}

/**
 * In-app auto-update against the live signed Shadow API.
 *
 * Check (6h-throttled auto + manual) -> Ed25519 signature verify ->
 * stream download with progress/cancel -> mandatory SHA-256 verify ->
 * FileProvider installer. Signature mismatch blocks the download;
 * SHA mismatch deletes the file. Zero mock data.
 */
class AppUpdateManager(
    private val appContext: Context,
    private val preferencesStore: PreferencesStore,
    private val scope: CoroutineScope
) {

    private val _uiState = MutableStateFlow(UpdateUiState())
    val uiState: StateFlow<UpdateUiState> = _uiState.asStateFlow()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true) // GitHub release 302 -> asset CDN
        .followSslRedirects(true)
        .build()

    private var downloadJob: Job? = null
    @Volatile private var downloadedFile: File? = null
    @Volatile private var installPending = false

    val currentVersionName: String = BuildConfig.VERSION_NAME
    val currentVersionCode: Int = BuildConfig.VERSION_CODE

    private fun transition(event: UpdateEvent) {
        _uiState.update {
            it.copy(state = nextUpdateState(it.state, event))
        }
    }

    /** Launch check: throttled 6h, non-blocking, silent when offline. */
    fun autoCheckOnLaunch() {
        scope.launch(Dispatchers.IO) {
            val prefs = preferencesStore.preferences.first()
            _uiState.update {
                it.copy(
                    lastCheckedAtMs = prefs.lastUpdateCheckAtMs,
                    dismissedVersion = prefs.dismissedUpdateVersion
                )
            }
            cleanupOldApks()
            if (UpdateLogic.shouldAutoCheck(
                    prefs.lastUpdateCheckAtMs,
                    System.currentTimeMillis()
                )
            ) {
                check(manual = false)
            }
        }
    }

    /** Manual 1-tap check from Settings; always surfaces status. */
    fun checkManually() {
        scope.launch(Dispatchers.IO) { check(manual = true) }
    }

    private suspend fun check(manual: Boolean) {
        if (_uiState.value.state == UpdateState.DOWNLOADING ||
            _uiState.value.state == UpdateState.VERIFYING ||
            _uiState.value.state == UpdateState.CHECKING
        ) return
        transition(UpdateEvent.CHECK_REQUESTED)
        _uiState.update {
            it.copy(manualCheck = manual, error = null,
                signatureWarning = null)
        }
        try {
            val request = Request.Builder()
                .url(
                    UpdateLogic.latestUrl(
                        rolloutBucket(), currentVersionCode
                    )
                )
                .header("Accept", "application/json")
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    failCheck(
                        manual,
                        "Update check failed (HTTP ${response.code})."
                    )
                    return
                }
                val now = System.currentTimeMillis()
                preferencesStore.setLastUpdateCheckAtMs(now)
                val prefs = preferencesStore.preferences.first()
                _uiState.update {
                    it.copy(
                        lastCheckedAtMs = now,
                        dismissedVersion = prefs.dismissedUpdateVersion
                    )
                }
                // Ed25519 verify FIRST, fail-closed: missing headers,
                // stale timestamp, revoked/unknown key, unreachable
                // or untrusted key list all block the update.
                val warning = verifySignature(
                    signatureB64 = response.header("X-Shadow-Signature"),
                    kid = response.header("X-Shadow-Key-Id"),
                    timestamp = response.header("X-Shadow-Timestamp"),
                    body = body
                )
                if (warning != null) {
                    _uiState.update {
                        it.copy(release = null,
                            signatureWarning = warning)
                    }
                    transition(UpdateEvent.CHECK_FAILED)
                    _uiState.update {
                        it.copy(error = warning)
                    }
                    return
                }
                val release = UpdateLogic.parseRelease(body)
                if (release == null ||
                    !UpdateLogic.isEligibleForInstall(
                        release, rolloutBucket(), currentVersionCode
                    ) ||
                    !UpdateLogic.isNewer(
                        currentVersionName, currentVersionCode, release
                    )
                ) {
                    // Kill-switched / staged / out-of-cohort / not
                    // newer: nothing offered.
                    _uiState.update { it.copy(release = null) }
                    transition(UpdateEvent.CHECK_UP_TO_DATE)
                    cleanupOldApks()
                    return
                }
                _uiState.update { it.copy(release = release) }
                transition(UpdateEvent.CHECK_AVAILABLE)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failCheck(
                manual,
                "Update check failed: ${e.message ?: "network error"}"
            )
        }
    }

    private fun failCheck(manual: Boolean, message: String) {
        if (manual) {
            transition(UpdateEvent.CHECK_FAILED)
            _uiState.update { it.copy(error = message) }
        } else {
            // Auto-check fails silently offline; stay usable.
            _uiState.update { it.copy(state = UpdateState.IDLE) }
        }
    }

    /**
     * Returns null ONLY when the payload signature verifies against
     * an ACTIVE/ROTATING key from a fresh ROOT-signed key list
     * (pinned root in [UpdateLogic]), with a fresh timestamp, on
     * every API level via the pure-Kotlin Ed25519 verifier. Every
     * other outcome — missing headers, stale/replayed timestamp,
     * unknown or REVOKED kid, bad signature, unreachable or
     * untrusted keys — returns a blocking warning. Fail-closed.
     */
    private fun verifySignature(
        signatureB64: String?,
        kid: String?,
        timestamp: String?,
        body: String
    ): String? {
        if (signatureB64.isNullOrBlank() || kid.isNullOrBlank() ||
            timestamp.isNullOrBlank()
        ) {
            return "Signature verification failed: unsigned update " +
                "blocked."
        }
        val keys = fetchTrustedKeys()
            ?: return "Signature verification failed: trusted keys " +
                "unavailable — update blocked."
        val verdict = AdminSyncLogic.verifySigned(
            body = body, kid = kid, timestamp = timestamp,
            signatureBase64 = signatureB64, keys = keys,
            nowSeconds = System.currentTimeMillis() / 1000
        )
        return when (verdict) {
            SignatureVerdict.OK -> null
            SignatureVerdict.STALE_TIMESTAMP ->
                "Signature verification failed: stale update " +
                    "payload blocked."
            SignatureVerdict.REVOKED_KEY ->
                "Signature verification failed: revoked key — " +
                    "update blocked."
            else -> "Signature verification failed — update blocked."
        }
    }

    /** Fresh root-signed key list or null (never cached here, never
     *  keys asserted by the endpoint without the pinned root). */
    private fun fetchTrustedKeys(): List<SigningKeyInfo>? =
        runCatching {
            val request = Request.Builder()
                .url(UpdateLogic.KEYS_URL).build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string() ?: return@use null
                AdminSyncLogic.trustedKeysFromSignedList(
                    body = body,
                    kid = response.header("X-Shadow-Key-Id"),
                    timestamp = response.header("X-Shadow-Timestamp"),
                    signatureBase64 =
                        response.header("X-Shadow-Signature"),
                    nowSeconds = System.currentTimeMillis() / 1000
                )
            }
        }.getOrNull()

    /** Same persisted cohort bucket AdminSync uses (0-99). */
    private fun rolloutBucket(): Int {
        val prefs = appContext.getSharedPreferences(
            "admin_sync", Context.MODE_PRIVATE
        )
        val existing = prefs.getInt("rollout_bucket", -1)
        if (existing in 0..99) return existing
        val bucket = UpdateLogic.rolloutBucketFor(
            UUID.randomUUID().toString()
        )
        prefs.edit().putInt("rollout_bucket", bucket).apply()
        return bucket
    }

    /** Stream-download + SHA-256 verify. Progress in [uiState]. */
    fun download() {
        val release = _uiState.value.release ?: return
        if (_uiState.value.signatureWarning != null) return
        if (!UpdateLogic.isEligibleForInstall(
                release, rolloutBucket(), currentVersionCode
            )
        ) return
        transition(UpdateEvent.DOWNLOAD_REQUESTED)
        _uiState.update {
            it.copy(error = null, downloadedBytes = 0L,
                totalBytes = release.sizeBytes)
        }
        downloadJob?.cancel()
        downloadJob = scope.launch(Dispatchers.IO) {
            try {
                val dir = updatesDir()
                val file = File(
                    dir, "Shadow-v${release.versionName}.apk"
                )
                val request = Request.Builder()
                    .url(release.apkUrl)
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException(
                            "Download failed (HTTP ${response.code})."
                        )
                    }
                    val body = response.body
                        ?: throw IllegalStateException("Empty download.")
                    val total = body.contentLength().takeIf { it > 0 }
                        ?: release.sizeBytes
                    _uiState.update { it.copy(totalBytes = total) }
                    body.byteStream().use { input ->
                        file.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var downloaded = 0L
                            while (isActive) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                _uiState.update {
                                    it.copy(downloadedBytes = downloaded)
                                }
                            }
                            if (!isActive) {
                                file.delete()
                                transition(
                                    UpdateEvent.DOWNLOAD_CANCELLED
                                )
                                return@launch
                            }
                        }
                    }
                }
                transition(UpdateEvent.DOWNLOAD_DONE) // -> VERIFYING
                val actual = file.inputStream().use {
                    UpdateLogic.sha256Hex(it)
                }
                if (!UpdateLogic.shaMatches(actual, release.sha256)) {
                    file.delete()
                    downloadedFile = null
                    transition(UpdateEvent.VERIFY_FAILED)
                    _uiState.update {
                        it.copy(
                            error = "Update verification failed " +
                                "(SHA-256 mismatch)"
                        )
                    }
                    return@launch
                }
                downloadedFile = file
                transition(UpdateEvent.VERIFY_OK)
            } catch (e: CancellationException) {
                transition(UpdateEvent.DOWNLOAD_CANCELLED)
            } catch (e: Exception) {
                transition(UpdateEvent.VERIFY_FAILED)
                _uiState.update {
                    it.copy(
                        error = e.message ?: "Download failed. Retry karo."
                    )
                }
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        transition(UpdateEvent.DOWNLOAD_CANCELLED)
    }

    /** Later: hide banner for this version until manual check. */
    fun dismiss() {
        val version = _uiState.value.release?.versionName ?: return
        if (_uiState.value.release?.forceUpdate == true) return
        scope.launch(Dispatchers.IO) {
            preferencesStore.setDismissedUpdateVersion(version)
            _uiState.update { it.copy(dismissedVersion = version) }
        }
        transition(UpdateEvent.DISMISSED)
    }

    fun canInstall(): Boolean =
        appContext.packageManager.canRequestPackageInstalls()

    /** 1-tap system screen to allow installs from Shadow. */
    fun openInstallPermissionSettings() {
        installPending = true
        _uiState.update { it.copy(needsInstallPermission = true) }
        runCatching {
            appContext.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${appContext.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /** Call on ON_RESUME: launch installer once permission granted. */
    fun onResume() {
        if (installPending && canInstall() &&
            _uiState.value.state == UpdateState.READY_TO_INSTALL
        ) {
            installPending = false
            _uiState.update { it.copy(needsInstallPermission = false) }
            launchInstaller()
        }
    }

    /** Update Now: permission gate, then system installer. */
    fun install() {
        if (_uiState.value.state != UpdateState.READY_TO_INSTALL) {
            download()
            return
        }
        if (!canInstall()) {
            openInstallPermissionSettings()
            return
        }
        launchInstaller()
    }

    private fun launchInstaller() {
        val file = downloadedFile ?: return
        if (!file.exists()) {
            _uiState.update {
                it.copy(error = "Downloaded APK missing. Retry karo.")
            }
            transition(UpdateEvent.VERIFY_FAILED)
            return
        }
        val uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appContext.startActivity(intent) }
            .onFailure { e ->
                _uiState.update {
                    it.copy(error = "Installer khul nahi paya: " +
                        (e.message ?: "unknown error"))
                }
            }
    }

    private fun updatesDir(): File =
        File(appContext.cacheDir, "updates").apply { mkdirs() }

    /** Remove stale APKs once up to date / on startup. */
    fun cleanupOldApks() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                updatesDir().listFiles()?.forEach { file ->
                    if (file != downloadedFile) file.delete()
                }
            }
        }
    }
}
