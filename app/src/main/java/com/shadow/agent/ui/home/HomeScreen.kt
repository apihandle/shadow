package com.shadow.agent.ui.home

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.shadow.agent.AppContainer
import com.shadow.agent.adminsync.BroadcastBanner
import com.shadow.agent.core.OnboardingLogic
import com.shadow.agent.live.ChatMessage
import com.shadow.agent.live.ChatRole
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.camera.CameraScreen
import com.shadow.agent.camera.CameraTabState
import com.shadow.agent.ui.brain.BrainScreen
import com.shadow.agent.ui.brain.BrainTabState
import com.shadow.agent.ui.chat.ChatScreen
import com.shadow.agent.ui.chat.ChatTabState
import com.shadow.agent.ui.nav.NovaNavLogic
import com.shadow.agent.ui.nav.NovaTab
import com.shadow.agent.ui.common.ShadowBackdrop
import com.shadow.agent.ui.common.openAccessibilitySettings
import com.shadow.agent.ui.common.SoftCard
import com.shadow.agent.ui.theme.LocalShadowPalette
import com.shadow.agent.ui.theme.ShadowAmber
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowPalette
import com.shadow.agent.ui.update.UpdateBannerPill
import com.shadow.agent.ui.update.UpdateBottomSheet
import java.util.Calendar
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


/**
 * Nova Home (v1.5.21 UI cleanup): top bar (Nova branding +
 * Live Ready/Listening/Sleeping status pill + settings gear),
 * greeting, centre living orb with dynamic status text, a
 * single Study Mode pill below the orb, a tiny dismissible
 * warning pill only while accessibility is OFF, transcript
 * sheet, and the dock (raised centre mic, flat 4-tab bar on
 * Chat). No Apps/Focus chips, no Voice/Control/Tools cards,
 * no Tools list screen, no duplicate bottom text input.
 */
/**
 * Hoisted Home/tab state (v1.5.22): owned by the root
 * (MainActivity) together with the per-tab states, so the
 * selected tab and every tab's content survive tab switches
 * and Settings/Study excursions. Only the selected tab is
 * composed (Camera sensor stays off on other tabs); its
 * state lives here, not in the disposed composition.
 */
