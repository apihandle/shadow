package com.shadow.agent

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import com.shadow.agent.core.LaunchRoute
import com.shadow.agent.core.OnboardingLogic
import com.shadow.agent.core.PermissionLogic
import com.shadow.agent.ui.home.HomeScreen
import com.shadow.agent.ui.home.HomeTabState
import com.shadow.agent.ui.nav.NovaTab
import com.shadow.agent.ui.onboarding.OnboardingScreen
import com.shadow.agent.ui.onboarding.PermissionChecklistScreen
import com.shadow.agent.ui.onboarding.readPermissionChecklist
import com.shadow.agent.ui.settings.SettingsScreen
import com.shadow.agent.ui.splash.SplashScreen
import com.shadow.agent.ui.study.StudyScreen
import com.shadow.agent.ui.theme.AppearanceMode
import com.shadow.agent.ui.theme.LocalShadowPalette
import com.shadow.agent.ui.theme.ShadowTheme
import com.shadow.agent.ui.novaEdgeToEdgePadding
import com.shadow.agent.ui.theme.ThemeLogic
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private enum class RootScreen {
    SPLASH, ONBOARDING, PERMISSIONS, HOME, SETTINGS, STUDY
}

/**
 * Single-activity Compose host (v1.4.0): Splash -> smart routing ->
 * Onboarding (first launch) or Home; Settings and Study Mode overlay
 * Home. Appearance (Light default / Dark) is persisted and applied to
 * Home and Study.
 *
 * Onboarding and Settings still use the existing dark-styled colors
 * internally, so those two screens are pinned to the dark appearance
 * here; otherwise the light default would render their white text on
 * the light gradient. Recoloring them is a separate follow-up.
 */
class MainActivity : androidx.appcompat.app.AppCompatActivity() {

    // Wake auto-start single-flight (v1.5.24): onCreate +
    // onResume both call ensureWakeWordStarted; without this
    // guard two coroutines raced the prefs read and double-
    // started the FGS. Retry state is per-process and reset
    // on success.
    private val wakeAutoStartInFlight =
        java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var wakeAutoStartAttempts = 0
    @Volatile private var activityResumed = false
    @Volatile private var wakeNotificationPermissionAsked = false
    // Opt-in state at this process's first auto-start check:
    // prompts below fire only for pre-existing opt-in, so a
    // fresh Settings opt-in (which owns its own battery /
    // notification prompt) is never double-prompted on the
    // return-from-system-dialog onResume.
    @Volatile private var wakeOptInAtFirstCheck: Boolean? = null
    /** Last seen RECORD_AUDIO grant, for re-grant resume. */
    @Volatile private var lastMicGranted: Boolean? = null
    /**
     * No-API-key wake landing (v1.5.24): set from the
     * EXTRA_WAKE_NO_API_KEY intent extra, consumed by
     * ShadowRoot, which routes to Settings / API key entry.
     */
    private var wakeNoApiKeyPending by mutableStateOf(false)

    /**
     * POST_NOTIFICATIONS flow for wake (v1.5.24): without it
     * the FGS still runs but its honest listening/paused/
     * error notification (and the screen-off wake alert) is
     * hidden. Asked once per process, only when wake word is
     * actually opted in — never as a cold-start nag.
     */
    private val wakeNotificationPermissionLauncher =
        registerForActivityResult(
            androidx.activity.result.contract
                .ActivityResultContracts.RequestPermission()
        ) { granted ->
            android.util.Log.i(
                "NovaWakeWord",
                "POST_NOTIFICATIONS granted=$granted"
            )
            // Service state is unaffected either way; the
            // next auto-start refresh re-posts honestly.
            ensureWakeWordStarted()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as ShadowApplication).container
        // Study Focus DND startup recovery (v1.5.9): a dangling
        // snapshot means a previous session died mid-DND —
        // restore the user's exact prior filter. No-op otherwise.
        container.applicationScope.launch {
            container.studyDndManager.recoverOnStartup()
        }
        // 6h-throttled, non-blocking, silent offline.
        container.appUpdateManager.autoCheckOnLaunch()
        // AdminSync (v1.5.19): signed config/catalog/rules sync,
        // launch-throttled, silent offline.
        container.adminSyncManager.syncOnLaunch()
        // Hey Nova wake word: re-arm on app open (see
        // ensureWakeWordStarted; no Home-card dependency).
        ensureWakeWordStarted()
        handleWakeNoApiKeyIntent(intent)
        setContent {
            ShadowRoot(
                container = container,
                wakeNoApiKeyPending = wakeNoApiKeyPending,
                onWakeNoApiKeyHandled = {
                    wakeNoApiKeyPending = false
                }
            )
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeNoApiKeyIntent(intent)
    }

