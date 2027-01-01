package com.shadow.agent.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.shadow.agent.AppContainer
import com.shadow.agent.BuildConfig
import com.shadow.agent.brain.NovaBrainRepository
import com.shadow.agent.invocation.SoftVoiceBoost
import com.shadow.agent.security.LockCredentialAdmin
import com.shadow.agent.security.LockCredentialLogic
import com.shadow.agent.security.LockCredentialStore
import com.shadow.agent.security.LockCredentialType
import com.shadow.agent.live.ApiKeyVerification
import com.shadow.agent.live.ApiKeyVerifier
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.ui.chat.ChatLogic
import com.shadow.agent.overlay.CursorTheme
import com.shadow.agent.study.StudyProfileStore
import com.shadow.agent.ui.common.ShadowBackdrop
import com.shadow.agent.ui.common.SoftCard
import com.shadow.agent.ui.common.isAccessibilityEnabled
import com.shadow.agent.ui.common.openAccessibilitySettings
import com.shadow.agent.ui.study.StudyProfileEditDialog
import com.shadow.agent.ui.study.studyProfileSummary
import com.shadow.agent.ui.theme.AppearanceMode
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.update.UpdateBottomSheet
import com.shadow.agent.update.UpdateLogic
import com.shadow.agent.update.UpdateState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch
import com.shadow.agent.ui.theme.LocalShadowPalette

/**
 * Settings: API key, Live model, voice preset, live permissions check,
 * SafetyGate strict mode + recent decision log, cursor style.
 */