internal class HomeTabState(
    initialTab: NovaTab = NovaTab.HOME
) {
    val tabState = mutableStateOf(initialTab)
    val sheetOpenState = mutableStateOf(false)
    val keyPromptState = mutableStateOf(false)
    val updateSheetOpenState = mutableStateOf(false)
    val accessibilityDismissedState = mutableStateOf(false)
    /** Last health value the dismissal was recorded against. */
    var accessibilityDismissedFor: Boolean? = null

    val chatState = ChatTabState()
    val brainState = BrainTabState()
    val cameraState = CameraTabState()

    fun cancel() {
        chatState.cancel()
        brainState.cancel()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeScreen(
    container: AppContainer,
    onOpenSettings: () -> Unit,
    onOpenApiKeySettings: () -> Unit = onOpenSettings,
    onOpenStudy: () -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    state: HomeTabState = remember { HomeTabState() }
) {
    val context = LocalContext.current
    val hapticView =
        androidx.compose.ui.platform.LocalView.current
    val palette = LocalShadowPalette.current
    val client = container.geminiLiveClient
    val connection by client.connectionState.collectAsState()
    val messages by client.messages.collectAsState()
    val error by client.errorMessage.collectAsState()
    val micActive by client.micActive.collectAsState()
    val confirmation by client.confirmationNeeded.collectAsState()
    // Accessibility health (v1.5.19): real-time 3-check
    // status, never a cached boolean. The flow recomposes
    // on connect/disconnect; the effect re-checks Settings
    // + AccessibilityManager periodically while Home shows.
    val accessibilityHealth by com.shadow.agent.accessibility
        .AccessibilityHealthChecker.health.collectAsState()
    val accessibilityHealthy = accessibilityHealth?.isHealthy
        ?: com.shadow.agent.accessibility
            .AccessibilityHealthChecker.check(context).isHealthy
    LaunchedEffect(Unit) {
        while (true) {
            com.shadow.agent.accessibility
                .AccessibilityHealthChecker.check(context)
            delay(2_000)
        }
    }
    val micAmplitude by container.audioEngine.micAmplitude.collectAsState()
    val wakeStatus by com.shadow.agent.invocation.WakeWordRuntime
        .status.collectAsState()
    val homePrefs by container.preferencesStore.preferences
        .collectAsState(initial = null)
    val playbackAmplitude by container.audioEngine.playbackAmplitude
        .collectAsState()
    val speaking by container.audioEngine.isSpeaking.collectAsState()
    val updateState by container.appUpdateManager.uiState.collectAsState()
    // Broadcast / maintenance banner (v1.5.19): signed AdminSync
    // state; null renders nothing on Home.
    val adminSyncState by container.adminSyncManager.state
        .collectAsState()

    var tab by state.tabState
    val homeScope = rememberCoroutineScope()
    var gfSwitchConfirm by remember { mutableStateOf(false) }
    val standby by com.shadow.agent.invocation.NovaStandby
        .standby.collectAsState()
    // Accessibility warning pill dismissal; resets whenever
    // accessibility health flips, so a fresh OFF warns again.
    var accessibilityWarningDismissed by
        state.accessibilityDismissedState
    LaunchedEffect(accessibilityHealthy) {
        if (state.accessibilityDismissedFor !=
            accessibilityHealthy
        ) {
            state.accessibilityDismissedFor =
                accessibilityHealthy
            accessibilityWarningDismissed = false
        }
    }
    // Back press (v1.5.22): Camera/Brain/Chat back goes to
    // the Home tab first instead of exiting the app. On
    // Home the handler is disabled and system back exits.
    BackHandler(enabled = NovaNavLogic.backTarget(tab) != null) {
        tab = NovaNavLogic.backTarget(tab) ?: NovaTab.HOME
    }
    // Foreground wake (v1.5.22): "Hey Nova" switches to the
    // Home tab (MainActivity already routes the root screen
    // Home; the inner tab must follow too).
    LaunchedEffect(container) {
        com.shadow.agent.invocation.WakeDispatch
            .homeLiveRequests.collect {
                tab = NovaNavLogic.wakeTarget()
            }
    }
    // Offline push-to-talk STT state (v1.5.11).
    val sttListening by container.offlineStt.isListening
        .collectAsState()
    var sheetOpen by state.sheetOpenState
    var keyPrompt by state.keyPromptState
    var updateSheetOpen by state.updateSheetOpenState
    var hasKey by remember {
        mutableStateOf(container.apiKeyStore.hasApiKey())
    }

    LaunchedEffect(Unit) {
        while (true) {
            container.audioEngine.refreshSpeakingState()
            hasKey = container.apiKeyStore.hasApiKey()
            delay(400)
        }
    }

    // Offline STT (v1.5.11): single utterance -> transcript
    // into the same handleUserText path (LocalCommandRouter
    // offline, honest offline reply otherwise, TTS confirm).
    fun startOfflineStt() {
        container.offlineStt.start(
            onPartial = { },
            onFinal = { transcript ->
                sheetOpen = true
                container.handleUserText(transcript)
            },
            onError = { message ->
                sheetOpen = true
                client.appendLocalExchange(
                    "Offline voice", message
                )
                container.offlineTts.speak(
                    message, flush = true
                )
            },
            onReady = { }
        )
    }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (connection == ConnectionState.CONNECTED) {
                client.startMic()
            } else if (container.shouldUseOfflineStt(hasKey)) {
                startOfflineStt()
            }
        } else {
            client.reportMicPermissionDenied()
        }
    }

    fun micGranted() = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    fun toggleVoice() {
        // Mic Orb cue (v1.5.12): confirm on start, toggle-off
        // feel on stop; permission-free semantic haptics.
        if (micActive || sttListening) {
            com.shadow.agent.core.NovaHapticsController
                .toggle(hapticView, on = false)
        } else {
            com.shadow.agent.core.NovaHapticsController
                .micStart(hapticView)
        }
        // Offline push-to-talk (v1.5.11): tap again cancels.
        // No API key needed for local commands, so this path
        // runs before the key prompt when offline.
        if (sttListening) {
            container.offlineStt.cancel()
            return
        }
        if (container.shouldUseOfflineStt(hasKey)) {
            if (micGranted()) startOfflineStt()
            else micLauncher.launch(
                Manifest.permission.RECORD_AUDIO
            )
            return
        }
        if (OnboardingLogic.needsApiKeyPrompt(hasKey)) {
            keyPrompt = true
            return
        }
        when {
            // Manual mic stop = voice sleep path (v1.5.26):
            // stop Live only, re-arm wake, green dot stays.
            micActive -> container.manualMicStop()
            connection == ConnectionState.CONNECTED -> {
                if (micGranted()) client.startMic()
                else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            connection == ConnectionState.CONNECTING -> Unit
            else -> {
                container.connectLive()
                if (!micGranted()) {
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
    }

    ShadowBackdrop {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            val persona by container.personaSettings
                .collectAsState()
            TopBar(
                palette = palette,
                persona = persona,
                standby = standby,
                micActive = micActive || sttListening,
                wakeRunning = wakeStatus.running,
                onStatusPill = {
                    if (!hasKey) onOpenApiKeySettings()
                    else toggleVoice()
                },
                onOpenSettings = onOpenSettings,
                onGfPillTap = { gfSwitchConfirm = true }
            )
            if (gfSwitchConfirm) {
                // GF pill quick-switch (v1.5.27): confirm,
                // then the same switchPersonaMode API the
                // Settings persona toggle uses (persist +
                // Live reconnect + thread swap).
                AlertDialog(
                    onDismissRequest = {
                        gfSwitchConfirm = false
                    },
                    title = { Text("Normal mode?") },
                    text = {
                        Text(
                            "GF mode band karke Normal " +
                                "assistant mode me switch " +
                                "karun?"
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            gfSwitchConfirm = false
                            homeScope.launch {
                                container.switchPersonaMode(
                                    com.shadow.agent.persona
                                        .NovaPersonaMode.NORMAL
                                )
                            }
                        }) { Text("Normal mode") }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            gfSwitchConfirm = false
                        }) { Text("GF mode me raho") }
                    }
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                when {
                    tab == NovaTab.HOME -> HomeContent(
                        palette = palette,
                        persona = persona,
                        greeting = com.shadow.agent.persona
                            .GfHomeLogic.homeGreeting(
                                mode = persona.mode,
                                hourOfDay = Calendar
                                    .getInstance()
                                    .get(Calendar.HOUR_OF_DAY),
                                nickname =
                                    persona.displayNickname,
                                gfName =
                                    persona.displayGfName,
                                normal = OnboardingLogic
                                    .greeting(
                                        Calendar.getInstance()
                                            .get(
                                                Calendar
                                                    .HOUR_OF_DAY
                                            )
                                    )
                            ),
                        connection = connection,
                        hasKey = hasKey,
                        standby = standby,
                        wakeStatus = wakeStatus,
                        wakeOptedIn =
                            homePrefs?.wakeWordOptIn ?: false,
                        onOpenWakeSettings = onOpenSettings,
                        accessibilityHealthy =
                            accessibilityHealthy,
                        accessibilityWarningDismissed =
                            accessibilityWarningDismissed,
                        onDismissAccessibilityWarning = {
                            accessibilityWarningDismissed = true
                        },
                        onOpenAccessibilitySettings = {
                            openAccessibilitySettings(context)
                        },
                        micActive = micActive,
                        speaking = speaking,
                        amplitude = maxOf(
                            micAmplitude, playbackAmplitude
                        ),
                        error = error,
                        confirmation = confirmation,
                        keyPrompt = keyPrompt,
                        onStudy = onOpenStudy,
                        onDismissError = { client.clearError() },
                        onRetryError = {
                            client.clearError()
                            container.connectLive()
                            client.retry()
                        },
                        onDismissConfirmation = {
                            client.clearConfirmation()
                        },
                        broadcastBanner = adminSyncState.banner,
                        onDismissBroadcastBanner = {
                            container.adminSyncManager
                                .dismissBanner()
                        },
                        onDismissKeyPrompt = {
                            keyPrompt = false
                        },
                        onAddKey = {
                            keyPrompt = false
                            onOpenApiKeySettings()
                        }
                    )
                    tab == NovaTab.CAMERA -> CameraScreen(
                        container = container,
                        state = state.cameraState
                    )
                    tab == NovaTab.BRAIN -> BrainScreen(
                        container = container,
                        state = state.brainState
                    )
                    else -> ChatScreen(
                        container = container,
                        onOpenSettings = onOpenSettings,
                        state = state.chatState
                    )
                }
            }
            if (tab == NovaTab.HOME) {
                // Update pill keeps its dark styling; the dark backing
                // keeps its white text readable on the light gradient.
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 8.dp)
                        .clip(RoundedCornerShape(50))
                        .background(ShadowBackground)
                ) {
                    UpdateBannerPill(
                        uiState = updateState,
                        onClick = { updateSheetOpen = true }
                    )
                }
            }
            BottomDock(
                palette = palette,
                tab = tab,
                micActive = micActive,
                speaking = speaking,
                onSelect = { selected -> tab = selected },
                onMic = { toggleVoice() }
            )
        }
    }

    if (updateSheetOpen && updateState.release != null) {
        UpdateBottomSheet(
            manager = container.appUpdateManager,
            uiState = updateState,
            onDismiss = { updateSheetOpen = false }
        )
    }

    if (sheetOpen) {
        ModalBottomSheet(
            onDismissRequest = { sheetOpen = false },
            sheetState = rememberModalBottomSheetState(),
            containerColor = palette.card
        ) {
            error?.let { err ->
                Box(Modifier.padding(horizontal = 20.dp)) {
                    BannerCard(
                        palette = palette,
                        text = err,
                        actionLabel = "Retry",
                        onAction = {
                            client.clearError()
                            container.connectLive()
                            client.retry()
                        },
                        onDismiss = { client.clearError() }
                    )
                }
                Spacer(Modifier.height(12.dp))
            }
            TranscriptList(
                palette = palette,
                messages = messages,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(420.dp)
                    .padding(horizontal = 20.dp)
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun TopBar(
    palette: ShadowPalette,
    persona: com.shadow.agent.persona.PersonaSettings =
        com.shadow.agent.persona.PersonaSettings(),
    standby: Boolean,
    micActive: Boolean,
    wakeRunning: Boolean,
    onStatusPill: () -> Unit,
    onOpenSettings: () -> Unit,
    onGfPillTap: () -> Unit = {}
) {
    // Clean top bar (v1.5.26): Nova left (GF pill only in
    // GF mode, nothing in Normal), status pill + a
    // fixed 44dp gear right. The left group takes the
    // flexible weight so the row can never compress the
    // gear; requiredSize pins it at exactly 44dp.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 22.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .requiredSize(14.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(palette.aura, palette.accentDeep)
                        )
                    )
            )
            Text(
                "  Nova",
                color = palette.textPrimary,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
            val pill = com.shadow.agent.persona.PersonaLogic
                .pillLabel(persona.mode, persona)
            if (pill.isNotEmpty()) {
                Spacer(Modifier.requiredSize(10.dp))
                // Short "GF" pill (v1.5.27), tappable:
                // confirmation -> switch to Normal, so
                // the user is never trapped in GF mode.
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(
                            com.shadow.agent.ui.settings
                                .GfAccent.copy(alpha = 0.18f)
                        )
                        .clickable { onGfPillTap() }
                        .padding(
                            horizontal = 12.dp, vertical = 5.dp
                        )
                ) {
                    Text(
                        pill,
                        color = com.shadow.agent.ui.settings
                            .GfAccent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
        StatusPill(
            palette, standby, micActive, wakeRunning,
            onStatusPill
        )
        Spacer(Modifier.requiredSize(10.dp))
        Box(
            modifier = Modifier
                .requiredSize(44.dp)
                .shadow(6.dp, CircleShape)
                .clip(CircleShape)
                .background(palette.card)
                .clickable { onOpenSettings() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.Settings,
                contentDescription = "Settings",
                tint = palette.textPrimary,
                modifier = Modifier.requiredSize(24.dp)
            )
        }
    }
}

@Composable
private fun HomeContent(
    palette: ShadowPalette,
    persona: com.shadow.agent.persona.PersonaSettings =
        com.shadow.agent.persona.PersonaSettings(),
    greeting: String,
    connection: ConnectionState,
    hasKey: Boolean,
    standby: Boolean,
    wakeStatus: com.shadow.agent.invocation.WakeWordRuntime.Status,
    wakeOptedIn: Boolean = false,
    onOpenWakeSettings: () -> Unit = {},
    accessibilityHealthy: Boolean,
    accessibilityWarningDismissed: Boolean,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    micActive: Boolean,
    speaking: Boolean,
    amplitude: Float,
    error: String?,
    confirmation: String?,
    keyPrompt: Boolean,
    broadcastBanner: BroadcastBanner? = null,
    onDismissBroadcastBanner: () -> Unit = {},
    onStudy: () -> Unit,
    onDismissError: () -> Unit,
    onRetryError: () -> Unit,
    onDismissConfirmation: () -> Unit,
    onDismissKeyPrompt: () -> Unit,
    onAddKey: () -> Unit
) {
    // Wake-word orb pulse: 1.5 s energy burst on detection.
    var wakePulse by remember { mutableStateOf(false) }
    LaunchedEffect(wakeStatus.wakePulseAtMs) {
        if (wakeStatus.wakePulseAtMs > 0L) {
            wakePulse = true
            delay(1500)
            wakePulse = false
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            greeting,
            color = palette.textPrimary,
            fontSize = 21.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.align(Alignment.Start)
        )
        // Broadcast / maintenance banner (v1.5.19): nothing
        // at all (no spacer) when AdminSync has no banner.
        broadcastBanner?.let { banner ->
            Spacer(Modifier.height(12.dp))
            BroadcastBannerCard(
                palette = palette,
                banner = banner,
                onDismiss = onDismissBroadcastBanner
            )
        }
        Spacer(Modifier.height(6.dp))
        if (persona.mode.isGf) {
            // GF portrait stage (v1.5.26) replaces the orb.
            GfPortraitStage(
                palette = palette,
                gfName = persona.displayGfName,
                micActive = micActive || wakePulse,
                speaking = speaking,
                amplitude = if (wakePulse) {
                    maxOf(amplitude, 0.9f)
                } else {
                    amplitude
                },
                modifier = Modifier
                    .fillMaxWidth(0.84f)
                    .aspectRatio(3f / 4f)
            )
        } else {
            LivingOrb(
                palette = palette,
                micActive = micActive || wakePulse,
                speaking = speaking,
                amplitude = if (wakePulse) {
                    maxOf(amplitude, 0.9f)
                } else {
                    amplitude
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(225.dp)
            )
        }
        // Dynamic status text under the orb.
        Text(
            when {
                standby ->
                    "Nova so raha hai. \"Hey Nova\" bolo " +
                        "ya mic dabao."
                wakePulse -> "Hey Nova suna gaya!"
                speaking -> "Nova bol raha hai..."
                micActive -> "Sun raha hun, bolo..."
                !hasKey ->
                    "Pehle Gemini API key add karo, phir " +
                        "mic dabao."
                connection == ConnectionState.CONNECTED ->
                    "Live connected. Mic dabao aur baat karo."
                connection == ConnectionState.CONNECTING ->
                    "Live connect ho raha hai..."
                else -> "Mic dabao, Nova se baat karo."
            },
            color = palette.textSecondary,
            fontSize = 14.sp,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
        if (com.shadow.agent.persona.GfHomeLogic
                .showStudyPill(persona.mode)
        ) {
            Spacer(Modifier.height(16.dp))
            // Single Study Mode pill below the orb
            // (Normal mode only; hidden on GF Home).
            QuickPill(
                palette, Icons.Filled.School, "Study Mode",
                Modifier, onStudy
            )
        }
        // Wake failure/pause pill (v1.5.24): only while
        // opted-in wake is not actually listening, with
        // the exact reason; tap opens Settings.
        // GF Home (v1.5.27): routine wake-pause banner
        // hidden during a normal Live session; a real
        // wake error still shows.
        wakeStatus.failureReasonPill(wakeOptedIn)
            ?.takeIf {
                com.shadow.agent.persona.GfHomeLogic
                    .showWakeBanner(
                        mode = persona.mode,
                        hasBanner = true,
                        isWakeError = wakeStatus
                            .engineState ==
                            com.shadow.agent.invocation
                                .WakeEngineState.ERROR,
                        liveActive = connection ==
                            ConnectionState.CONNECTED ||
                            connection ==
                            ConnectionState.CONNECTING
                    )
            }
            ?.let { pill ->
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .shadow(6.dp, RoundedCornerShape(16.dp))
                        .clip(RoundedCornerShape(16.dp))
                        .background(palette.card)
                        .clickable { onOpenWakeSettings() }
                        .padding(
                            horizontal = 14.dp,
                            vertical = 9.dp
                        ),
                    verticalAlignment =
                        Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape)
                            .background(ShadowAmber)
                    )
                    Text(
                        "  $pill",
                        color = palette.textPrimary,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                }
            }
        // Tiny dismissible 1-line warning pill, only while
        // accessibility is OFF; tap opens Accessibility
        // Settings, X dismisses it for this OFF spell.
        if (NovaNavLogic.showAccessibilityWarning(
                accessibilityHealthy,
                accessibilityWarningDismissed
            )
        ) {
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier
                    .shadow(6.dp, RoundedCornerShape(50))
                    .clip(RoundedCornerShape(50))
                    .background(palette.card)
                    .clickable {
                        onOpenAccessibilitySettings()
                    }
                    .padding(
                        start = 14.dp, end = 8.dp,
                        top = 7.dp, bottom = 7.dp
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(7.dp).clip(CircleShape)
                        .background(ShadowAmber)
                )
                Text(
                    "  Accessibility off hai — screen " +
                        "control ke liye on karo",
                    color = palette.textPrimary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
                Icon(
                    Icons.Filled.Close,
                    contentDescription =
                        "Accessibility warning band karo",
                    tint = palette.textSecondary,
                    modifier = Modifier
                        .size(18.dp)
                        .clickable {
                            onDismissAccessibilityWarning()
                        }
                        .padding(2.dp)
                )
            }
        }
        if (keyPrompt) {
            Spacer(Modifier.height(16.dp))
            BannerCard(
                palette = palette,
                text = "Pehle Gemini API key add karo, phir voice " +
                    "aur chat chalega.",
                actionLabel = "Add API Key",
                onAction = onAddKey,
                onDismiss = onDismissKeyPrompt
            )
        }
        error?.let {
            Spacer(Modifier.height(16.dp))
            BannerCard(palette, it, "Retry", onRetryError, onDismissError)
        }
        confirmation?.let {
            Spacer(Modifier.height(16.dp))
            BannerCard(
                palette = palette,
                text = "Confirmation chahiye: $it",
                actionLabel = "Samajh gaya",
                onAction = onDismissConfirmation,
                onDismiss = onDismissConfirmation
            )
        }
        // Bottom clearance above the dock.
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun StatusPill(
    palette: ShadowPalette,
    standby: Boolean,
    micActive: Boolean,
    wakeRunning: Boolean,
    onClick: () -> Unit
) {
    val label = NovaNavLogic.homeStatusLabel(
        standby = standby,
        micActive = micActive,
        wakeRunning = wakeRunning
    )
    val dot = when (label) {
        "Listening" -> ShadowOfflineGreen
        "Sleeping" -> palette.textSecondary
        else -> ShadowAmber
    }
    Row(
        modifier = Modifier
            .shadow(6.dp, RoundedCornerShape(50))
            .clip(RoundedCornerShape(50))
            .background(palette.card)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(8.dp).clip(CircleShape).background(dot)
        )
        Text(
            "  $label",
            color = palette.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun QuickPill(
    palette: ShadowPalette,
    icon: ImageVector,
    label: String,
    modifier: Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .shadow(8.dp, RoundedCornerShape(50))
            .clip(RoundedCornerShape(50))
            .background(palette.card)
            .clickable { onClick() }
            .padding(horizontal = 22.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = palette.accent,
            modifier = Modifier.size(18.dp)
        )
        Text(
            "  $label",
            color = palette.textPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun BannerCard(
    palette: ShadowPalette,
    text: String,
    actionLabel: String,
    onAction: () -> Unit,
    onDismiss: () -> Unit
) {
    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Text(
                text,
                color = palette.textPrimary,
                fontSize = 14.sp,
                lineHeight = 20.sp
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    actionLabel,
                    color = palette.accent,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    modifier = Modifier.clickable { onAction() }
                )
                Text(
                    "Band karo",
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    modifier = Modifier.clickable { onDismiss() }
                )
            }
        }
    }
}

/**
 * AdminSync broadcast / maintenance banner (v1.5.19): title +
 * body from the signed payload, severity-tinted dot, and a
 * close control only when the banner is dismissible
 * (maintenance while active is not; dismissBanner() also
 * no-ops for it, so no dead button is shown).
 */
@Composable
private fun BroadcastBannerCard(
    palette: ShadowPalette,
    banner: BroadcastBanner,
    onDismiss: () -> Unit
) {
    val severityColor = when (banner.severity.uppercase()) {
        "CRITICAL", "ERROR" -> palette.safetyError
        "WARNING", "WARN" -> palette.safetyWarn
        else -> palette.accent
    }
    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(severityColor)
                )
                Text(
                    "  " + banner.title,
                    color = palette.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                if (banner.dismissible) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Banner band karo",
                        tint = palette.textSecondary,
                        modifier = Modifier
                            .size(20.dp)
                            .clickable { onDismiss() }
                    )
                }
            }
            if (banner.body.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    banner.body,
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
            }
        }
    }
}