    /**
     * No-key wake (v1.5.24): explain WHY Nova opened here
     * instead of starting voice, and flag ShadowRoot to
     * route to the API key entry. The extra is consumed so
     * a recreate does not re-route/re-toast.
     */
    private fun handleWakeNoApiKeyIntent(
        intent: android.content.Intent?
    ) {
        val extra = com.shadow.agent.invocation
            .InvocationLogic.EXTRA_WAKE_NO_API_KEY
        if (intent?.getBooleanExtra(extra, false) != true) {
            return
        }
        intent.removeExtra(extra)
        wakeNoApiKeyPending = true
        android.widget.Toast.makeText(
            this,
            com.shadow.agent.invocation.InvocationLogic
                .NO_API_KEY_WAKE_EXPLANATION,
            android.widget.Toast.LENGTH_LONG
        ).show()
    }

    override fun onStart() {
        super.onStart()
        // Overlay hard guard (v1.5.26): started/visible counts
        // as foreground. Android pauses MainActivity before
        // creating a translucent overlay activity over it, so
        // the onResume/onPause flag alone read false in
        // NovaAssistActivity.onCreate and the dark Mini Orb
        // sheet could cover Nova herself. onStop (background,
        // opaque cover, screen off) is what clears this.
        com.shadow.agent.overlay.OverlayVisibility
            .setMainActivityStarted(true)
        // Privacy shield (v1.5.10): Android 15 screen-recording
        // detection, registered foreground-only; the guard
        // inspects the synchronous initial state so a recorder
        // started before Nova foregrounded is caught at once.
        com.shadow.agent.security.ScreenRecordingGuard
            .register(this)
    }

    override fun onStop() {
        com.shadow.agent.overlay.OverlayVisibility
            .setMainActivityStarted(false)
        com.shadow.agent.security.ScreenRecordingGuard
            .unregister(this)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        // v1.5.18/v1.5.26: external overlay sheet must never
        // show over Nova herself (stack/loop); in-app UI owns
        // it here. Resumed OR started/visible is foreground
        // (see onStart), so an overlay launch pausing us
        // first cannot slip the dark sheet over Nova.
        com.shadow.agent.overlay.OverlayVisibility
            .setMainActivityForeground(true)
        // Mic re-grant resume (v1.5.24): revoking
        // RECORD_AUDIO stops the wake service; granting it
        // back in system Settings must resume opted-in
        // wake on return, not wait for a cold start.
        val micGrantedNow = androidx.core.content
            .ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager
                .PERMISSION_GRANTED
        if (lastMicGranted == false && micGrantedNow) {
            com.shadow.agent.ui.onboarding
                .resumeWakeAfterMicRegrant(
                    this, wasGranted = false
                )
        }
        lastMicGranted = micGrantedNow
        // Wake word (v1.5.22): auto-start on EVERY foreground
        // return when enabled + RECORD_AUDIO granted. This
        // lives in MainActivity, not Home: the v1.5.21 Home
        // Voice-card removal must not affect wake listening.
        // This starts ONLY the wake-word service, never a
        // Live session (v1.5.26 audit): Live starts on a mic
        // tap or a verified "Hey Nova" dispatch, not on
        // launch/resume.
        ensureWakeWordStarted()
        // Foreground host for BiometricPrompt (v1.5.6 Tier-2 gate).
        com.shadow.agent.security.BiometricGate.register(this)
        // Semantic haptics (v1.5.12): decor view for view-less
        // cues (Emergency Stop) while Nova is on screen.
        com.shadow.agent.core.NovaHapticsController
            .registerForegroundView(window.decorView)
    }

