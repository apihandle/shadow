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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.shadow.agent.core.LaunchRoute
import com.shadow.agent.core.OnboardingLogic
import com.shadow.agent.core.PermissionLogic
import com.shadow.agent.ui.home.HomeScreen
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
        // Hey Nova wake word (v1.5.13): re-arm on app open if
        // the user opted in (foreground start, guards re-checked
        // inside the service/engine).
        container.applicationScope.launch {
            val prefs = container.preferencesStore.preferences.first()
            if (prefs.wakeWordOptIn) {
                com.shadow.agent.invocation.NovaWakeWordService
                    .start(this@MainActivity)
            }
        }
        setContent {
            ShadowRoot(container = container)
        }
    }

    override fun onStart() {
        super.onStart()
        // Privacy shield (v1.5.10): Android 15 screen-recording
        // detection, registered foreground-only; the guard
        // inspects the synchronous initial state so a recorder
        // started before Nova foregrounded is caught at once.
        com.shadow.agent.security.ScreenRecordingGuard
            .register(this)
    }

    override fun onStop() {
        com.shadow.agent.security.ScreenRecordingGuard
            .unregister(this)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // v1.5.18: external overlay sheet must never show over
        // Nova herself (stack/loop); in-app UI owns it here.
        com.shadow.agent.overlay.OverlayVisibility
            .setMainActivityForeground(true)
        // Wake word (v1.5.14): re-arm on every foreground return
        // when opted in (service.start checks mic permission and
        // publishes the exact reason if it cannot start).
        val container = (application as ShadowApplication).container
        container.applicationScope.launch {
            val prefs = container.preferencesStore.preferences.first()
            if (prefs.wakeWordOptIn) {
                com.shadow.agent.invocation.NovaWakeWordService
                    .start(this@MainActivity)
            }
        }
        // Foreground host for BiometricPrompt (v1.5.6 Tier-2 gate).
        com.shadow.agent.security.BiometricGate.register(this)
        // Semantic haptics (v1.5.12): decor view for view-less
        // cues (Emergency Stop) while Nova is on screen.
        com.shadow.agent.core.NovaHapticsController
            .registerForegroundView(window.decorView)
    }

    override fun onPause() {
        com.shadow.agent.overlay.OverlayVisibility
            .setMainActivityForeground(false)
        com.shadow.agent.core.NovaHapticsController
            .clearForegroundView(window.decorView)
        com.shadow.agent.security.BiometricGate.unregister(this)
        super.onPause()
    }
}

@Composable
private fun ShadowRoot(container: AppContainer) {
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
    // Permission checklist origin: null = mandatory first-open
    // showing (no back), HOME/SETTINGS = opened from there.
    var permissionsFrom by remember {
        mutableStateOf<RootScreen?>(null)
    }
    val context = androidx.compose.ui.platform.LocalContext.current

    val appearance = when (screen) {
        RootScreen.ONBOARDING, RootScreen.PERMISSIONS,
        RootScreen.SETTINGS -> AppearanceMode.DARK
        else -> preferences?.appearanceMode ?: ThemeLogic.DEFAULT
    }

    // Rail navigation helpers (v1.5.12): leaving Study restores
    // normal mode + prior DND filter, exactly like predictive
    // back; entering Study/Settings just switches the route.
    fun goHome() {
        val client = container.geminiLiveClient
        if (client.isStudyMode) {
            client.reconnectWithMode(
                false, client.currentStudyProfile
            )
            container.applicationScope.launch {
                container.studyDndManager.disable()
            }
        }
        screen = RootScreen.HOME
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
                        onClick = { screen = RootScreen.STUDY },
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
                    val client = container.geminiLiveClient
                    if (client.isStudyMode) {
                        client.reconnectWithMode(
                            false, client.currentStudyProfile
                        )
                        container.applicationScope.launch {
                            container.studyDndManager.disable()
                        }
                    }
                    screen = RootScreen.HOME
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
                    onOpenStudy = { screen = RootScreen.STUDY },
                    onOpenPermissions = {
                        permissionsFrom = RootScreen.HOME
                        screen = RootScreen.PERMISSIONS
                    }
                )
                RootScreen.SETTINGS -> SettingsScreen(
                    container = container,
                    onOpenPermissions = {
                        permissionsFrom = RootScreen.SETTINGS
                        screen = RootScreen.PERMISSIONS
                    },
                    onBack = {
                        // Settings can be reached from Study Mode
                        // (Add API Key); going Home restores normal.
                        val client = container.geminiLiveClient
                        if (client.isStudyMode) {
                            client.reconnectWithMode(
                                false, client.currentStudyProfile
                            )
                        }
                        screen = RootScreen.HOME
                    }
                )
                RootScreen.STUDY -> StudyScreen(
                    container = container,
                    onExit = { screen = RootScreen.HOME },
                    onOpenApiKeySettings = {
                        screen = RootScreen.SETTINGS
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