/**
 * Living obsidian sphere: peach aura, golden elliptical orbital rings
 * with particles, specular highlight. Radius, aura and particle size
 * react to mic/playback amplitude while listening or speaking.
 */
@Composable
private fun LivingOrb(
    palette: ShadowPalette,
    micActive: Boolean,
    speaking: Boolean,
    amplitude: Float,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "orb")
    val rotation by transition.animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (speaking) 6000 else 14000,
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "orb-rotation"
    )
    val breath by transition.animateFloat(
        initialValue = 0.96f, targetValue = 1.04f,
        animationSpec = infiniteRepeatable(
            animation = tween(2400, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "orb-breath"
    )
    Canvas(modifier = modifier) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val base = minOf(size.width, size.height) * 0.30f
        val energy = when {
            speaking || micActive -> 1f + amplitude * 0.35f
            else -> breath
        }
        val radius = base * energy
        // Peach aura, brighter/larger with amplitude.
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    palette.aura.copy(alpha = 0.42f + amplitude * 0.30f),
                    palette.ring.copy(alpha = 0.16f),
                    Color.Transparent
                ),
                center = center,
                radius = radius * (2.1f + amplitude * 0.5f)
            ),
            radius = radius * (2.1f + amplitude * 0.5f),
            center = center
        )
        // Golden orbital rings: tilted ellipses + orbiting particles.
        for (ring in 0..2) {
            val ringRadius = radius * (1.30f + ring * 0.24f)
            val tilt = -18f + ring * 14f
            rotate(degrees = tilt, pivot = center) {
                drawArc(
                    color = palette.ring.copy(
                        alpha = 0.55f - ring * 0.13f
                    ),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(
                        center.x - ringRadius,
                        center.y - ringRadius * 0.42f
                    ),
                    size = Size(ringRadius * 2f, ringRadius * 0.84f),
                    style = Stroke(width = 2.2f - ring * 0.4f)
                )
            }
            val particles = 14 - ring * 3
            for (i in 0 until particles) {
                val angle = Math.toRadians(
                    (rotation * (1f + ring * 0.35f) +
                        i * (360f / particles)).toDouble()
                )
                val wobble = 1f + amplitude * 0.08f *
                    sin(angle * 3.0).toFloat()
                val pos = Offset(
                    center.x + (ringRadius * wobble * cos(angle)).toFloat(),
                    center.y + (ringRadius * 0.82f * wobble *
                        sin(angle)).toFloat()
                )
                drawCircle(
                    color = if (i % 3 == 0) palette.aura else palette.ring,
                    radius = 3.2f + amplitude * 3f,
                    center = pos
                )
            }
        }
        // Obsidian sphere with top-left specular highlight.
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color(0xFF3A3A42), Color(0xFF141419),
                    Color(0xFF050507)
                ),
                center = Offset(
                    center.x - radius * 0.35f,
                    center.y - radius * 0.4f
                ),
                radius = radius * 1.6f
            ),
            radius = radius,
            center = center
        )
        // Thin golden rim so the sphere reads on the light gradient.
        drawCircle(
            color = palette.ring.copy(alpha = 0.35f),
            radius = radius,
            center = center,
            style = Stroke(width = 1.6f)
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.20f),
            radius = radius * 0.16f,
            center = Offset(
                center.x - radius * 0.38f,
                center.y - radius * 0.45f
            )
        )
    }
}