    /**
     * Wake auto-start (v1.5.22, hardened v1.5.24): foreground
     * context, so the microphone FGS start is legal. Decision
     * is the pure
     * [com.shadow.agent.invocation.WakeAutoStartLogic]:
     * enabled + RECORD_AUDIO granted + no persisted Stop
     * latch -> start; enabled without mic permission
     * publishes the exact diagnostic instead of dying
     * silently. Single-flight across onCreate/onResume, with
     * a bounded foreground retry if the start is refused
     * transiently; also drives the wake notification-
     * permission request and the throttled battery-whitelist
     * / full-screen-intent prompts at opt-in.
     */
    private fun ensureWakeWordStarted() {
        if (!wakeAutoStartInFlight.compareAndSet(false, true)) {
            return
        }
        val container = (application as ShadowApplication).container
        container.applicationScope.launch {
            try {
                val prefs = container.preferencesStore
                    .preferences.first()
                if (wakeOptInAtFirstCheck == null) {
                    wakeOptInAtFirstCheck = prefs.wakeWordOptIn
                }
                val micGranted = androidx.core.content
                    .ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        android.Manifest.permission.RECORD_AUDIO
                    ) == android.content.pm.PackageManager
                        .PERMISSION_GRANTED
                when (com.shadow.agent.invocation
                    .WakeAutoStartLogic.decide(
                        wakeWordEnabled = prefs.wakeWordOptIn,
                        recordAudioGranted = micGranted,
                        // Persisted latch (v1.5.24): survives
                        // process death, unlike the old
                        // in-memory flag.
                        stopOptOutLatched = com.shadow.agent
                            .invocation.NovaWakeWordService
                            .isStopLatched(this@MainActivity)
                    )
                ) {
                    com.shadow.agent.invocation
                        .WakeAutoStartLogic.Decision.START -> {
                        val started = com.shadow.agent.invocation
                            .NovaWakeWordService
                            .start(this@MainActivity)
                        if (started) {
                            wakeAutoStartAttempts = 0
                            if (wakeOptInAtFirstCheck == true) {
                                maybeRequestWakeNotificationPermission()
                            }
                            // Battery whitelist / FSI grant,
                            // one throttled dialog at a time;
                            // only while actually resumed.
                            if (wakeOptInAtFirstCheck == true &&
                                activityResumed &&
                                !isFinishing && !isDestroyed
                            ) {
                                runOnUiThread {
                                    if (activityResumed) {
                                        com.shadow.agent
                                            .invocation
                                            .NovaWakeWordService
                                            .maybePromptWakePermissions(
                                                this@MainActivity
                                            )
                                    }
                                }
                            }
                        } else {
                            scheduleWakeAutoStartRetry(container)
                        }
                    }
                    com.shadow.agent.invocation
                        .WakeAutoStartLogic
                        .Decision.NO_MIC_PERMISSION ->
                        com.shadow.agent.invocation
                            .WakeWordRuntime.update {
                                com.shadow.agent.invocation
                                    .WakeWordRuntime.error(
                                        it,
                                        com.shadow.agent
                                            .invocation
                                            .WakeWordRuntime
                                            .reasonFor(
                                                com.shadow.agent
                                                    .invocation
                                                    .NovaWakeWordEngine
                                                    .StartResult
                                                    .NO_PERMISSION
                                            ),
                                        prefs.wakeThreshold
                                    )
                            }
                    else -> Unit // opted out / Stop latched
                }
            } finally {
                wakeAutoStartInFlight.set(false)
            }
        }
    }

    /**
     * Bounded foreground retry (v1.5.24) when the FGS start
     * is refused while Nova is open (transient OEM/mic-route
     * state). Stops retrying once backgrounded — the
     * service-side alarm retry owns that case — and never
     * retries past the shared backoff budget.
     */
    private fun scheduleWakeAutoStartRetry(
        container: AppContainer
    ) {
        val attempt = ++wakeAutoStartAttempts
        if (!com.shadow.agent.invocation.WakeRestartBackoff
                .shouldRetry(attempt)
        ) {
            android.util.Log.w(
                "NovaWakeWord",
                "auto-start retry exhausted"
            )
            return
        }
        container.applicationScope.launch {
            kotlinx.coroutines.delay(
                com.shadow.agent.invocation.WakeRestartBackoff
                    .delayForAttempt(attempt)
            )
            if (activityResumed && !isFinishing &&
                !isDestroyed
            ) {
                ensureWakeWordStarted()
            }
        }
    }

    /** One POST_NOTIFICATIONS ask per process, opt-in only. */
    private fun maybeRequestWakeNotificationPermission() {
        if (wakeNotificationPermissionAsked) return
        if (android.os.Build.VERSION.SDK_INT < 33) return
        if (androidx.core.content.ContextCompat
                .checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == android.content.pm.PackageManager
                    .PERMISSION_GRANTED
        ) {
            return
        }
        if (!activityResumed || isFinishing || isDestroyed) {
            return
        }
        wakeNotificationPermissionAsked = true
        runOnUiThread {
            if (activityResumed && !isFinishing &&
                !isDestroyed
            ) {
                runCatching {
                    wakeNotificationPermissionLauncher.launch(
                        android.Manifest.permission
                            .POST_NOTIFICATIONS
                    )
                }
            }
        }
    }

    override fun onPause() {
        activityResumed = false
        com.shadow.agent.overlay.OverlayVisibility
            .setMainActivityForeground(false)
        com.shadow.agent.core.NovaHapticsController
            .clearForegroundView(window.decorView)
        com.shadow.agent.security.BiometricGate.unregister(this)
        super.onPause()
    }
}