@Composable
fun SettingsScreen(
    container: AppContainer,
    onBack: (() -> Unit)? = null,
    onOpenPermissions: () -> Unit = {},
    // Deep route (v1.5.24): a no-API-key wake lands here
    // already on the Gemini API & Voice category.
    initialCategory: SettingsCategory? = null
) {
    val palette = LocalShadowPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs by container.preferencesStore.preferences
        .collectAsState(initial = null)
    val safetyLog by container.toolExecutor.safetyLog.collectAsState()
    val accessibilityConnected by container.accessibilityConnected
        .collectAsState()
    var keyDraft by remember { mutableStateOf("") }
    var keySaved by remember {
        mutableStateOf(container.apiKeyStore.hasApiKey())
    }
    var message by remember { mutableStateOf<String?>(null) }
    var verifying by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    val updateState by container.appUpdateManager.uiState.collectAsState()
    val adminSyncState by container.adminSyncManager.state
        .collectAsState()
    // Categorized hub (v1.5.19): null = hub list, else sub-screen.
    var category by remember {
        mutableStateOf(initialCategory)
    }
    // Already composed (wake while Settings open): follow
    // a fresh deep route instead of staying on the hub.
    androidx.compose.runtime.LaunchedEffect(initialCategory) {
        if (initialCategory != null) {
            category = initialCategory
        }
    }
    var healthTick by remember { mutableStateOf(0) }
    var accessibilityHealth by remember {
        mutableStateOf(
            com.shadow.agent.accessibility.AccessibilityHealth(
                settingsEnabled = false,
                managerEnabled = false,
                liveInstance = false
            )
        )
    }
    var batteryWhitelisted by remember {
        mutableStateOf(
            com.shadow.agent.accessibility
                .AccessibilityHealthChecker
                .isBatteryWhitelisted(context)
        )
    }
    androidx.compose.runtime.LaunchedEffect(healthTick, category) {
        if (category == SettingsCategory.ACCESSIBILITY_HEALTH) {
            accessibilityHealth = com.shadow.agent.accessibility
                .AccessibilityHealthChecker.check(context)
            batteryWhitelisted = com.shadow.agent.accessibility
                .AccessibilityHealthChecker
                .isBatteryWhitelisted(context)
        }
    }
    var updateSheetOpen by remember { mutableStateOf(false) }
    val studyStore = remember(context) {
        StudyProfileStore(context.applicationContext)
    }
    var studyProfile by remember { mutableStateOf(studyStore.load()) }
    var studyEditOpen by remember { mutableStateOf(false) }
    var studyResetConfirmOpen by remember { mutableStateOf(false) }
    var shownKey by remember { mutableStateOf<String?>(null) }
    var biometricMessage by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = category != null) { category = null }
    // Phone Lock UI state. Real core API (v1.5.19):
    // LockCredentialStore(context) + LockCredentialAdmin
    // biometric / re-entry gate for change/clear.
    val lockStore = remember(context) {
        LockCredentialStore(context)
    }
    var lockHasCredential by remember {
        mutableStateOf(
            runCatching { lockStore.hasCredential() }
                .getOrDefault(false)
        )
    }
    var lockType by remember {
        mutableStateOf(
            runCatching { lockStore.credentialType()?.name }
                .getOrNull()
        )
    }
    // Pattern dot count known only from a save in this
    // session: LockCredentialStore exposes type only (the
    // value stays secret), so after a restart the status
    // card honestly shows "Pattern Saved" with no count.
    var lockPatternDotCount by remember {
        mutableStateOf<Int?>(null)
    }
    var lockPin by remember { mutableStateOf("") }
    var lockPinConfirm by remember { mutableStateOf("") }
    var lockPattern by remember { mutableStateOf<List<Int>>(emptyList()) }
    var lockMessage by remember { mutableStateOf<String?>(null) }
    // Pending change/clear waiting for current-credential re-entry
    // (only when biometric gate is unavailable).
    var pendingLockAction by remember {
        mutableStateOf<Pair<LockCredentialType?, String>?>(null)
    }
    var lockReentryPin by remember { mutableStateOf("") }
    var lockReentryPattern by remember {
        mutableStateOf<List<Int>>(emptyList())
    }
    fun refreshLockState() {
        lockHasCredential = runCatching {
            lockStore.hasCredential()
        }.getOrDefault(false)
        lockType = runCatching { lockStore.credentialType()?.name }
            .getOrNull()
    }
    fun handleLockResult(
        result: LockCredentialAdmin.AdminResult,
        successMessage: String,
        pending: Pair<LockCredentialType?, String>
    ) {
        when (result) {
            LockCredentialAdmin.AdminResult.SAVED,
            LockCredentialAdmin.AdminResult.CLEARED -> {
                lockPin = ""
                lockPinConfirm = ""
                lockPattern = emptyList()
                lockReentryPin = ""
                lockReentryPattern = emptyList()
                pendingLockAction = null
                refreshLockState()
                lockMessage = successMessage
                if (result ==
                    LockCredentialAdmin.AdminResult.SAVED
                ) {
                    lockPatternDotCount = if (
                        pending.first ==
                        LockCredentialType.PATTERN
                    ) {
                        LockCredentialLogic
                            .decodePattern(pending.second)
                            ?.size
                    } else {
                        null
                    }
                    // v1.5.26: clear save confirmation.
                    LockStatusLogic.savedToast(
                        pending.first?.name
                    )?.let { toast ->
                        android.widget.Toast.makeText(
                            context, toast,
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    lockPatternDotCount = null
                }
            }
            LockCredentialAdmin.AdminResult.REENTRY_REQUIRED -> {
                pendingLockAction = pending
                lockMessage = "Pehle purana " +
                    (lockType?.lowercase() ?: "lock") +
                    " dalo, phir Confirm dabao."
            }
            LockCredentialAdmin.AdminResult.GATE_FAILED ->
                lockMessage = "Confirm nahi hua — lock nahi badla."
            LockCredentialAdmin.AdminResult.INVALID_CREDENTIAL ->
                lockMessage = "Ye PIN/pattern valid nahi hai."
            LockCredentialAdmin.AdminResult.STORE_UNAVAILABLE ->
                lockMessage = "Secure storage available nahi hai, " +
                    "lock save nahi hua."
        }
    }
    fun submitLockAction(
        type: LockCredentialType?,
        value: String,
        successMessage: String,
        reentered: Pair<LockCredentialType, String>? = null
    ) {
        scope.launch {
            val gate = com.shadow.agent.security.BiometricGate
            val result = runCatching {
                if (type == null) {
                    LockCredentialAdmin.clear(
                        store = lockStore,
                        biometricAvailable = gate.canEnable(context),
                        authenticate = {
                            gate.authenticate(
                                context,
                                "Phone lock hatane ke liye confirm karo",
                                activity = context as?
                                    androidx.fragment.app
                                        .FragmentActivity
                            )
                        },
                        reenteredCurrent = reentered
                    )
                } else {
                    LockCredentialAdmin.save(
                        store = lockStore,
                        type = type,
                        value = value,
                        biometricAvailable = gate.canEnable(context),
                        authenticate = {
                            gate.authenticate(
                                context,
                                "Phone lock badalne ke liye confirm karo",
                                activity = context as?
                                    androidx.fragment.app
                                        .FragmentActivity
                            )
                        },
                        reenteredCurrent = reentered
                    )
                }
            }.getOrElse {
                lockMessage = "Lock action fail hua: " +
                    (it.message ?: it.javaClass.simpleName)
                return@launch
            }
            handleLockResult(
                result, successMessage, type to value
            )
        }
    }
    // Status card must never be stale (v1.5.26).
    androidx.compose.runtime.LaunchedEffect(category) {
        if (category == SettingsCategory.LOCK_SECURITY) {
            refreshLockState()
        }
    }
    // Nova Brain summary for its settings sub-screen.
    var brainSummary by remember { mutableStateOf<String?>(null) }
    androidx.compose.runtime.LaunchedEffect(category) {
        if (category == SettingsCategory.BRAIN_MEMORY) {
            brainSummary = try {
                val all = NovaBrainRepository.create(context)
                    .search("")
                "Kul ${all.size} memories, " +
                    "${all.count { it.pinned }} pinned. " +
                    "Brain tab se search/edit/pin/delete karo."
            } catch (t: Throwable) {
                "Brain load nahi hua: " +
                    (t.message ?: t.javaClass.simpleName)
            }
        }
    }

    // Privacy shield (v1.5.25): FLAG_SECURE (+ overlay
    // guard) ONLY on the secret-entry sub-screens — Phone
    // Lock & Security (PIN/Pattern) and Gemini API & Voice
    // (API key). The Settings hub and every other category
    // stay screenshot-friendly. While screen recording is
    // visible the key preview below is masked.
    com.shadow.agent.security.SecureScreenEffect(
        enabled = category ==
            SettingsCategory.LOCK_SECURITY ||
            category == SettingsCategory.GEMINI_VOICE
    )
    val recordingVisible by com.shadow.agent.security
        .ScreenRecordingState.isRecordingVisible.collectAsState()

    // Permission states are mutable + rechecked on ON_RESUME
    // (v1.5.24, bug #14): granting/revoking in system
    // Settings and coming back must not leave stale rows.
    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var notifGranted by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= 33) {
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        )
    }
    var btGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < 31 ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
        )
    }
    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> btGranted = granted }
    // Wake word (v1.5.14): toggle must request RECORD_AUDIO —
    // previously it never did, so the mic FGS died silently.
    var wakeMicGranted by remember { mutableStateOf(micGranted) }
    val wakeStatus by com.shadow.agent.invocation.WakeWordRuntime
        .status.collectAsState()
    var wakeTestRunning by remember { mutableStateOf(false) }
    // Test meter (v1.5.19): raw frame RMS, AGC-normalized
    // window energy and wake score, straight off WakeLevel.
    var wakeTestRms by remember { mutableStateOf(0f) }
    var wakeTestNormalizedEnergy by remember { mutableStateOf(0f) }
    var wakeTestScore by remember { mutableStateOf(0f) }
    var wakeTestPeak by remember { mutableStateOf(0f) }
    var wakeGateOpen by remember { mutableStateOf(false) }
    var wakeGateFrames by remember { mutableStateOf(0) }
    var wakeGateRequired by remember {
        mutableStateOf(
            com.shadow.agent.invocation.WakeWordConstants
                .ENERGY_GATE_FRAMES
        )
    }
    // Threshold slider draft (v1.5.24): drags update this +
    // the test engine at once; DataStore is written debounced
    // / on release, never per slider tick.
    var wakeThresholdDraft by remember {
        mutableStateOf<Float?>(null)
    }
    val effectiveWakeThreshold = wakeThresholdDraft
        ?: prefs?.wakeThreshold ?: 0.55f
    androidx.compose.runtime.LaunchedEffect(wakeThresholdDraft) {
        val draft = wakeThresholdDraft
            ?: return@LaunchedEffect
        kotlinx.coroutines.delay(400)
        if (draft != prefs?.wakeThreshold) {
            container.preferencesStore.setWakeThreshold(draft)
        }
    }
    // Battery-whitelist prompt shown at wake opt-in (v1.5.24).
    var showWakeBatteryPrompt by remember {
        mutableStateOf(false)
    }
    // 1s tick so the heartbeat age in diagnostics stays live.
    var wakeHeartbeatTick by remember { mutableStateOf(0L) }
    androidx.compose.runtime.LaunchedEffect(category) {
        while (category == SettingsCategory.WAKE_AUDIO) {
            wakeHeartbeatTick = System.currentTimeMillis()
            kotlinx.coroutines.delay(1000)
        }
    }
    var wakeTriggered by remember { mutableStateOf(false) }
    var wakeTestMessage by remember { mutableStateOf<String?>(null) }
    val wakeTestEngine = remember {
        mutableStateOf<com.shadow.agent.invocation
            .NovaWakeWordEngine?>(null)
    }
    fun stopWakeTest(resumeService: Boolean) {
        val wasRunning = wakeTestRunning
        wakeTestEngine.value?.destroy()
        wakeTestEngine.value = null
        wakeTestRms = 0f
        wakeTestNormalizedEnergy = 0f
        wakeTestScore = 0f
        wakeGateOpen = false
        wakeGateFrames = 0
        wakeGateRequired = com.shadow.agent.invocation
            .WakeWordConstants.ENERGY_GATE_FRAMES
        wakeTestRunning = false
        // Always clear the test mirror (v1.5.24, bug #9) —
        // even if the test never fully started, a stale
        // testMode must not survive toggle-off/dispose.
        if (wasRunning || com.shadow.agent.invocation
                .WakeWordRuntime.status.value.testMode
        ) {
            com.shadow.agent.invocation.WakeWordRuntime.update {
                it.copy(
                    testMode = false, rms = 0f, confidence = 0f,
                    normalizedEnergy = 0f,
                    gateOpen = false, gateFrames = 0
                )
            }
        }
        // A held test pause is ALWAYS undone (v1.5.24):
        // resumed only when this stop may resume AND wake
        // is opted in; toggle OFF (resumeService=false)
        // clears the lease without starting/refreshing
        // the FGS, so a quick OFF->ON cannot inherit it.
        when (com.shadow.agent.invocation.WakeTestPauseLogic
            .afterTestAction(
                testPauseHeld = wasRunning ||
                    com.shadow.agent.invocation
                        .NovaWakeWordService.isTestPauseHeld,
                wakeOptedIn = resumeService &&
                    prefs?.wakeWordOptIn == true
            )
        ) {
            com.shadow.agent.invocation.WakeTestPauseLogic
                .AfterTestAction.RESUME_SERVICE ->
                com.shadow.agent.invocation
                    .NovaWakeWordService
                    .resumeAfterTest(context)
            com.shadow.agent.invocation.WakeTestPauseLogic
                .AfterTestAction.CLEAR_ONLY ->
                com.shadow.agent.invocation
                    .NovaWakeWordService.clearTestPause()
            com.shadow.agent.invocation.WakeTestPauseLogic
                .AfterTestAction.NONE -> Unit
        }
    }
    DisposableEffect(Unit) {
        onDispose { stopWakeTest(resumeService = true) }
    }
    // Test pause lease heartbeat (v1.5.24): renew while
    // the meter owns the mic; if this screen dies without
    // disposing, the lease expires and wake resumes.
    androidx.compose.runtime.LaunchedEffect(wakeTestRunning) {
        while (wakeTestRunning) {
            com.shadow.agent.invocation.NovaWakeWordService
                .heartbeatTestPause()
            kotlinx.coroutines.delay(
                com.shadow.agent.invocation.WakeTestPauseLogic
                    .HEARTBEAT_MS
            )
        }
    }
    fun maybeShowWakeBatteryPrompt() {
        batteryWhitelisted = com.shadow.agent.accessibility
            .AccessibilityHealthChecker
            .isBatteryWhitelisted(context)
        if (!batteryWhitelisted) showWakeBatteryPrompt = true
    }
    // Notification permission at wake opt-in (v1.5.24): the
    // FGS notification is the user's only persistent signal
    // that the mic service is alive, so ask for it as part
    // of opting in; denial does not block the wake word.
    val wakeNotifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notifGranted = granted
        if (!granted) {
            wakeTestMessage = "Notification permission nahi " +
                "mili — wake word chalega, par uska " +
                "notification nahi dikhega."
        }
        maybeShowWakeBatteryPrompt()
    }
    fun afterWakeOptIn() {
        if (Build.VERSION.SDK_INT >= 33 && !notifGranted) {
            wakeNotifLauncher.launch(
                Manifest.permission.POST_NOTIFICATIONS
            )
        } else {
            maybeShowWakeBatteryPrompt()
        }
    }
    // Opt-in launcher ONLY (toggle ON): grant persists the
    // opt-in and starts the persistent service.
    val wakeMicLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        wakeMicGranted = granted
        micGranted = granted
        if (granted) {
            scope.launch {
                container.preferencesStore.setWakeWordOptIn(true)
                com.shadow.agent.invocation.NovaWakeWordService
                    .start(context, userInitiated = true)
            }
            afterWakeOptIn()
        } else {
            com.shadow.agent.invocation.WakeWordRuntime.update {
                com.shadow.agent.invocation.WakeWordRuntime.error(
                    it,
                    "Mic permission nahi mili — " +
                        "wake word nahi chal sakta",
                    serviceState = com.shadow.agent.invocation
                        .WakeServiceState.STOPPED
                )
            }
        }
    }
    // Test-meter launcher ONLY (v1.5.24, bug #14): granting
    // mic for a test must NEVER silently opt in or start
    // the persistent FGS. It only records the grant; the
    // user taps the test button again to run the meter.
    val wakeTestMicLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        wakeMicGranted = granted
        micGranted = granted
        wakeTestMessage = if (granted) {
            "Mic permission mil gayi — test shuru karne ke " +
                "liye button phir dabao. Wake word ON nahi " +
                "kiya gaya hai."
        } else {
            "Mic permission nahi mili — test nahi chal sakta."
        }
    }
    val accessibilityOn = accessibilityConnected ||
        isAccessibilityEnabled(context)
    // Focus Insights (v1.5.7): opt-in usage access status.
    var focusGranted by remember {
        mutableStateOf(
            com.shadow.agent.focus.FocusStatsReader
                .hasUsageAccess(context)
        )
    }
    // Data & Backup (v1.5.7): .novabak SAF export/restore.
    val backupManager = remember(context) {
        com.shadow.agent.backup.BackupManager(
            context.applicationContext, container.preferencesStore
        )
    }
    var backupMessage by remember { mutableStateOf<String?>(null) }
    var backupBusy by remember { mutableStateOf(false) }
    // Diagnostics (v1.5.8): local crash ring, zero telemetry.
    var crashCount by remember {
        mutableStateOf(
            com.shadow.agent.diagnostics.CrashRing.count(context)
        )
    }
    var diagnosticsMessage by remember {
        mutableStateOf<String?>(null)
    }
    // Study Focus DND (v1.5.9): opt-in policy access status.
    var dndPolicyGranted by remember {
        mutableStateOf(
            com.shadow.agent.focus.StudyDndManager
                .hasPolicyAccess(context)
        )
    }
    var dndMessage by remember { mutableStateOf<String?>(null) }
    // Stale-permission resync (v1.5.24, bug #14): every
    // return to Settings re-reads the real grant state —
    // mic, notifications, Bluetooth, battery whitelist,
    // usage access, DND policy — and bumps a tick so rows
    // computed during composition (accessibility, notif
    // reader) recompute too.
    var permissionResumeTick by remember { mutableStateOf(0) }
    val settingsLifecycleOwner =
        androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(settingsLifecycleOwner) {
        val observer = androidx.lifecycle
            .LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle
                        .Event.ON_RESUME
                ) {
                    permissionResumeTick++
                    val wasMicGranted = micGranted
                    micGranted = ContextCompat
                        .checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                    wakeMicGranted = micGranted
                    // Mic re-granted in system Settings
                    // (v1.5.24): resume opted-in wake
                    // instead of staying dead until the
                    // next app open.
                    if (!wasMicGranted && micGranted) {
                        com.shadow.agent.ui.onboarding
                            .resumeWakeAfterMicRegrant(
                                context,
                                wasGranted = false
                            )
                    }
                    notifGranted =
                        if (Build.VERSION.SDK_INT >= 33) {
                            ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission
                                    .POST_NOTIFICATIONS
                            ) == PackageManager.PERMISSION_GRANTED
                        } else {
                            true
                        }
                    btGranted = Build.VERSION.SDK_INT < 31 ||
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.BLUETOOTH_CONNECT
                        ) == PackageManager.PERMISSION_GRANTED
                    batteryWhitelisted =
                        com.shadow.agent.accessibility
                            .AccessibilityHealthChecker
                            .isBatteryWhitelisted(context)
                    focusGranted = com.shadow.agent.focus
                        .FocusStatsReader
                        .hasUsageAccess(context)
                    dndPolicyGranted = com.shadow.agent.focus
                        .StudyDndManager
                        .hasPolicyAccess(context)
                    healthTick++
                }
            }
        settingsLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            settingsLifecycleOwner.lifecycle
                .removeObserver(observer)
        }
    }
    // Read during composition so ON_RESUME recomposes rows
    // whose state is computed inline (see above).
    val permissionTickRead = permissionResumeTick
    val backupExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(
            com.shadow.agent.backup.BackupLogic.MIME_TYPE
        )
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val json = backupManager.exportJson()
            val ok = json != null && runCatching {
                context.contentResolver.openOutputStream(uri)
                    ?.use {
                        it.write(json.toByteArray(Charsets.UTF_8))
                    } != null
            }.getOrDefault(false)
            backupBusy = false
            backupMessage = if (ok) {
                "Backup save ho gaya (.novabak). Isme API key " +
                    "ya koi secret nahi hai."
            } else {
                "Backup export nahi ho paya."
            }
        }
    }
    val backupImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // 1 MB cap enforced while reading: never load an
            // oversized file fully into memory.
            val cap = com.shadow.agent.backup.BackupLogic
                .MAX_IMPORT_BYTES
            val bytes = runCatching {
                context.contentResolver.openInputStream(uri)
                    ?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > cap) break
                            out.write(buffer, 0, read)
                        }
                        if (total > cap) null else out.toByteArray()
                    }
            }.getOrNull()
            backupMessage = when {
                bytes == null ->
                    "Backup file padh nahi paya ya 1 MB se " +
                        "badi hai — restore nahi kiya."
                else -> when (
                    val result = backupManager.importJson(
                        String(bytes, Charsets.UTF_8), bytes.size
                    )
                ) {
                    is com.shadow.agent.backup.BackupManager
                        .ImportResult.Restored -> {
                        studyProfile = studyStore.load()
                        result.summary
                    }
                    is com.shadow.agent.backup.BackupManager
                        .ImportResult.Failed -> result.reason
                }
            }
            backupBusy = false
        }
    }


    ShadowBackdrop {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp, vertical = 16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null || category != null) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .shadow(8.dp, CircleShape)
                            .clip(CircleShape)
                            .background(palette.card)
                            .clickable {
                                if (category != null) {
                                    category = null
                                } else {
                                    onBack?.invoke()
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = palette.textPrimary
                        )
                    }
                    Spacer(Modifier.size(14.dp))
                }
                Text(
                    category?.title ?: "Settings",
                    color = palette.textPrimary,
                    fontSize = 24.sp, fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(22.dp))

            if (category == null) {
                SettingsCategory.entries.forEach { entry ->
                    SoftCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp),
                        onClick = { category = entry }
                    ) {
                        Row(
                            verticalAlignment =
                                Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(CircleShape)
                                    .background(
                                        palette.accent.copy(alpha = 0.14f)
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    when (entry) {
                                        SettingsCategory.GEMINI_VOICE ->
                                            Icons.Filled.VpnKey
                                        SettingsCategory.WAKE_AUDIO ->
                                            Icons.Filled
                                                .RecordVoiceOver
                                        SettingsCategory
                                            .LOCK_SECURITY ->
                                            Icons.Filled.Lock
                                        SettingsCategory
                                            .ACCESSIBILITY_HEALTH ->
                                            Icons.Filled.Accessibility
                                        SettingsCategory.BRAIN_MEMORY ->
                                            Icons.Filled.Psychology
                                        SettingsCategory
                                            .APPEARANCE_CONTROLS ->
                                            Icons.Filled.Palette
                                        SettingsCategory.PERSONA_GF ->
                                            Icons.Filled.Favorite
                                        SettingsCategory
                                            .ADMIN_UPDATES_ABOUT ->
                                            Icons.Filled.Sync
                                    },
                                    contentDescription = entry.title,
                                    tint = palette.accent
                                )
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 14.dp)
                            ) {
                                Text(
                                    entry.title,
                                    color = palette.textPrimary,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    entry.subtitle,
                                    color = palette.textSecondary,
                                    fontSize = 13.sp
                                )
                            }
                            Icon(
                                Icons.Filled.ChevronRight,
                                contentDescription = "Open " +
                                    entry.title,
                                tint = palette.textSecondary
                            )
                        }
                    }
                }
            } else {
            if (category == SettingsCategory.APPEARANCE_CONTROLS) {
            SectionCard("Appearance & Accessibility") {
                ChoiceRow(
                    label = "Light (Default)",
                    selected = (prefs?.appearanceMode
                        ?: AppearanceMode.LIGHT) == AppearanceMode.LIGHT
                ) {
                    scope.launch {
                        container.preferencesStore.setAppearanceMode(
                            AppearanceMode.LIGHT
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                ChoiceRow(
                    label = "Dark",
                    selected = prefs?.appearanceMode ==
                        AppearanceMode.DARK
                ) {
                    scope.launch {
                        container.preferencesStore.setAppearanceMode(
                            AppearanceMode.DARK
                        )
                    }
                }
                // Material You dynamic color (v1.5.12): opt-in,
                // API 31+ only; SafetyGate red/amber stay fixed.
                Spacer(Modifier.height(14.dp))
                if (com.shadow.agent.ui.theme.AdaptiveLogic
                        .dynamicColorToggleVisible(
                            Build.VERSION.SDK_INT
                        )
                ) {
                    val hapticView = LocalView.current
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.SpaceBetween,
                        verticalAlignment =
                            Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Material You Dynamic Color",
                                color = palette.textPrimary,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "Wallpaper ke rang app me. " +
                                    "Safety warnings ke laal/" +
                                    "amber rang hamesha fixed " +
                                    "rahenge.",
                                color = palette.textSecondary,
                                fontSize = 13.sp
                            )
                        }
                        Switch(
                            checked = prefs
                                ?.dynamicColorEnabled ?: false,
                            onCheckedChange = { enabled ->
                                com.shadow.agent.core
                                    .NovaHapticsController
                                    .toggle(hapticView, enabled)
                                scope.launch {
                                    container.preferencesStore
                                        .setDynamicColorEnabled(
                                            enabled
                                        )
                                }
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor =
                                    palette.onAccent,
                                checkedTrackColor = palette.accent
                            )
                        )
                    }
                } else {
                    Text(
                        "Material You Dynamic Color Android 12+ " +
                            "par milta hai; is phone par Nova " +
                            "ka apna palette chalega.",
                        color = palette.textSecondary,
                        fontSize = 13.sp
                    )
                }
                // Semantic haptics (v1.5.12): default ON, no
                // VIBRATE permission, system Touch Feedback
                // setting always honoured.
                Spacer(Modifier.height(14.dp))
                run {
                    val hapticView = LocalView.current
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.SpaceBetween,
                        verticalAlignment =
                            Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Tactile Haptic Feedback",
                                color = palette.textPrimary,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "Mic start, confirmation, " +
                                    "flashcard grade aur " +
                                    "Emergency Stop par halka " +
                                    "sa tactile signal.",
                                color = palette.textSecondary,
                                fontSize = 13.sp
                            )
                        }
                        Switch(
                            checked = prefs?.hapticsEnabled
                                ?: true,
                            onCheckedChange = { enabled ->
                                // Fire before persisting so
                                // turning ON is felt at once;
                                // turning OFF stays silent
                                // after this one cue.
                                com.shadow.agent.core
                                    .NovaHapticsController
                                    .enabled = true
                                com.shadow.agent.core
                                    .NovaHapticsController
                                    .toggle(hapticView, enabled)
                                scope.launch {
                                    container.preferencesStore
                                        .setHapticsEnabled(enabled)
                                }
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor =
                                    palette.onAccent,
                                checkedTrackColor = palette.accent
                            )
                        )
                    }
                }
            }

            }
            if (category == SettingsCategory.BRAIN_MEMORY) {
            SectionCard("Nova Brain") {
                Text(
                    brainSummary ?: "Brain load ho raha hai...",
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
            }
            }
            if (category == SettingsCategory.BRAIN_MEMORY) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Study Profile") {
                val currentProfile = studyProfile
                Text(
                    if (currentProfile != null) {
                        studyProfileSummary(currentProfile)
                    } else {
                        "Abhi study profile nahi hai. Study Mode me " +
                            "Nova poochh kar banayega, ya yahan Edit " +
                            "se khud bhar do."
                    },
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { studyEditOpen = true },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            "Edit Study Profile",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (currentProfile != null) {
                        TextButton(
                            onClick = { studyResetConfirmOpen = true }
                        ) {
                            Text(
                                "Reset",
                                color = palette.textSecondary
                            )
                        }
                    }
                }
            }

            }
            if (category == SettingsCategory.GEMINI_VOICE) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Gemini API Key") {
                Text(
                    if (keySaved) {
                        "Key saved hai (encrypted). Nayi key dalne se " +
                            "purani replace ho jayegi."
                    } else {
                        "Abhi koi key nahi hai. Free key Google AI " +
                            "Studio se milti hai."
                    },
                    color = palette.textSecondary, fontSize = 14.sp
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = keyDraft,
                    onValueChange = { keyDraft = it },
                    label = { Text("Gemini API Key") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = {
                            verifying = true; message = null
                            scope.launch {
                                when (val r =
                                    ApiKeyVerifier.verify(keyDraft)) {
                                    ApiKeyVerification.Verified -> {
                                        container.apiKeyStore
                                            .saveApiKey(keyDraft)
                                        keySaved = true
                                        keyDraft = ""
                                        message = "Verified ✓ Key save " +
                                            "ho gayi."
                                    }
                                    is ApiKeyVerification.Failed ->
                                        message = r.message
                                }
                                verifying = false
                            }
                        },
                        enabled = !verifying && keyDraft.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            if (verifying) "Verifying..."
                            else "Verify & Save",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (keySaved) {
                        TextButton(onClick = {
                            container.apiKeyStore.clearApiKey()
                            keySaved = false
                            message = "Key remove ho gayi."
                        }) {
                            Text(
                                "Remove",
                                color = palette.textSecondary
                            )
                        }
                    }
                }
                message?.let {
                    Spacer(Modifier.height(10.dp))
                    Text(it, color = palette.accent, fontSize = 13.sp)
                }
                if (keySaved) {
                    Spacer(Modifier.height(10.dp))
                    TextButton(onClick = {
                        if (shownKey != null) {
                            shownKey = null
                        } else if (prefs?.biometricLockEnabled ==
                            true
                        ) {
                            // Biometric gate for API-key view.
                            scope.launch {
                                val ok = com.shadow.agent.security
                                    .BiometricGate.authenticate(
                                        context,
                                        "API key dekhne ke liye " +
                                            "confirm karo",
                                        activity = context as?
                                            androidx.fragment.app
                                                .FragmentActivity
                                    )
                                if (ok) {
                                    shownKey = container
                                        .apiKeyStore.apiKey()
                                } else {
                                    biometricMessage =
                                        "Biometric confirm nahi " +
                                            "hua, key nahi dikhayi."
                                }
                            }
                        } else {
                            shownKey = container.apiKeyStore
                                .apiKey()
                        }
                    }) {
                        Text(
                            if (shownKey != null) {
                                "Hide saved key"
                            } else {
                                "Show saved key"
                            },
                            color = palette.accent
                        )
                    }
                    // Masked while screen recording is visible
                    // (v1.5.10 privacy shield).
                    com.shadow.agent.security.PrivacyShieldLogic
                        .maskKeyPreview(
                            shownKey, recordingVisible
                        )?.let {
                            Text(
                                it,
                                color = palette.textSecondary,
                                fontSize = 12.sp
                            )
                        }
                }
            }

            }
            if (category == SettingsCategory.LOCK_SECURITY) {
            SectionCard("Phone Lock") {
                // Persistent status card (v1.5.26): masked
                // summary only — the credential itself is
                // never read or shown here.
                val lockSaved = lockHasCredential
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            if (lockSaved) {
                                ShadowOfflineGreen
                                    .copy(alpha = 0.14f)
                            } else {
                                palette.surfaceRaised
                            }
                        )
                        .padding(
                            horizontal = 16.dp, vertical = 13.dp
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (lockSaved) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(ShadowOfflineGreen),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = "Saved",
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(Modifier.size(10.dp))
                    }
                    Text(
                        LockStatusLogic.summary(
                            hasCredential = lockHasCredential,
                            typeName = lockType,
                            patternDotCount =
                                lockPatternDotCount
                        ),
                        color = palette.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    if (lockSaved) {
                        TextButton(onClick = {
                            lockMessage =
                                "Naya PIN ya pattern neeche " +
                                    "dalo — purana replace " +
                                    "ho jayega."
                        }) {
                            Text(
                                "Change", color = palette.accent,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        TextButton(onClick = {
                            submitLockAction(
                                null, "",
                                "Phone lock hata diya."
                            )
                        }) {
                            Text(
                                "Remove", color = palette.accent,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    } else {
                        TextButton(onClick = {
                            lockMessage =
                                "Neeche PIN dalke " +
                                    "\"PIN Set Karo\" dabao."
                        }) {
                            Text(
                                "Set PIN",
                                color = palette.accent,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        TextButton(onClick = {
                            lockMessage =
                                "Neeche pattern banake " +
                                    "\"Pattern Set Karo\" dabao."
                        }) {
                            Text(
                                "Set Pattern",
                                color = palette.accent,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    if (lockHasCredential) {
                        "Phone lock on hai" +
                            (lockType?.let { " ($it)" } ?: "") +
                            ". Naya PIN/pattern dalne se purana " +
                            "replace ho jayega."
                    } else {
                        "Abhi phone lock nahi hai. PIN ya pattern " +
                            "set karo taaki Nova tumhari marzi ke " +
                            "bina phone unlock na kare."
                    },
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = lockPin,
                    onValueChange = { value ->
                        lockPin = value.filter { it.isDigit() }
                            .take(LockUiLogic.MAX_PIN_LENGTH)
                    },
                    label = { Text("Naya PIN (4-8 digit)") },
                    singleLine = true,
                    visualTransformation =
                        PasswordVisualTransformation(),
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = lockPinConfirm,
                    onValueChange = { value ->
                        lockPinConfirm = value
                            .filter { it.isDigit() }
                            .take(LockUiLogic.MAX_PIN_LENGTH)
                    },
                    label = { Text("PIN dobara likho") },
                    singleLine = true,
                    visualTransformation =
                        PasswordVisualTransformation(),
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        val error = LockUiLogic.pinError(
                            lockPin, lockPinConfirm
                        )
                        if (error != null) {
                            lockMessage = error
                        } else {
                            submitLockAction(
                                LockCredentialType.PIN,
                                lockPin,
                                "PIN save ho gaya ✓"
                            )
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accent,
                        contentColor = palette.onAccent
                    ),
                    shape = RoundedCornerShape(50)
                ) {
                    Text("PIN Set Karo", fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(18.dp))
                Text(
                    "Ya pattern banao (kam se kam 4 points, " +
                        "order me tap karo):",
                    color = palette.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
                Spacer(Modifier.height(10.dp))
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    for (row in 0 until 3) {
                        Row(
                            horizontalArrangement =
                                Arrangement.spacedBy(10.dp)
                        ) {
                            for (col in 0 until 3) {
                                val point = row * 3 + col
                                val order = lockPattern.indexOf(point)
                                Box(
                                    modifier = Modifier
                                        .size(56.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (order >= 0) {
                                                palette.accent
                                            } else {
                                                palette.surfaceRaised
                                            }
                                        )
                                        .clickable {
                                            lockPattern = LockUiLogic
                                                .patternAfterTap(
                                                    lockPattern, point
                                                )
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        if (order >= 0) {
                                            "${order + 1}"
                                        } else {
                                            ""
                                        },
                                        color = palette.onAccent,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            val error = LockUiLogic.patternError(
                                lockPattern
                            )
                            val encoded = LockCredentialLogic
                                .encodePattern(lockPattern)
                            if (error != null || encoded == null) {
                                lockMessage = error
                                    ?: "Pattern valid nahi hai."
                            } else {
                                submitLockAction(
                                    LockCredentialType.PATTERN,
                                    encoded,
                                    "Pattern save ho gaya ✓"
                                )
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            "Pattern Set Karo",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    TextButton(
                        onClick = { lockPattern = emptyList() }
                    ) {
                        Text(
                            "Pattern Clear",
                            color = palette.textSecondary
                        )
                    }
                }
                if (pendingLockAction != null) {
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "Purana lock confirm karo:",
                        color = palette.textPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    if (lockType == "PATTERN") {
                        Column(
                            verticalArrangement =
                                Arrangement.spacedBy(10.dp)
                        ) {
                            for (row in 0 until 3) {
                                Row(
                                    horizontalArrangement =
                                        Arrangement.spacedBy(10.dp)
                                ) {
                                    for (col in 0 until 3) {
                                        val point = row * 3 + col
                                        val order =
                                            lockReentryPattern
                                                .indexOf(point)
                                        Box(
                                            modifier = Modifier
                                                .size(56.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (order >= 0) {
                                                        palette.accent
                                                    } else {
                                                        palette.surfaceRaised
                                                    }
                                                )
                                                .clickable {
                                                    lockReentryPattern =
                                                        LockUiLogic
                                                            .patternAfterTap(
                                                                lockReentryPattern,
                                                                point
                                                            )
                                                },
                                            contentAlignment =
                                                Alignment.Center
                                        ) {
                                            Text(
                                                if (order >= 0) {
                                                    "${order + 1}"
                                                } else {
                                                    ""
                                                },
                                                color = palette.onAccent,
                                                fontWeight =
                                                    FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        OutlinedTextField(
                            value = lockReentryPin,
                            onValueChange = { value ->
                                lockReentryPin = value
                                    .filter { it.isDigit() }
                                    .take(
                                        LockUiLogic.MAX_PIN_LENGTH
                                    )
                            },
                            label = { Text("Purana PIN") },
                            singleLine = true,
                            visualTransformation =
                                PasswordVisualTransformation(),
                            colors = fieldColors(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        horizontalArrangement =
                            Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = {
                                val pending = pendingLockAction
                                    ?: return@Button
                                val reentered = if (
                                    lockType == "PATTERN"
                                ) {
                                    val encoded =
                                        LockCredentialLogic
                                            .encodePattern(
                                                lockReentryPattern
                                            )
                                    if (encoded == null) {
                                        lockMessage =
                                            "Purana pattern poora " +
                                                "dalo (kam se kam " +
                                                "4 points)."
                                        return@Button
                                    }
                                    LockCredentialType.PATTERN to
                                        encoded
                                } else {
                                    LockCredentialType.PIN to
                                        lockReentryPin
                                }
                                submitLockAction(
                                    pending.first,
                                    pending.second,
                                    LockStatusLogic.savedToast(
                                        pending.first?.name
                                    ) ?: "Phone lock hata diya.",
                                    reentered = reentered
                                )
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.accent,
                                contentColor = palette.onAccent
                            ),
                            shape = RoundedCornerShape(50)
                        ) {
                            Text(
                                "Confirm",
                                fontWeight = FontWeight.Bold
                            )
                        }
                        TextButton(onClick = {
                            pendingLockAction = null
                            lockReentryPin = ""
                            lockReentryPattern = emptyList()
                        }) {
                            Text(
                                "Cancel",
                                color = palette.textSecondary
                            )
                        }
                    }
                }
                lockMessage?.let { message ->
                    Spacer(Modifier.height(10.dp))
                    Text(
                        message,
                        color = palette.accent,
                        fontSize = 13.sp
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            }
            if (category == SettingsCategory.LOCK_SECURITY) {
            SectionCard("Privacy & Security") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Biometric Lock for API Keys & " +
                                "Tier-2 Actions",
                            color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "On karne par API key dekhna aur " +
                                "Tier-2 actions (reply/send/post) " +
                                "fingerprint/face ya PIN se confirm " +
                                "honge. API key hardware Keystore " +
                                "vault me encrypted hai.",
                            color = palette.textSecondary,
                            fontSize = 13.sp
                        )
                    }
                    Switch(
                        checked = prefs?.biometricLockEnabled
                            ?: false,
                        onCheckedChange = { enabled ->
                            val gate = com.shadow.agent.security
                                .BiometricGate
                            if (enabled && !gate.canEnable(context)) {
                                // Never lock out: stays off.
                                biometricMessage =
                                    gate.unavailableMessage(context)
                            } else {
                                scope.launch {
                                    val needsPrompt = enabled ||
                                        gate.canEnable(context)
                                    val ok = if (needsPrompt) {
                                        gate.authenticate(
                                            context,
                                            if (enabled) {
                                                "Biometric lock on " +
                                                    "karne ke liye " +
                                                    "confirm karo"
                                            } else {
                                                "Biometric lock off " +
                                                    "karne ke liye " +
                                                    "confirm karo"
                                            },
                                            activity = context as?
                                                androidx.fragment
                                                    .app
                                                    .FragmentActivity
                                        )
                                    } else {
                                        // Biometric became
                                        // unavailable: allow
                                        // turning the lock off.
                                        true
                                    }
                                    if (ok) {
                                        container.preferencesStore
                                            .setBiometricLockEnabled(
                                                enabled
                                            )
                                        biometricMessage = null
                                    } else {
                                        biometricMessage =
                                            "Biometric confirm " +
                                                "nahi hua, setting " +
                                                "nahi badli."
                                    }
                                }
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = palette.onAccent,
                            checkedTrackColor = palette.accent
                        )
                    )
                }
                biometricMessage?.let {
                    Spacer(Modifier.height(10.dp))
                    Text(it, color = palette.accent, fontSize = 13.sp)
                }
            }

            }
            if (category == SettingsCategory.GEMINI_VOICE) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Live Model") {
                ChoiceRow(
                    label = LiveProtocol.FREE_TIER_MODEL_LABEL,
                    selected = prefs?.liveModel ==
                        LiveProtocol.FREE_TIER_MODEL
                ) {
                    scope.launch {
                        container.preferencesStore.setLiveModel(
                            LiveProtocol.FREE_TIER_MODEL
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                ChoiceRow(
                    label = LiveProtocol.DEFAULT_MODEL_LABEL,
                    selected = prefs?.liveModel ==
                        LiveProtocol.PAID_TIER_MODEL
                ) {
                    scope.launch {
                        container.preferencesStore.setLiveModel(
                            LiveProtocol.PAID_TIER_MODEL
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = {
                        testing = true; testResult = null
                        scope.launch {
                            val result = container.geminiLiveClient
                                .testConnection(
                                    apiKey = container.apiKeyStore
                                        .apiKey().orEmpty(),
                                    model = prefs?.liveModel
                                        ?: LiveProtocol.DEFAULT_MODEL,
                                    voiceName = prefs?.voicePreset
                                        ?: LiveProtocol.DEFAULT_VOICE
                                )
                            testResult = result.fold(
                                onSuccess = { it },
                                onFailure = {
                                    it.message ?: "Test failed"
                                }
                            )
                            testing = false
                        }
                    },
                    enabled = !testing,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accent,
                        contentColor = palette.onAccent
                    ),
                    shape = RoundedCornerShape(50)
                ) {
                    Text(
                        if (testing) "Testing..."
                        else "Test Connection",
                        fontWeight = FontWeight.Bold
                    )
                }
                testResult?.let {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        it,
                        color = if (it.startsWith("Connected")) {
                            ShadowOfflineGreen
                        } else {
                            palette.accent
                        },
                        fontSize = 13.sp
                    )
                }
            }

            }
            if (category == SettingsCategory.GEMINI_VOICE) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Chat Model") {
                ChoiceRow(
                    label = ChatLogic.CHAT_MODEL +
                        " · Default (fast)",
                    selected = (prefs?.chatModel
                        ?: ChatLogic.CHAT_MODEL) ==
                        ChatLogic.CHAT_MODEL
                ) {
                    scope.launch {
                        container.preferencesStore.setChatModel(
                            ChatLogic.CHAT_MODEL
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                ChoiceRow(
                    label = ChatLogic.CHAT_MODEL_OPTIONAL +
                        " · Optional",
                    selected = prefs?.chatModel ==
                        ChatLogic.CHAT_MODEL_OPTIONAL
                ) {
                    scope.launch {
                        container.preferencesStore.setChatModel(
                            ChatLogic.CHAT_MODEL_OPTIONAL
                        )
                    }
                }
            }

            }
            if (category == SettingsCategory.GEMINI_VOICE) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Voice Preset") {
                LiveProtocol.VOICE_PRESETS.forEach { voice ->
                    ChoiceRow(
                        label = voice,
                        selected = prefs?.voicePreset == voice
                    ) {
                        scope.launch {
                            container.preferencesStore
                                .setVoicePreset(voice)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }

            }
            if (category == SettingsCategory.GEMINI_VOICE) {
            Spacer(Modifier.height(16.dp))
            // Live Vision frame rate (v1.5.21): moved here
            // from the Camera screen. UI-only preference
            // (CameraFpsPreference); Camera reads it on open.
            SectionCard("Live Vision Frame Rate") {
                Text(
                    "Camera tab se Nova ko frame kitni tez " +
                        "bheje. Zyada FPS = zyada data/battery.",
                    color = palette.textSecondary, fontSize = 14.sp
                )
                Spacer(Modifier.height(12.dp))
                var cameraFps by remember {
                    mutableStateOf(
                        com.shadow.agent.ui.common
                            .CameraFpsPreference.load(context)
                    )
                }
                com.shadow.agent.ui.common.CameraFpsPreference
                    .OPTIONS.forEach { option ->
                        ChoiceRow(
                            label = "$option FPS",
                            selected = cameraFps == option
                        ) {
                            cameraFps = option
                            com.shadow.agent.ui.common
                                .CameraFpsPreference
                                .save(context, option)
                        }
                        Spacer(Modifier.height(6.dp))
                    }
            }

            }
            if (category == SettingsCategory.ACCESSIBILITY_HEALTH) {
            SectionCard("System Health") {
                Text(
                    accessibilityHealth.statusText(),
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Battery whitelist: " +
                        if (batteryWhitelisted) {
                            "on hai (Nova background me zinda " +
                                "rahega)"
                        } else {
                            "off hai — OEM battery saver Nova ko " +
                                "band kar sakta hai"
                        },
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    com.shadow.agent.accessibility
                                        .AccessibilityHealthChecker
                                        .accessibilitySettingsIntent()
                                )
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            "Accessibility Settings",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    TextButton(onClick = { healthTick++ }) {
                        Text(
                            "Dobara Check",
                            color = palette.textSecondary
                        )
                    }
                }
                if (!batteryWhitelisted) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(
                                com.shadow.agent.accessibility
                                    .AccessibilityHealthChecker
                                    .batteryWhitelistIntent(context)
                            )
                        }
                    }) {
                        Text(
                            "Battery Whitelist On Karo",
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            }
            if (category == SettingsCategory.ACCESSIBILITY_HEALTH) {
            SectionCard("Permissions") {
                // Full checklist: live Granted/Required/Optional
                // badges and the grant action for every row.
                Text(
                    "Permission Checklist kholo ›",
                    color = palette.accent,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable {
                        onOpenPermissions()
                    }
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Microphone, Notifications, Overlay, " +
                        "Accessibility aur optional permissions — " +
                        "sab ek jagah, live status ke saath.",
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Spacer(Modifier.height(10.dp))
                PermissionRow("Microphone", micGranted)
                PermissionRow("Notifications", notifGranted)
                PermissionRow("Accessibility Control", accessibilityOn)
                PermissionRow(
                    "Bluetooth Earbuds (optional)",
                    btGranted
                )
                if (!btGranted &&
                    Build.VERSION.SDK_INT >= 31
                ) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Earbuds ke liye Bluetooth on karo (optional)",
                        color = palette.accent,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable {
                            btPermissionLauncher.launch(
                                Manifest.permission
                                    .BLUETOOTH_CONNECT
                            )
                        }
                    )
                }
                PermissionRow(
                    "Notification Reader (optional)",
                    com.shadow.agent.superassistant
                        .NovaNotificationService.isEnabled(context)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Notification access on karo (optional)",
                    color = palette.accent,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable {
                        runCatching {
                            context.startActivity(
                                android.content.Intent(
                                    "android.settings." +
                                        "ACTION_NOTIFICATION_" +
                                        "LISTENER_SETTINGS"
                                )
                            )
                        }
                    }
                )
                if (!accessibilityOn) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Accessibility on karo",
                        color = palette.accent,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable {
                            openAccessibilitySettings(context)
                        }
                    )
                }
            }


            }
            if (category == SettingsCategory.WAKE_AUDIO) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Voice & Launch") {
                Text(
                    "Nova ko Default Assistant banao (optional)",
                    color = palette.accent,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable {
                        runCatching {
                            context.startActivity(
                                android.content.Intent(
                                    android.provider.Settings
                                        .ACTION_VOICE_INPUT_SETTINGS
                                )
                            )
                        }.onFailure {
                            runCatching {
                                context.startActivity(
                                    android.content.Intent(
                                        android.provider.Settings
                                            .ACTION_SETTINGS
                                    )
                                )
                            }
                        }
                    }
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Phir power button hold / home long-press se " +
                        "kisi bhi app ke upar Nova khulega. Quick " +
                        "Settings me 'Ask Nova' tile bhi add kar " +
                        "sakte ho.",
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "\"Hey Nova\" wake word",
                            color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            wakeStatus.reason,
                            color = palette.textSecondary,
                            fontSize = 13.sp
                        )
                    }
                    Switch(
                        checked = prefs?.wakeWordOptIn ?: false,
                        onCheckedChange = { enabled ->
                            if (enabled && !wakeMicGranted) {
                                // Permission first; launcher
                                // callback enables + starts.
                                wakeMicLauncher.launch(
                                    Manifest.permission.RECORD_AUDIO
                                )
                            } else if (enabled) {
                                scope.launch {
                                    container.preferencesStore
                                        .setWakeWordOptIn(true)
                                    com.shadow.agent.invocation
                                        .NovaWakeWordService
                                        .start(
                                            context,
                                            userInitiated = true
                                        )
                                }
                                // Notification permission +
                                // battery-whitelist prompt are
                                // part of opting in (v1.5.24).
                                afterWakeOptIn()
                            } else {
                                // Toggle OFF during a test
                                // (v1.5.24, bug #9): stop the
                                // meter and clear testMode
                                // immediately, then persist
                                // opt-out and stop the FGS.
                                stopWakeTest(false)
                                showWakeBatteryPrompt = false
                                scope.launch {
                                    container.preferencesStore
                                        .setWakeWordOptIn(false)
                                    com.shadow.agent.invocation
                                        .NovaWakeWordService
                                        .stop(context)
                                }
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = palette.onAccent,
                            checkedTrackColor = palette.accent
                        )
                    )
                }

                // Failure/pause reason pill (v1.5.24): shown
                // only when opted-in wake word is not actually
                // listening, with the exact reason.
                wakeStatus.failureReasonPill(
                    prefs?.wakeWordOptIn == true
                )?.let { pill ->
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(
                                palette.accent.copy(alpha = 0.18f)
                            )
                            .padding(
                                horizontal = 10.dp,
                                vertical = 4.dp
                            )
                    ) {
                        Text(
                            pill, color = palette.accent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                // Battery whitelist (v1.5.24, bug #4): prompt
                // dialog at opt-in + a persistent inline row
                // while opted in and not whitelisted, so an
                // OEM saver killing the FGS is explainable.
                if (showWakeBatteryPrompt &&
                    !batteryWhitelisted
                ) {
                    AlertDialog(
                        onDismissRequest = {
                            showWakeBatteryPrompt = false
                        },
                        title = {
                            Text("Battery whitelist on karo?")
                        },
                        text = {
                            Text(
                                "Wake word background me sunta " +
                                    "hai. Battery whitelist off " +
                                    "raha to phone ka battery " +
                                    "saver Nova ko band kar " +
                                    "sakta hai aur 'Hey Nova' " +
                                    "kaam nahi karega."
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showWakeBatteryPrompt = false
                                runCatching {
                                    context.startActivity(
                                        com.shadow.agent
                                            .accessibility
                                            .AccessibilityHealthChecker
                                            .batteryWhitelistIntent(
                                                context
                                            )
                                    )
                                }.onFailure {
                                    runCatching {
                                        context.startActivity(
                                            com.shadow.agent
                                                .accessibility
                                                .AccessibilityHealthChecker
                                                .batterySettingsIntent()
                                        )
                                    }
                                }
                            }) {
                                Text("Whitelist karo")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                showWakeBatteryPrompt = false
                            }) {
                                Text("Baad me")
                            }
                        }
                    )
                }
                if (prefs?.wakeWordOptIn == true &&
                    !batteryWhitelisted
                ) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Battery whitelist off hai — phone " +
                            "Nova ko background me band kar " +
                            "sakta hai.",
                        color = palette.accent, fontSize = 13.sp
                    )
                    TextButton(onClick = {
                        showWakeBatteryPrompt = true
                    }) {
                        Text(
                            "Battery Whitelist On Karo",
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    "Soft Voice Boost",
                    color = palette.textPrimary,
                    fontWeight = FontWeight.SemiBold, fontSize = 13.sp
                )
                Text(
                    "Dheemi ya door se boli gayi \"Hey Nova\" ke " +
                        "liye. Boost room ke shor se upar nahi " +
                        "jayega — fan/TV ki awaaz wake nahi karegi.",
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Spacer(Modifier.height(8.dp))
                SoftVoiceBoost.entries.forEach { preset ->
                    ChoiceRow(
                        label = when (preset) {
                            SoftVoiceBoost.OFF ->
                                "Off — normal awaaz"
                            SoftVoiceBoost.SOFT ->
                                "Soft (default) — dheemi awaaz"
                            SoftVoiceBoost.EXTRA_SOFT ->
                                "Extra Soft — whisper / door se"
                        },
                        selected = (prefs?.softVoiceBoost
                            ?: SoftVoiceBoost.DEFAULT) == preset
                    ) {
                        // Live test meter follows at once; the
                        // running wake service picks the saved
                        // preset up from preferences itself.
                        wakeTestEngine.value?.softVoiceBoost = preset
                        scope.launch {
                            container.preferencesStore
                                .setSoftVoiceBoost(preset)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }

                Spacer(Modifier.height(10.dp))
                Text(
                    "Wake word test (sirf ye screen khuli ho tab)",
                    color = palette.textPrimary,
                    fontWeight = FontWeight.SemiBold, fontSize = 13.sp
                )
                // Wake sensitivity (v1.5.26): 3 plain levels
                // instead of a numeric slider. The stored
                // float threshold is unchanged underneath
                // (PreferencesStore.setWakeThreshold); the
                // selected level is the nearest to it.
                Text(
                    "Wake Sensitivity",
                    color = palette.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                Text(
                    "Kam sensitivity = galat wake kam, " +
                        "zyada = dheemi awaaz bhi sunegi.",
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Spacer(Modifier.height(8.dp))
                WakeSensitivity.entries.forEach { level ->
                    ChoiceRow(
                        label = level.label,
                        selected = WakeSensitivity.nearest(
                            effectiveWakeThreshold
                        ) == level
                    ) {
                        wakeThresholdDraft = level.threshold
                        wakeTestEngine.value?.threshold =
                            level.threshold
                        scope.launch {
                            container.preferencesStore
                                .setWakeThreshold(
                                    level.threshold
                                )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Spacer(Modifier.height(6.dp))
                // Live test indicator (v1.5.26): one plain
                // status + one level bar. Raw RMS / energy /
                // gate numbers live in diagnostics below.
                Text(
                    when {
                        wakeTriggered -> "Detected!"
                        wakeTestRunning ->
                            "Listening... \"Hey Nova\" bolo"
                        else ->
                            "Test band hai — shuru karke " +
                                "\"Hey Nova\" bolo"
                    },
                    color = if (wakeTriggered) {
                        ShadowOfflineGreen
                    } else {
                        palette.textSecondary
                    },
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = {
                        wakeTestScore.coerceIn(0f, 1f)
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                if (wakeStatus.inferenceErrors > 0) {
                    Text(
                        "Inference errors: " +
                            wakeStatus.inferenceErrors +
                            " (" +
                            (wakeStatus.lastInferenceError
                                ?: "unknown") + ")",
                        color = palette.accent, fontSize = 13.sp
                    )
                }
                wakeTestMessage?.let { msg ->
                    Text(msg, color = palette.accent, fontSize = 13.sp)
                }
                Button(onClick = {
                    if (wakeTestRunning) {
                        stopWakeTest(resumeService = true)
                        wakeTestMessage = null
                    } else if (!wakeMicGranted) {
                        // Test-only launcher: never opts in /
                        // starts the FGS (v1.5.24, bug #14).
                        wakeTestMicLauncher.launch(
                            Manifest.permission.RECORD_AUDIO
                        )
                    } else {
                        com.shadow.agent.invocation
                            .NovaWakeWordService.pauseForTest()
                        wakeTestPeak = 0f
                        wakeTestRms = 0f
                        wakeTestNormalizedEnergy = 0f
                        wakeTestScore = 0f
                        wakeTriggered = false
                        val engine = com.shadow.agent.invocation
                            .NovaWakeWordEngine(
                                context.applicationContext,
                                onLevel = { level ->
                                    wakeTestRms = level.rms
                                    wakeTestNormalizedEnergy =
                                        level.normalizedEnergy
                                    wakeTestScore = level.score
                                    if (level.score >
                                        wakeTestPeak
                                    ) {
                                        wakeTestPeak = level.score
                                    }
                                    wakeGateOpen = level.gateOpen
                                    wakeGateFrames =
                                        level.gateFrames
                                    wakeGateRequired =
                                        level.gateRequiredFrames
                                    if (level.triggered) {
                                        wakeTriggered = true
                                    }
                                }
                            ) {
                                // Test meter only: trailing PCM
                                // is discarded, never sent.
                                wakeTriggered = true
                                wakeTestMessage =
                                    "Wake word suna gaya!"
                            }
                        engine.threshold = effectiveWakeThreshold
                        engine.softVoiceBoost =
                            prefs?.softVoiceBoost
                                ?: SoftVoiceBoost.DEFAULT
                        wakeTestEngine.value = engine
                        val result = runCatching {
                            engine.start(
                                listeningModeOn = true,
                                environment = com.shadow.agent
                                    .invocation.InvocationLogic
                                    .WakeEnvironment(
                                        userOptIn = true,
                                        modelBundled = true,
                                        batteryPercent = 100,
                                        charging = true,
                                        batterySaverOn = false,
                                        inCall = false,
                                        screenOn = true
                                    )
                            )
                        }.getOrNull()
                        if (result == com.shadow.agent.invocation
                                .NovaWakeWordEngine
                                .StartResult.STARTED
                        ) {
                            wakeTestRunning = true
                            wakeTestMessage =
                                "Test chal raha hai — \"Hey Nova\" bolo"
                            com.shadow.agent.invocation
                                .WakeWordRuntime.update {
                                    com.shadow.agent.invocation
                                        .WakeWordRuntime
                                        .resetForStart(it)
                                        .copy(testMode = true)
                                }
                        } else {
                            // Test start failure clears every
                            // test latch on the Settings side
                            // (v1.5.24, bug #9): no stale
                            // testMode/levels, engine dropped.
                            wakeTestMessage = if (result == null) {
                                "Test start fail ho gaya."
                            } else {
                                com.shadow.agent.invocation
                                    .WakeWordRuntime.reasonFor(
                                        result,
                                        engine.lastDecision,
                                        engine.lastFailureDetail
                                    )
                            }
                            engine.destroy()
                            wakeTestEngine.value = null
                            wakeTestRunning = false
                            wakeGateOpen = false
                            wakeGateFrames = 0
                            com.shadow.agent.invocation
                                .WakeWordRuntime.update {
                                    it.copy(
                                        testMode = false,
                                        rms = 0f, confidence = 0f,
                                        normalizedEnergy = 0f,
                                        gateOpen = false,
                                        gateFrames = 0
                                    )
                                }
                            // pauseForTest() already ran, so
                            // the lease is held even though
                            // the test never started: always
                            // undo it (v1.5.24), resuming
                            // only when wake is opted in.
                            when (com.shadow.agent.invocation
                                .WakeTestPauseLogic
                                .afterTestAction(
                                    testPauseHeld = true,
                                    wakeOptedIn =
                                        prefs?.wakeWordOptIn ==
                                            true
                                )
                            ) {
                                com.shadow.agent.invocation
                                    .WakeTestPauseLogic
                                    .AfterTestAction
                                    .RESUME_SERVICE ->
                                    com.shadow.agent
                                        .invocation
                                        .NovaWakeWordService
                                        .resumeAfterTest(context)
                                com.shadow.agent.invocation
                                    .WakeTestPauseLogic
                                    .AfterTestAction
                                    .CLEAR_ONLY ->
                                    com.shadow.agent
                                        .invocation
                                        .NovaWakeWordService
                                        .clearTestPause()
                                com.shadow.agent.invocation
                                    .WakeTestPauseLogic
                                    .AfterTestAction.NONE ->
                                    Unit
                            }
                        }
                    }
                }) {
                    Text(
                        if (wakeTestRunning) "Test band karo"
                        else "Wake word test shuru karo"
                    )
                }
                Spacer(Modifier.height(14.dp))
                // Wake Word & Audio diagnostics (v1.5.22):
                // live WakeWordRuntime state, zero mock. RMS /
                // score come from the running service, or the
                // test meter while it owns the mic.
                Text(
                    "Wake Word & Audio diagnostics",
                    color = palette.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(6.dp))
                val diagRms = if (wakeTestRunning) {
                    wakeTestRms
                } else {
                    wakeStatus.liveRms
                }
                val diagScore = if (wakeTestRunning) {
                    wakeTestScore
                } else {
                    wakeStatus.liveScore
                }
                // Honest states (v1.5.24): while the test
                // meter owns the mic, say so instead of
                // showing the paused service as if it were
                // the thing capturing.
                Text(
                    "Service: " + if (wakeTestRunning) {
                        "TEST (service pause hai)"
                    } else {
                        wakeStatus.serviceState.name
                    },
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Text(
                    "Mic Capture: " + if (wakeTestRunning) {
                        "ACTIVE(test meter)"
                    } else {
                        wakeStatus.micCaptureText
                    },
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Text(
                    "Engine: " + if (wakeTestRunning) {
                        "TEST LISTENING"
                    } else {
                        wakeStatus.engineStateText
                    },
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Text(
                    wakeStatus.heartbeatText(
                        if (wakeHeartbeatTick > 0L) {
                            wakeHeartbeatTick
                        } else {
                            System.currentTimeMillis()
                        }
                    ),
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Text(
                    "Model: " + wakeStatus.modelState.name,
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Text(
                    "Live RMS: " +
                        String.format("%.3f", diagRms),
                    color = palette.textSecondary, fontSize = 13.sp
                )
                LinearProgressIndicator(
                    progress = {
                        (diagRms * 4f).coerceIn(0f, 1f)
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Live Wake Score: " +
                        String.format("%.2f", diagScore) +
                        " / Threshold " + String.format(
                            "%.2f", effectiveWakeThreshold
                        ),
                    color = palette.textSecondary, fontSize = 13.sp
                )
                LinearProgressIndicator(
                    progress = { diagScore.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Peak confidence: " + String.format(
                        "%.2f",
                        if (wakeTestRunning) {
                            wakeTestPeak
                        } else {
                            wakeStatus.peakConfidence
                        }
                    ),
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Text(
                    "Last Error: " +
                        (wakeStatus.lastError ?: "none"),
                    color = if (wakeStatus.lastError != null) {
                        palette.accent
                    } else {
                        palette.textSecondary
                    },
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(8.dp))
                Button(onClick = {
                    if (wakeTestRunning) {
                        wakeTestMessage =
                            "Pehle test band karo, phir restart"
                    } else if (prefs?.wakeWordOptIn == true) {
                        // Reset peak/lastError so the new run's
                        // diagnostics start clean (v1.5.24);
                        // listening() resets again on start.
                        com.shadow.agent.invocation
                            .WakeWordRuntime.update {
                                com.shadow.agent.invocation
                                    .WakeWordRuntime
                                    .resetForStart(it)
                            }
                        com.shadow.agent.invocation
                            .NovaWakeWordService
                            .restart(context)
                    } else {
                        wakeTestMessage =
                            "Pehle wake word ON karo, phir restart"
                    }
                }) {
                    Text("Restart Wake Word Service")
                }
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Hardware Echo & Noise Cancellation",
                            color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            com.shadow.agent.live
                                .AudioPreProcessorLogic.statusText(
                                    userEnabled = prefs
                                        ?.audioPreProcessingEnabled
                                        ?: true,
                                    echoCancelerAvailable =
                                        com.shadow.agent.live
                                            .AudioPreProcessorController
                                            .hardwareEchoCancelerAvailable(),
                                    noiseSuppressorAvailable =
                                        com.shadow.agent.live
                                            .AudioPreProcessorController
                                            .hardwareNoiseSuppressorAvailable()
                                ),
                            color = palette.textSecondary,
                            fontSize = 13.sp
                        )
                    }
                    Switch(
                        checked = prefs
                            ?.audioPreProcessingEnabled ?: true,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                container.preferencesStore
                                    .setAudioPreProcessingEnabled(
                                        enabled
                                    )
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = palette.onAccent,
                            checkedTrackColor = palette.accent
                        )
                    )
                }
            }

            }
            if (category == SettingsCategory.LOCK_SECURITY) {
            Spacer(Modifier.height(16.dp))
            SectionCard("SafetyGate") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Strict mode", color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Payment, OTP aur delete jaise actions " +
                                "hamesha confirm/block.",
                            color = palette.textSecondary, fontSize = 13.sp
                        )
                    }
                    Switch(
                        checked = prefs?.safetyStrictMode ?: true,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                container.preferencesStore
                                    .setSafetyStrictMode(enabled)
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = palette.onAccent,
                            checkedTrackColor = palette.accent
                        )
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    "Recent decisions", color = palette.textPrimary,
                    fontWeight = FontWeight.SemiBold, fontSize = 14.sp
                )
                Spacer(Modifier.height(6.dp))
                if (safetyLog.isEmpty()) {
                    Text(
                        "Abhi koi tool decision nahi hua.",
                        color = palette.textSecondary, fontSize = 13.sp
                    )
                } else {
                    safetyLog.take(15).forEach { entry ->
                        Text(
                            entry, color = palette.textSecondary,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }
                }
            }


            }
            if (category == SettingsCategory.PERSONA_GF) {
            PersonaSettingsSection(container)
            Spacer(Modifier.height(16.dp))
            }
            if (category == SettingsCategory.ADMIN_UPDATES_ABOUT) {
            Spacer(Modifier.height(16.dp))
            SectionCard("App Updates") {
                Text(
                    "Current Version: v" +
                        container.appUpdateManager.currentVersionName,
                    color = palette.textPrimary, fontSize = 14.sp
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Release Channel: " + UpdateLogic.CHANNEL,
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Last Checked: " + if (
                        updateState.lastCheckedAtMs > 0
                    ) {
                        SimpleDateFormat(
                            "d MMM, h:mm a", Locale.getDefault()
                        ).format(Date(updateState.lastCheckedAtMs))
                    } else {
                        "Never"
                    },
                    color = palette.textSecondary, fontSize = 13.sp
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    when (updateState.state) {
                        UpdateState.CHECKING -> "Checking..."
                        UpdateState.UP_TO_DATE ->
                            "Nova up to date hai ✓"
                        UpdateState.AVAILABLE ->
                            "Update v" +
                                (updateState.release?.versionName ?: "") +
                                " available hai"
                        UpdateState.DOWNLOADING -> "Downloading..."
                        UpdateState.VERIFYING -> "Verifying..."
                        UpdateState.READY_TO_INSTALL ->
                            "Update ready hai — install karo"
                        UpdateState.ERROR ->
                            updateState.error ?: "Update check failed"
                        UpdateState.IDLE -> "Auto-check har 6 ghante"
                    },
                    color = if (updateState.state ==
                        UpdateState.UP_TO_DATE
                    ) ShadowOfflineGreen else palette.accent,
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = {
                            container.appUpdateManager.checkManually()
                        },
                        enabled = updateState.state !=
                            UpdateState.CHECKING &&
                            updateState.state !=
                            UpdateState.DOWNLOADING,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            if (updateState.state ==
                                UpdateState.CHECKING
                            ) "Checking..." else "Check for Updates",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (updateState.release != null &&
                        (updateState.state == UpdateState.AVAILABLE ||
                            updateState.state ==
                            UpdateState.READY_TO_INSTALL ||
                            updateState.state == UpdateState.ERROR)
                    ) {
                        TextButton(onClick = { updateSheetOpen = true }) {
                            Text(
                                "View Update", color = palette.accent,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            }
            if (category == SettingsCategory.ADMIN_UPDATES_ABOUT) {
            SectionCard("Admin Sync") {
                Text(
                    when {
                        adminSyncState.syncing ->
                            "Sync ho raha hai..."
                        adminSyncState.lastError != null ->
                            "Last sync fail: " +
                                adminSyncState.lastError
                        adminSyncState.lastSyncAtMs > 0L ->
                            "Last sync: " +
                                SimpleDateFormat(
                                    "dd MMM, hh:mm a", Locale.US
                                ).format(
                                    Date(adminSyncState.lastSyncAtMs)
                                )
                        else -> "Abhi tak sync nahi hua."
                    },
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Models catalog: " +
                        "${adminSyncState.catalog.size}, " +
                        "announcements: " +
                        "${adminSyncState.announcements.size}, " +
                        "safety rules v" +
                        "${adminSyncState.safetyRulesVersion} " +
                        "(${adminSyncState.safetyRuleCount})" +
                        if (adminSyncState.maintenanceMode) {
                            ", maintenance mode ON"
                        } else {
                            ""
                        },
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = {
                        container.adminSyncManager.syncNow()
                    },
                    enabled = !adminSyncState.syncing,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accent,
                        contentColor = palette.onAccent
                    ),
                    shape = RoundedCornerShape(50)
                ) {
                    Text(
                        if (adminSyncState.syncing) {
                            "Sync Ho Raha Hai..."
                        } else {
                            "Abhi Sync Karo"
                        },
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            }
            if (category == SettingsCategory.ADMIN_UPDATES_ABOUT) {
            Spacer(Modifier.height(16.dp))
            SectionCard("About") {
                Text(
                    "Nova by Dark Shadow",
                    color = palette.textPrimary,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Version ${BuildConfig.VERSION_NAME} " +
                        "(${BuildConfig.VERSION_CODE})",
                    color = palette.textSecondary,
                    fontSize = 14.sp
                )
                Text(
                    "Package ${BuildConfig.APPLICATION_ID}",
                    color = palette.textSecondary,
                    fontSize = 14.sp
                )
            }
            }
            if (category == SettingsCategory.ACCESSIBILITY_HEALTH) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Focus Insights") {
                Text(
                    "Opt-in: on karne par Nova sirf poochhne par " +
                        "aaj ke top apps aur screen time batata " +
                        "hai (get_focus_stats). Koi background " +
                        "tracking ya history save nahi hoti.",
                    color = palette.textSecondary, fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(8.dp))
                PermissionRow(
                    "Usage access",
                    granted = focusGranted
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement =
                        Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = {
                            com.shadow.agent.focus
                                .FocusStatsReader
                                .openUsageAccessSettings(context)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            if (focusGranted) {
                                "Usage Access Settings"
                            } else {
                                "Usage Access On Karo"
                            },
                            fontWeight = FontWeight.Bold
                        )
                    }
                    TextButton(
                        onClick = {
                            focusGranted = com.shadow.agent.focus
                                .FocusStatsReader
                                .hasUsageAccess(context)
                        }
                    ) {
                        Text(
                            "Refresh",
                            color = palette.textSecondary
                        )
                    }
                }
            }

            }
            if (category == SettingsCategory.ACCESSIBILITY_HEALTH) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Study Focus DND") {
                val dndHapticView = LocalView.current
                Text(
                    "Opt-in: Study Mode me sirf priority calls " +
                        "aur alarms bajenge (kabhi total " +
                        "silence nahi). Study khatm hote hi " +
                        "pehle wali notification setting exact " +
                        "wapas ho jayegi.",
                    color = palette.textSecondary, fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(8.dp))
                PermissionRow(
                    "Do Not Disturb access",
                    granted = dndPolicyGranted
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Study Mode me auto DND",
                            color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            if (dndPolicyGranted) {
                                "Access mil gaya hai."
                            } else {
                                "On karne par ek baar DND " +
                                    "access dena hoga."
                            },
                            color = palette.textSecondary,
                            fontSize = 13.sp
                        )
                    }
                    Switch(
                        checked = prefs?.studyDndOptIn ?: false,
                        onCheckedChange = { enabled ->
                            com.shadow.agent.core
                                .NovaHapticsController
                                .toggle(dndHapticView, enabled)
                            scope.launch {
                                container.preferencesStore
                                    .setStudyDndOptIn(enabled)
                                if (enabled &&
                                    !com.shadow.agent.focus
                                        .StudyDndManager
                                        .hasPolicyAccess(context)
                                ) {
                                    com.shadow.agent.focus
                                        .StudyDndManager
                                        .openPolicyAccessSettings(
                                            context
                                        )
                                    dndMessage =
                                        "Nova ko DND access do, " +
                                            "phir wapas aakar " +
                                            "Refresh dabao."
                                }
                                dndPolicyGranted =
                                    com.shadow.agent.focus
                                        .StudyDndManager
                                        .hasPolicyAccess(context)
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = palette.onAccent,
                            checkedTrackColor = palette.accent
                        )
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement =
                        Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = {
                            scope.launch {
                                dndMessage =
                                    container.setStudyDnd(true)
                                dndPolicyGranted =
                                    com.shadow.agent.focus
                                        .StudyDndManager
                                        .hasPolicyAccess(context)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            "Focus DND On",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    TextButton(
                        onClick = {
                            scope.launch {
                                dndMessage =
                                    container.setStudyDnd(false)
                            }
                        }
                    ) {
                        Text(
                            "Off / Restore",
                            color = palette.textSecondary
                        )
                    }
                    TextButton(
                        onClick = {
                            dndPolicyGranted =
                                com.shadow.agent.focus
                                    .StudyDndManager
                                    .hasPolicyAccess(context)
                        }
                    ) {
                        Text(
                            "Refresh",
                            color = palette.textSecondary
                        )
                    }
                }
                if (dndMessage != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        dndMessage!!,
                        color = palette.textSecondary,
                        fontSize = 13.sp
                    )
                }
            }

            }
            if (category == SettingsCategory.BRAIN_MEMORY) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Data & Backup") {
                Text(
                    "Study profile, flashcards, custom routines " +
                        "aur safe settings ka .novabak backup. " +
                        "API key, keystore secret, notification " +
                        "ya clipboard data kabhi backup me nahi " +
                        "jata. Koi storage permission nahi " +
                        "chahiye — file tum khud choose karte ho.",
                    color = palette.textSecondary, fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                if (backupMessage != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        backupMessage!!,
                        color = palette.textPrimary, fontSize = 14.sp
                    )
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    horizontalArrangement =
                        Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = {
                            backupExportLauncher.launch(
                                com.shadow.agent.backup
                                    .BackupLogic.FILE_NAME
                            )
                        },
                        enabled = !backupBusy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            "Export Backup",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    TextButton(
                        onClick = {
                            backupImportLauncher.launch(
                                arrayOf(
                                    com.shadow.agent.backup
                                        .BackupLogic.MIME_TYPE,
                                    "application/octet-stream",
                                    "*/*"
                                )
                            )
                        },
                        enabled = !backupBusy
                    ) {
                        Text(
                            "Restore Backup",
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            }
            if (category == SettingsCategory.GEMINI_VOICE) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Language & Voice") {
                Text(
                    "Nova ki app + jawab ki language. Phone ki " +
                        "system language nahi badlegi. Voice se " +
                        "bhi bol sakte ho: \"pure Hindi me baat " +
                        "karo\".",
                    color = palette.textSecondary, fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(12.dp))
                com.shadow.agent.language.NovaLanguage.entries
                    .forEach { language ->
                        ChoiceRow(
                            label = language.displayName,
                            selected = prefs?.novaLanguage ==
                                language
                        ) {
                            scope.launch {
                                container.applyLanguage(language)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
            }

            }
            if (category == SettingsCategory.ACCESSIBILITY_HEALTH) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Diagnostics") {
                Text(
                    "Crash log sirf is phone par rehta hai " +
                        "(last 3, secrets hatakar, 20 KB se " +
                        "kam). Koi cloud telemetry nahi. Abhi " +
                        crashCount + " crash saved hain.",
                    color = palette.textSecondary, fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                if (diagnosticsMessage != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        diagnosticsMessage!!,
                        color = palette.textPrimary, fontSize = 14.sp
                    )
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    horizontalArrangement =
                        Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = {
                            val log = com.shadow.agent
                                .diagnostics.CrashRing.read(context)
                            if (log.isBlank()) {
                                diagnosticsMessage =
                                    "Koi crash log nahi hai."
                            } else {
                                val clipboard = context
                                    .getSystemService(
                                        android.content.Context
                                            .CLIPBOARD_SERVICE
                                    ) as android.content
                                        .ClipboardManager
                                clipboard.setPrimaryClip(
                                    android.content.ClipData
                                        .newPlainText(
                                            "Nova crash log", log
                                        )
                                )
                                diagnosticsMessage =
                                    "Sanitized crash log copy " +
                                        "ho gaya."
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            "Copy Sanitized Crash Log",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    TextButton(
                        onClick = {
                            com.shadow.agent.diagnostics
                                .CrashRing.clear(context)
                            crashCount = 0
                            diagnosticsMessage =
                                "Crash logs clear ho gaye."
                        }
                    ) {
                        Text(
                            "Clear Crash Logs",
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            }
            if (category == SettingsCategory.APPEARANCE_CONTROLS) {
            Spacer(Modifier.height(16.dp))
            SectionCard("Cursor Style") {
                CursorTheme.entries.forEach { theme ->
                    ChoiceRow(
                        label = theme.displayName,
                        selected = prefs?.cursorTheme == theme.name
                    ) {
                        scope.launch {
                            container.preferencesStore
                                .setCursorTheme(theme.name)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
            }
            }
            Spacer(Modifier.height(28.dp))
        }
    }
    if (updateSheetOpen && updateState.release != null) {
        UpdateBottomSheet(
            manager = container.appUpdateManager,
            uiState = updateState,
            onDismiss = { updateSheetOpen = false }
        )
    }
    if (studyEditOpen) {
        StudyProfileEditDialog(
            initial = studyProfile,
            onDismiss = { studyEditOpen = false },
            onSave = { updated ->
                val saved = studyStore.save(updated)
                studyProfile = saved
                studyEditOpen = false
                if (container.geminiLiveClient.isStudyMode) {
                    container.geminiLiveClient
                        .reconnectWithMode(true, saved)
                }
            }
        )
    }
    if (studyResetConfirmOpen) {
        AlertDialog(
            onDismissRequest = { studyResetConfirmOpen = false },
            containerColor = palette.card,
            title = {
                Text(
                    "Study profile reset karein?",
                    color = palette.textPrimary
                )
            },
            text = {
                Text(
                    "Class, subjects, topic aur weak areas mit " +
                        "jayenge. Nova dobara poochh kar naya profile " +
                        "banayega.",
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    studyStore.reset()
                    studyProfile = null
                    studyResetConfirmOpen = false
                    if (container.geminiLiveClient.isStudyMode) {
                        container.geminiLiveClient
                            .reconnectWithMode(true, null)
                    }
                }) {
                    Text("Reset", color = palette.accent)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { studyResetConfirmOpen = false }
                ) {
                    Text("Cancel", color = palette.textSecondary)
                }
            }
        )
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    val palette = LocalShadowPalette.current
    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Text(
                title, color = palette.textPrimary, fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(14.dp))
            content()
        }
    }
}

@Composable
private fun ChoiceRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val palette = LocalShadowPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) palette.accent.copy(alpha = 0.16f)
                else palette.surfaceRaised
            )
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            label,
            color = if (selected) palette.textPrimary
            else palette.textSecondary,
            fontSize = 14.sp
        )
        if (selected) {
            Icon(
                Icons.Filled.Check, contentDescription = null,
                tint = palette.accent, modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun PermissionRow(label: String, granted: Boolean) {
    val palette = LocalShadowPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = palette.textPrimary, fontSize = 14.sp)
        Text(
            if (granted) "Verified ✓" else "Off",
            color = if (granted) ShadowOfflineGreen
            else palette.textSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun fieldColors(): androidx.compose.material3.TextFieldColors {
    val palette = LocalShadowPalette.current
    return OutlinedTextFieldDefaults.colors(
    focusedTextColor = palette.textPrimary,
    unfocusedTextColor = palette.textPrimary,
    focusedBorderColor = palette.accent,
    unfocusedBorderColor = palette.surfaceRaised,
    focusedLabelColor = palette.accent,
    unfocusedLabelColor = palette.textSecondary,
    cursorColor = palette.accent
)
}


/**
 * Wake sensitivity levels (v1.5.26), mapped onto the
 * existing stored float threshold. Balanced 0.55 is the
 * engine default (WakeWordConstants.THRESHOLD and
 * PreferencesStore.DEFAULT_WAKE_THRESHOLD); Low/High sit
 * symmetrically inside the engine's 0.30-0.90 range.
 * Lower threshold = more sensitive.
 */
internal enum class WakeSensitivity(
    val label: String,
    val threshold: Float
) {
    LOW("Low (Quiet Room)", 0.68f),
    BALANCED("Balanced (Default)", 0.55f),
    HIGH("High (Soft Voice)", 0.42f);

    companion object {
        /** Level nearest a stored threshold (NaN -> default). */
        fun nearest(stored: Float): WakeSensitivity {
            if (!stored.isFinite()) return BALANCED
            return entries.minByOrNull {
                kotlin.math.abs(it.threshold - stored)
            } ?: BALANCED
        }
    }
}

/**
 * Phone Lock status-card / toast text (v1.5.26). Masked
 * summary only: PIN length and pattern sequence are
 * never shown. Pattern dot count is shown only when the
 * caller honestly knows it (a save in this session);
 * LockCredentialStore exposes the type only, so after a
 * restart the count is unknown and omitted, never guessed
 * by reading the stored secret.
 */
internal object LockStatusLogic {

    fun summary(
        hasCredential: Boolean,
        typeName: String?,
        patternDotCount: Int? = null
    ): String = when {
        !hasCredential -> "No Lock Saved"
        typeName == "PIN" -> "PIN Saved (••••)"
        typeName == "PATTERN" ->
            if (patternDotCount != null &&
                patternDotCount in 4..9
            ) {
                "Pattern Saved ($patternDotCount dots)"
            } else {
                "Pattern Saved"
            }
        else -> "Lock Saved"
    }

    /** Exact save-confirmation toast, or null for clear. */
    fun savedToast(typeName: String?): String? =
        when (typeName) {
            "PIN" -> "PIN save ho gaya ✓"
            "PATTERN" -> "Pattern save ho gaya ✓"
            else -> null
        }
}