/**
 * GF portrait stage (v1.5.27): tall 3:4 rounded portrait,
 * custom filesDir/gf_avatar.png overriding the bundled
 * default character asset, breathing scale
 * 1.00 <-> 1.015, speaking aura pulse synced to
 * [amplitude], listening ring while the mic is live.
 * Tap the portrait -> Android Photo Picker directly.
 * Gradient + initial only if even the bundled asset
 * fails to decode.
 */
@Composable
private fun GfPortraitStage(
    palette: ShadowPalette,
    gfName: String,
    micActive: Boolean,
    speaking: Boolean,
    amplitude: Float,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val stageScope = rememberCoroutineScope()
    var avatarVersion by remember { mutableStateOf(0) }
    val avatarFile = com.shadow.agent.persona.GfAvatarLogic
        .avatarFile(context.filesDir)
    // Re-read when the file changes (Settings/Home pick
    // or reset) or the stage first composes.
    val fileStamp = if (avatarFile.exists()) {
        avatarFile.lastModified() to avatarFile.length()
    } else {
        0L to 0L
    }
    // Resolution: custom > bundled default > fallback.
    val customBitmap = remember(fileStamp, avatarVersion) {
        com.shadow.agent.ui.settings.loadGfAvatarBitmap(
            avatarFile
        )
    }
    val bundledBitmap = remember {
        com.shadow.agent.ui.settings
            .loadBundledGfAvatarBitmap(context)
    }
    val bitmap = customBitmap ?: bundledBitmap
    // Tap portrait/placeholder -> Photo Picker directly.
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) {
            return@rememberLauncherForActivityResult
        }
        stageScope.launch {
            val saved = withContext(Dispatchers.IO) {
                com.shadow.agent.ui.settings
                    .saveGfAvatarFromUri(context, uri)
            }
            if (saved) avatarVersion++
        }
    }
    val transition = rememberInfiniteTransition(
        label = "gf-portrait"
    )
    val breath by transition.animateFloat(
        initialValue = 1.00f, targetValue = 1.015f,
        animationSpec = infiniteRepeatable(
            animation = tween(2600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "gf-breath"
    )
    val amp = amplitude.coerceIn(0f, 1f)
    val auraAlpha = if (speaking) 0.25f + amp * 0.55f else 0f
    val gfAccent = com.shadow.agent.ui.settings.GfAccent
    Box(
        modifier = modifier.padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        // Speaking aura: soft halo behind the portrait,
        // swelling with playback amplitude.
        if (speaking) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val auraScale = 1f + amp * 0.04f
                        scaleX = auraScale
                        scaleY = auraScale
                    }
                    .clip(RoundedCornerShape(36.dp))
                    .background(
                        Brush.radialGradient(
                            listOf(
                                gfAccent.copy(alpha = auraAlpha),
                                Color.Transparent
                            )
                        )
                    )
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(10.dp)
                .graphicsLayer {
                    scaleX = breath
                    scaleY = breath
                }
                .shadow(14.dp, RoundedCornerShape(32.dp))
                .clip(RoundedCornerShape(32.dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            gfAccent.copy(alpha = 0.55f),
                            palette.accentDeep
                        )
                    )
                )
                .then(
                    if (micActive) {
                        Modifier.border(
                            width = 3.dp,
                            color = gfAccent,
                            shape = RoundedCornerShape(32.dp)
                        )
                    } else {
                        Modifier
                    }
                )
                .clickable {
                    picker.launch(
                        PickVisualMediaRequest(
                            ActivityResultContracts
                                .PickVisualMedia.ImageOnly
                        )
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = gfName,
                    contentScale = ContentScale.Crop,
                    // Face-safe framing for the full-body
                    // character: crop from the top.
                    alignment = Alignment.TopCenter,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Column(
                    horizontalAlignment =
                        Alignment.CenterHorizontally
                ) {
                    Text(
                        com.shadow.agent.persona.GfAvatarLogic
                            .fallbackInitial(gfName),
                        color = Color.White, fontSize = 96.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        gfName, color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun BottomDock(
    palette: ShadowPalette,
    tab: NovaTab,
    micActive: Boolean,
    speaking: Boolean,
    onSelect: (NovaTab) -> Unit,
    onMic: () -> Unit
) {
    // Chat tab: flat 4-tab bar, no centre Mic FAB (v1.5.21).
    val micVisible = NovaNavLogic.micVisible(tab)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(14.dp, RoundedCornerShape(28.dp))
                .clip(RoundedCornerShape(28.dp))
                .background(palette.dock)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            DockItem(
                palette, Icons.Filled.Home, NovaTab.HOME.label,
                NovaNavLogic.isSelected(tab, NovaTab.HOME),
                modifier = if (micVisible) {
                    Modifier
                } else {
                    Modifier.weight(1f)
                }
            ) { onSelect(NovaTab.HOME) }
            DockItem(
                palette, Icons.Filled.PhotoCamera,
                NovaTab.CAMERA.label,
                NovaNavLogic.isSelected(tab, NovaTab.CAMERA),
                modifier = if (micVisible) {
                    Modifier
                } else {
                    Modifier.weight(1f)
                }
            ) { onSelect(NovaTab.CAMERA) }
            if (micVisible) {
                Spacer(Modifier.size(64.dp))
            }
            DockItem(
                palette, Icons.Filled.Psychology,
                NovaTab.BRAIN.label,
                NovaNavLogic.isSelected(tab, NovaTab.BRAIN),
                modifier = if (micVisible) {
                    Modifier
                } else {
                    Modifier.weight(1f)
                }
            ) { onSelect(NovaTab.BRAIN) }
            DockItem(
                palette, Icons.Filled.Chat, NovaTab.CHAT.label,
                NovaNavLogic.isSelected(tab, NovaTab.CHAT),
                modifier = if (micVisible) {
                    Modifier
                } else {
                    Modifier.weight(1f)
                }
            ) { onSelect(NovaTab.CHAT) }
        }
        if (micVisible) {
            // Raised center mic: blue in light, amber/coral
            // in dark. Hidden entirely on the Chat tab.
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = (-18).dp)
                    .size(68.dp)
                    .shadow(
                        18.dp, CircleShape,
                        ambientColor = palette.accent,
                        spotColor = palette.accentDeep
                    )
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(
                                palette.accent,
                                palette.accentDeep
                            )
                        )
                    )
                    .clickable { onMic() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (micActive || speaking) {
                        Icons.Filled.Stop
                    } else {
                        Icons.Filled.Mic
                    },
                    contentDescription = "Voice",
                    tint = palette.onAccent,
                    modifier = Modifier.size(30.dp)
                )
            }
        }
    }
}