@Composable
private fun ShadowRoot(
    container: AppContainer,
    wakeNoApiKeyPending: Boolean = false,
    onWakeNoApiKeyHandled: () -> Unit = {}
) {
    val preferences by container.preferencesStore.preferences
        .collectAsState(initial = null)
    // Privacy shield banner state (v1.5.10).
    val recordingVisible by com.shadow.agent.security
        .ScreenRecordingState.isRecordingVisible.collectAsState()
    // Thermal throttler banner state (v1.5.11).
    val thermalTier by container.thermalGuard.tier
        .collectAsState()
    val thermalBanner = com.shadow.agent.core.ThermalLogic
        .policyFor(thermalTier).banner
    var screen by remember { mutableStateOf(RootScreen.SPLASH) }
    // Hoisted tab state (v1.5.22): Chat/Brain/Camera/Home
    // state lives at the root, so tab switches and
    // Settings/Study excursions no longer destroy it. The
    // selected tab also survives config change/process death
    // via rememberSaveable; attachment/turn content is
    // RAM-only by design and is not persisted.
    var savedTabName by rememberSaveable {
        mutableStateOf(NovaTab.HOME.name)
    }
    val homeTabState = remember {
        HomeTabState(NovaTab.fromName(savedTabName))
    }
    LaunchedEffect(homeTabState.tabState.value) {
        savedTabName = homeTabState.tabState.value.name
    }
    DisposableEffect(homeTabState) {
        onDispose { homeTabState.cancel() }
    }
    // Study-visit tracking for DND restore (v1.5.22): a visit
    // starts on entering Study and ends only on returning
    // Home — Study -> Settings keeps it active, Settings ->
    // Back/Home ends it and restores DND if the visit owns it.
    var studyVisitActive by remember { mutableStateOf(false) }
    var studyVisitOwnsDnd by remember { mutableStateOf(false) }
    // Permission checklist origin: null = mandatory first-open
    // showing (no back), HOME/SETTINGS = opened from there.
    var permissionsFrom by remember {
        mutableStateOf<RootScreen?>(null)
    }
    // No-key wake route (v1.5.24): land on Settings /
    // Gemini API & Voice once past splash; onboarding is
    // itself the key entry, so it is never skipped.
    var wakeKeyRoute by remember { mutableStateOf(false) }
    LaunchedEffect(wakeNoApiKeyPending, screen) {
        if (!wakeNoApiKeyPending) return@LaunchedEffect
        when (screen) {
            RootScreen.HOME, RootScreen.SETTINGS,
            RootScreen.STUDY -> {
                wakeKeyRoute = true
                screen = RootScreen.SETTINGS
                onWakeNoApiKeyHandled()
            }
            RootScreen.ONBOARDING,
            RootScreen.PERMISSIONS ->
                onWakeNoApiKeyHandled()
            RootScreen.SPLASH -> Unit // wait for routing
        }
    }
    val context = androidx.compose.ui.platform.LocalContext.current

    // Settings follows the selected app theme (v1.5.25:
    // it was forced DARK here, so Light Mode rendered
    // Home/Camera/Brain/Chat light but Settings dark).
    // Onboarding/permissions keep the dark look for now.
    val appearance = when (screen) {
        RootScreen.ONBOARDING, RootScreen.PERMISSIONS ->
            AppearanceMode.DARK
        else -> preferences?.appearanceMode ?: ThemeLogic.DEFAULT
    }

    // Central Study exit (v1.5.22): EVERY path back Home —
    // Study exit button, predictive back, rail Home, wake,
    // and Study -> Settings -> Back (which used to leak the
    // Study DND filter) — funnels through here. Normal mode
    // is restored when in Study mode; DND is restored only
    // when this Study visit actually turned it on, so a
    // manually-enabled DND is never switched off by leaving
    // Settings that was entered from Home.
    fun goHome() {
        val client = container.geminiLiveClient
        if (studyVisitActive && client.isStudyMode) {
            client.reconnectWithMode(
                false, client.currentStudyProfile
            )
        }
        if (com.shadow.agent.focus.StudyDndLogic
                .shouldRestoreOnStudyExit(
                    studyVisitActive = studyVisitActive,
                    visitOwnsDnd = studyVisitOwnsDnd
                )
        ) {
            container.applicationScope.launch {
                container.studyDndManager.disable()
            }
        }
        studyVisitActive = false
        studyVisitOwnsDnd = false
        wakeKeyRoute = false
        screen = RootScreen.HOME
    }

    fun enterStudy() {
        // Re-entering Study from Settings mid-visit (rail)
        // must keep DND ownership: the re-run enable will
        // report ALREADY_ON, which must not erase the fact
        // that this visit turned DND on.
        if (!studyVisitActive) {
            studyVisitActive = true
            studyVisitOwnsDnd = false
        }
        screen = RootScreen.STUDY
    }

    // Wake dispatch (v1.5.21): "Hey Nova" while Nova is
    // foreground routes to Home (service starts Live there,
    // no external overlay). Onboarding/permissions/splash are
    // never skipped by a wake.
    val currentScreen by rememberUpdatedState(screen)
    LaunchedEffect(container) {
        com.shadow.agent.invocation.WakeDispatch
            .homeLiveRequests.collect {
                if (currentScreen == RootScreen.HOME ||
                    currentScreen == RootScreen.SETTINGS ||
                    currentScreen == RootScreen.STUDY
                ) {
                    // Inner tab follows too (v1.5.22): wake
                    // from Camera/Brain/Chat or Settings
                    // lands on the Home tab, not back on
                    // whatever tab was open. Set here as
                    // well as in HomeScreen because the
                    // wake flow has no replay for a
                    // HomeScreen composed after the emit.
                    homeTabState.tabState.value =
                        com.shadow.agent.ui.nav.NovaNavLogic
                            .wakeTarget()
                    goHome()
                }
            }
    }

    ShadowTheme(
        appearance = appearance,
        dynamicColor = preferences?.dynamicColorEnabled ?: false
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(LocalShadowPalette.current.backgroundStart)
                // Edge-to-edge (v1.5.9): cutout + keyboard insets
                // at the root; per-screen system-bar padding
                // already covers status/nav bars.
                .novaEdgeToEdgePadding()
        ) {
          BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            // Adaptive layout (v1.5.12): NavigationRail on
            // medium/expanded width (tablet/foldable), compact
            // split-screen height collapses non-essential
            // banners so Mic Orb + chat / Study PDF stay
            // prioritised beside YouTube or a PDF viewer.
            val showRail = com.shadow.agent.ui.theme
                .AdaptiveLogic.useNavigationRail(
                    maxWidth.value.toInt()
                ) && screen != RootScreen.SPLASH &&
                screen != RootScreen.ONBOARDING &&
                screen != RootScreen.PERMISSIONS
            val compactHeight = com.shadow.agent.ui.theme
                .AdaptiveLogic.isCompactSplitScreen(
                    maxHeight.value.toInt()
                )
            Row(modifier = Modifier.fillMaxSize()) {
              if (showRail) {
                val palette = LocalShadowPalette.current
                NavigationRail(
                    containerColor = palette.card,
                    contentColor = palette.textPrimary
                ) {
                    NavigationRailItem(
                        selected = screen == RootScreen.HOME,
                        onClick = { goHome() },
                        icon = {
                            Icon(
                                Icons.Filled.Home,
                                contentDescription = "Home"
                            )
                        },
                        label = { Text("Home") }
                    )
                    NavigationRailItem(
                        selected = screen == RootScreen.STUDY,
                        onClick = { enterStudy() },
                        icon = {
                            Icon(
                                Icons.Filled.School,
                                contentDescription = "Study"
                            )
                        },
                        label = { Text("Study") }
                    )
                    NavigationRailItem(
                        selected = screen == RootScreen.SETTINGS,
                        onClick = {
                            screen = RootScreen.SETTINGS
                        },
                        icon = {
                            Icon(
                                Icons.Filled.Settings,
                                contentDescription = "Settings"
                            )
                        },
                        label = { Text("Settings") }
                    )
                }
              }
              Box(modifier = Modifier.weight(1f).fillMaxSize()) {
            // Predictive back (v1.5.9): sub-screens return Home
            // with the Android 14+ gesture preview; API 26-33
            // falls back to a normal back press. Study exit also
            // restores normal mode + prior DND filter.
            PredictiveBackHandler(
                enabled = screen == RootScreen.SETTINGS ||
                    screen == RootScreen.STUDY ||
                    (screen == RootScreen.PERMISSIONS &&
                        permissionsFrom != null)
            ) { progress ->
                try {
                    progress.collect { }
                    if (screen == RootScreen.PERMISSIONS) {
                        screen = permissionsFrom ?: RootScreen.HOME
                    } else {
                        // Settings/Study back: central exit
                        // restores Study mode + owned DND.
                        goHome()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Gesture cancelled: stay on the sub-screen.
                    throw e
                }
            }
            when (screen) {
                RootScreen.SPLASH -> SplashScreen(
                    onFinished = {
                        screen = when (
                            OnboardingLogic.launchRoute(
                                preferences?.onboardingCompleted ?: false
                            )
                        ) {
                            LaunchRoute.ONBOARDING_API_KEY ->
                                RootScreen.ONBOARDING
                            // Mandatory permission checklist on
                            // first open (and after upgrade) until
                            // required permissions are granted or
                            // the user explicitly continues.
                            LaunchRoute.HOME -> if (
                                PermissionLogic.shouldShowChecklist(
                                    onboardingCompleted = true,
                                    checklistAcknowledged =
                                        preferences
                                            ?.permissionChecklistAcknowledged
                                            ?: false,
                                    requiredComplete =
                                        readPermissionChecklist(context)
                                            .requiredComplete
                                )
                            ) {
                                permissionsFrom = null
                                RootScreen.PERMISSIONS
                            } else {
                                RootScreen.HOME
                            }
                        }
                    }
                )
                RootScreen.ONBOARDING -> OnboardingScreen(
                    container = container,
                    onFinished = {
                        // Existing API-key/permissions flow first,
                        // then the full checklist unless every
                        // required permission is already granted.
                        if (readPermissionChecklist(context)
                                .requiredComplete
                        ) {
                            screen = RootScreen.HOME
                        } else {
                            permissionsFrom = null
                            screen = RootScreen.PERMISSIONS
                        }
                    }
                )
                RootScreen.PERMISSIONS -> PermissionChecklistScreen(
                    onContinue = {
                        container.applicationScope.launch {
                            container.preferencesStore
                                .setPermissionChecklistAcknowledged(true)
                        }
                        screen = permissionsFrom ?: RootScreen.HOME
                    },
                    onBack = permissionsFrom?.let { from ->
                        { screen = from }
                    }
                )
                RootScreen.HOME -> HomeScreen(
                    container = container,
                    onOpenSettings = { screen = RootScreen.SETTINGS },
                    onOpenApiKeySettings = {
                        screen = RootScreen.SETTINGS
                    },
                    onOpenStudy = { enterStudy() },
                    state = homeTabState,
                    onOpenPermissions = {
                        permissionsFrom = RootScreen.HOME
                        screen = RootScreen.PERMISSIONS
                    }
                )
                RootScreen.SETTINGS -> SettingsScreen(
                    container = container,
                    initialCategory = if (wakeKeyRoute) {
                        com.shadow.agent.ui.settings
                            .SettingsCategory.GEMINI_VOICE
                    } else {
                        null
                    },
                    onOpenPermissions = {
                        permissionsFrom = RootScreen.SETTINGS
                        screen = RootScreen.PERMISSIONS
                    },
                    onBack = {
                        // Settings can be reached from Study
                        // Mode (Add API Key); going Home ends
                        // the Study visit and restores normal
                        // mode + the DND filter it owns
                        // (v1.5.22: this path used to leak DND).
                        goHome()
                    }
                )
                RootScreen.STUDY -> StudyScreen(
                    container = container,
                    onExit = { goHome() },
                    onOpenApiKeySettings = {
                        // Visit stays active in Settings;
                        // Back from there ends it via goHome.
                        screen = RootScreen.SETTINGS
                    },
                    onStudyDndOwnership = { owns ->
                        if (com.shadow.agent.focus
                                .StudyDndLogic
                                .shouldRestoreLateEnable(
                                    studyVisitActive =
                                        studyVisitActive,
                                    visitOwnsDnd = owns
                                )
                        ) {
                            // Enable landed after the user
                            // already left Study: restore
                            // immediately, never leak.
                            container.applicationScope.launch {
                                container.studyDndManager
                                    .disable()
                            }
                        } else if (owns) {
                            // Only ever set ownership, never
                            // clear it here: re-entering Study
                            // mid-visit reports ALREADY_ON,
                            // which must not erase ownership
                            // from the first entry.
                            studyVisitOwnsDnd = true
                        }
                    }
                )
            }
            // Non-blocking banners: privacy (v1.5.10) while a
            // screen recording is visible, and thermal
            // lightweight mode (v1.5.11) while the phone is
            // warm. Neither blocks the screen underneath.
            // Compact split-screen height (v1.5.12): thermal
            // banner collapses away; the privacy recording
            // banner always stays.
            val visibleThermal =
                if (compactHeight) null else thermalBanner
            if (screen != RootScreen.SPLASH &&
                (recordingVisible || visibleThermal != null)
            ) {
                val palette = LocalShadowPalette.current
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    if (recordingVisible) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(palette.accent)
                                .padding(
                                    horizontal = 14.dp,
                                    vertical = 10.dp
                                )
                        ) {
                            Text(
                                com.shadow.agent.security
                                    .PrivacyShieldLogic
                                    .RECORDING_BANNER,
                                color = palette.onAccent,
                                fontSize = 13.sp
                            )
                        }
                    }
                    if (visibleThermal != null) {
                        if (recordingVisible) {
                            Spacer(Modifier.height(8.dp))
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(palette.accent)
                                .padding(
                                    horizontal = 14.dp,
                                    vertical = 10.dp
                                )
                        ) {
                            Text(
                                visibleThermal,
                                color = palette.onAccent,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }
              }
            }
          }
        }
    }
}