@Composable
private fun DockItem(
    palette: ShadowPalette,
    icon: ImageVector,
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = if (selected) palette.accent else palette.textSecondary
        )
        Text(
            label,
            fontSize = 11.sp,
            color = if (selected) palette.accent else palette.textSecondary
        )
    }
}

@Composable
private fun TranscriptList(
    palette: ShadowPalette,
    messages: List<ChatMessage>,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }
    if (messages.isEmpty()) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(
                "Abhi koi baat-cheet nahi hui. Mic dabao ya type karo.",
                color = palette.textSecondary,
                fontSize = 14.sp
            )
        }
        return
    }
    LazyColumn(
        state = listState,
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(messages, key = { it.id }) { message ->
            ChatBubble(palette, message)
        }
    }
}

@Composable
private fun ChatBubble(palette: ShadowPalette, message: ChatMessage) {
    val isUser = message.role == ChatRole.USER
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End
        else Arrangement.Start
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.82f)
                .clip(
                    RoundedCornerShape(
                        topStart = 20.dp, topEnd = 20.dp,
                        bottomStart = if (isUser) 20.dp else 6.dp,
                        bottomEnd = if (isUser) 6.dp else 20.dp
                    )
                )
                .background(
                    if (isUser) palette.accent.copy(alpha = 0.16f)
                    else palette.surfaceRaised
                )
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
                message.text + if (message.partial) " ..." else "",
                color = palette.textPrimary,
                fontSize = 15.sp,
                lineHeight = 21.sp
            )
        }
    }
}
