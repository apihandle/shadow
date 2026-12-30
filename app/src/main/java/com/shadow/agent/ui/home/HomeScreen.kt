package com.shadow.agent.ui.home

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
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
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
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
import com.shadow.agent.shortcuts.NovaShortcuts
import com.shadow.agent.ui.brain.BrainScreen
import com.shadow.agent.ui.chat.ChatScreen
import com.shadow.agent.ui.nav.NovaNavLogic
import com.shadow.agent.ui.nav.NovaTab
import com.shadow.agent.superassistant.RoutinesStore
import com.shadow.agent.ui.common.ShadowBackdrop
import com.shadow.agent.ui.common.SoftCard
import com.shadow.agent.ui.onboarding.ensureAccessibilityForScreenControl
import com.shadow.agent.ui.theme.LocalShadowPalette
import com.shadow.agent.ui.theme.ShadowAmber
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowCoral
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowPalette
import com.shadow.agent.ui.update.UpdateBannerPill
import com.shadow.agent.ui.update.UpdateBottomSheet
import java.util.Calendar
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay


/**
 * Nova Home (v1.4.0): Nova header + Live Ready pill, greeting, living
 * obsidian sphere with golden orbital rings and peach aura, Study /
 * Apps / Focus pills, Voice / Control / Study cards, floating input,
 * transcript sheet and the 5-slot dock with raised center mic.
 * Light appearance is the default; dark keeps matte black + amber.
 * All v1.3 callbacks (mic, text send, update pill/sheet, tabs) remain.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    container: AppContainer,
    onOpenSettings: () -> Unit,
    onOpenApiKeySettings: () -> Unit = onOpenSettings,
    onOpenStudy: () -> Unit = {},
    onOpenPermissions: () -> Unit = {}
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
    val accessibilityNeeded by client.accessibilityNeeded.collectAsState()
    val confirmation by client.confirmationNeeded.collectAsState()
    // Accessibility health (v1.5.19): real-time 3-check
    // status, never a cached boolean. The flow recomposes
    // on connect/disconnect; the effect re-checks Settings
    // + AccessibilityManager periodically while Home shows.
    val accessibilityHealth by com.shadow.agent.accessibility
        .AccessibilityHealthChecker.health.collectAsState()
    val reconnectBanner by com.shadow.agent.accessibility
        .AccessibilityHealthChecker.reconnectBanner
        .collectAsState()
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
    val playbackAmplitude by container.audioEngine.playbackAmplitude
        .collectAsState()
    val speaking by container.audioEngine.isSpeaking.collectAsState()
    val safetyLog by container.toolExecutor.safetyLog.collectAsState()
    val updateState by container.appUpdateManager.uiState.collectAsState()
    // Broadcast / maintenance banner (v1.5.19): signed AdminSync
    // state; null renders nothing on Home.
    val adminSyncState by container.adminSyncManager.state
        .collectAsState()

    var tab by remember { mutableStateOf(NovaTab.HOME) }
    var toolsOpen by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    // Offline push-to-talk STT state (v1.5.11).
    val sttListening by container.offlineStt.isListening
        .collectAsState()
    var sheetOpen by remember { mutableStateOf(false) }
    var keyPrompt by remember { mutableStateOf(false) }
    var updateSheetOpen by remember { mutableStateOf(false) }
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
            onPartial = { partial -> input = partial },
            onFinal = { transcript ->
                input = ""
                sheetOpen = true
                container.handleUserText(transcript)
            },
            onError = { message ->
                input = ""
                sheetOpen = true
                client.appendLocalExchange(
                    "Offline voice", message
                )
                container.offlineTts.speak(
                    message, flush = true
                )
            },
            onReady = { input = "" }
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
            input = ""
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
            micActive -> client.stopMic()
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

    fun sendInput() {
        val text = input.trim()
        if (text.isEmpty()) return
        // Offline local commands need no API key (v1.5.4).
        if (!container.isLocalCommand(text) &&
            OnboardingLogic.needsApiKeyPrompt(hasKey)
        ) {
            keyPrompt = true
            return
        }
        input = ""
        sheetOpen = true
        container.handleUserText(text)
    }

    fun sendQuickPrompt(text: String) {
        if (OnboardingLogic.needsApiKeyPrompt(hasKey)) {
            keyPrompt = true
            return
        }
        sheetOpen = true
        if (connection != ConnectionState.CONNECTED) {
            container.connectLive()
        }
        client.sendText(text)
    }

    ShadowBackdrop {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            TopBar(
                palette = palette,
                connection = connection,
                hasKey = hasKey,
                onStatusPill = {
                    if (!hasKey) onOpenApiKeySettings()
                    else toggleVoice()
                },
                onOpenSettings = onOpenSettings
            )
            Box(modifier = Modifier.weight(1f)) {
                when {
                    toolsOpen -> ToolsContent(
                        palette = palette,
                        accessibilityActive = accessibilityHealthy,
                        accessibilityStatusText =
                            accessibilityHealth?.statusText(),
                        reconnectBanner = reconnectBanner,
                        safetyLog = safetyLog
                    )
                    tab == NovaTab.HOME -> HomeContent(
                        palette = palette,
                        greeting = OnboardingLogic.greeting(
                            Calendar.getInstance()
                                .get(Calendar.HOUR_OF_DAY)
                        ),
                        connection = connection,
                        wakeStatus = wakeStatus,
                        accessibilityActive = accessibilityHealthy,
                        micActive = micActive,
                        speaking = speaking,
                        amplitude = maxOf(micAmplitude, playbackAmplitude),
                        error = error,
                        accessibilityNeeded = accessibilityNeeded,
                        confirmation = confirmation,
                        keyPrompt = keyPrompt,
                        onStudy = onOpenStudy,
                        onTools = { toolsOpen = true },
                        onApps = {
                            sendQuickPrompt(
                                "Mere phone ke main apps batao, " +
                                    "aur poochho kaunsa kholun."
                            )
                        },
                        onFocus = {
                            sendQuickPrompt(
                                "Focus mode: mujhe ek kaam par focus " +
                                    "karne me madad karo. Pehle poochho " +
                                    "kaunsa kaam hai, phir chhota sa " +
                                    "plan aur pehla step batao."
                            )
                        },
                        onVoiceCard = { toggleVoice() },
                        // Control card (Setup/Active) opens the
                        // permission checklist: live badges for
                        // every required/optional permission,
                        // Accessibility row leads to Settings.
                        onControlCard = { onOpenPermissions() },
                        onDismissError = { client.clearError() },
                        onRetryError = {
                            client.clearError()
                            container.connectLive()
                            client.retry()
                        },
                        onDismissAccessibility = {
                            client.clearAccessibilityBanner()
                            // Pre-flight guard: informs the user
                            // and opens Accessibility Settings
                            // when screen control is unavailable.
                            ensureAccessibilityForScreenControl(context)
                        },
                        onDismissConfirmation = {
                            client.clearConfirmation()
                        },
                        broadcastBanner = adminSyncState.banner,
                        onDismissBroadcastBanner = {
                            container.adminSyncManager.dismissBanner()
                        },
                        onDismissKeyPrompt = { keyPrompt = false },
                        onAddKey = {
                            keyPrompt = false
                            onOpenApiKeySettings()
                        }
                    )
                    tab == NovaTab.CAMERA ->
                        CameraScreen(container = container)
                    tab == NovaTab.BRAIN ->
                        BrainScreen(container = container)
                    else -> ChatScreen(
                        container = container,
                        onOpenSettings = onOpenSettings
                    )
                }
            }
            if (tab == NovaTab.HOME && !toolsOpen) {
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
            // Quick input on Home only; Chat has its own input,
            // Settings opens from the top-bar icon.
            if (NovaNavLogic.showHomeInput(tab, toolsOpen)) {
                InputBar(
                    palette = palette,
                    value = input,
                    onValueChange = {
                        input = it
                        if (it.isNotEmpty()) sheetOpen = true
                    },
                    onSend = { sendInput() }
                )
            }
            BottomDock(
                palette = palette,
                tab = tab,
                micActive = micActive,
                speaking = speaking,
                onSelect = { selected ->
                    tab = selected
                    toolsOpen =
                        NovaNavLogic.toolsOpenAfterSelect(selected)
                },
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
    connection: ConnectionState,
    hasKey: Boolean,
    onStatusPill: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 22.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(14.dp)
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
                fontWeight = FontWeight.Bold
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusPill(palette, connection, hasKey, onStatusPill)
            Spacer(Modifier.size(10.dp))
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .shadow(6.dp, CircleShape)
                    .clip(CircleShape)
                    .background(palette.card)
                    .clickable { onOpenSettings() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = "Settings",
                    tint = palette.textPrimary
                )
            }
        }
    }
}

@Composable
private fun HomeContent(
    palette: ShadowPalette,
    greeting: String,
    connection: ConnectionState,
    wakeStatus: com.shadow.agent.invocation.WakeWordRuntime.Status,
    accessibilityActive: Boolean,
    micActive: Boolean,
    speaking: Boolean,
    amplitude: Float,
    error: String?,
    accessibilityNeeded: Boolean,
    confirmation: String?,
    keyPrompt: Boolean,
    broadcastBanner: BroadcastBanner? = null,
    onDismissBroadcastBanner: () -> Unit = {},
    onStudy: () -> Unit,
    onTools: () -> Unit,
    onApps: () -> Unit,
    onFocus: () -> Unit,
    onVoiceCard: () -> Unit,
    onControlCard: () -> Unit,
    onDismissError: () -> Unit,
    onRetryError: () -> Unit,
    onDismissAccessibility: () -> Unit,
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
            .padding(horizontal = 22.dp)
    ) {
        Text(
            greeting,
            color = palette.textPrimary,
            fontSize = 21.sp,
            fontWeight = FontWeight.SemiBold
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
        Text(
            when {
                wakePulse -> "Hey Nova suna gaya!"
                speaking -> "Nova bol raha hai..."
                micActive -> "Sun raha hun, bolo..."
                connection == ConnectionState.CONNECTED ->
                    "Live connected. Mic dabao aur baat karo."
                else -> "Mic dabao, Nova se baat karo."
            },
            color = palette.textSecondary,
            fontSize = 14.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            QuickPill(
                palette, Icons.Filled.School, "Study",
                Modifier.weight(1f), onStudy
            )
            QuickPill(
                palette, Icons.Filled.Apps, "Apps",
                Modifier.weight(1f), onApps
            )
            QuickPill(
                palette, Icons.Filled.CenterFocusStrong, "Focus",
                Modifier.weight(1f), onFocus
            )
        }
        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatusCard(
                palette = palette,
                icon = Icons.Filled.Mic,
                title = "Voice",
                value = when {
                    connection == ConnectionState.CONNECTED -> "Live"
                    wakeStatus.running -> "Listening"
                    else -> "Standby"
                },
                detail = when {
                    connection == ConnectionState.CONNECTED ->
                        "Gemini"
                    wakeStatus.running -> "Hey Nova"
                    else -> wakeStatus.reason
                },
                modifier = Modifier.weight(1f),
                onClick = onVoiceCard
            )
            StatusCard(
                palette = palette,
                icon = Icons.Filled.TouchApp,
                title = "Control",
                value = if (accessibilityActive) "Active" else "Setup",
                detail = "Hands-free",
                modifier = Modifier.weight(1f),
                onClick = onControlCard
            )
        }
        Spacer(Modifier.height(12.dp))
        SoftCard(
            modifier = Modifier.fillMaxWidth(),
            onClick = onStudy
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(palette.accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.School,
                        contentDescription = null,
                        tint = palette.accent
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 14.dp)
                ) {
                    Text(
                        "Study",
                        color = palette.textSecondary,
                        fontSize = 12.sp
                    )
                    Text(
                        "Teacher AI",
                        color = palette.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "Ready",
                        color = palette.textSecondary,
                        fontSize = 12.sp
                    )
                }
                Icon(
                    Icons.Filled.ChevronRight,
                    contentDescription = "Open Study Mode",
                    tint = palette.textSecondary
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        SoftCard(
            modifier = Modifier.fillMaxWidth(),
            onClick = onTools
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(palette.accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.Build,
                        contentDescription = null,
                        tint = palette.accent
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 14.dp)
                ) {
                    Text(
                        "Tools",
                        color = palette.textSecondary,
                        fontSize = 12.sp
                    )
                    Text(
                        "Nova ke saare tools",
                        color = palette.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "History ab Brain tab me hai",
                        color = palette.textSecondary,
                        fontSize = 12.sp
                    )
                }
                Icon(
                    Icons.Filled.ChevronRight,
                    contentDescription = "Open Tools",
                    tint = palette.textSecondary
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
        if (accessibilityNeeded) {
            Spacer(Modifier.height(16.dp))
            BannerCard(
                palette = palette,
                text = "Screen control ke liye Accessibility on karo.",
                actionLabel = "Open Settings",
                onAction = onDismissAccessibility,
                onDismiss = onDismissAccessibility
            )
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
        // Bottom clearance; content scrolls free above input + dock,
        // which sit below this area and never overlay the cards.
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun StatusPill(
    palette: ShadowPalette,
    connection: ConnectionState,
    hasKey: Boolean,
    onClick: () -> Unit
) {
    val (label, dot) = when {
        !hasKey -> "Add API Key" to ShadowAmber
        connection == ConnectionState.CONNECTED ->
            "Live Ready" to ShadowOfflineGreen
        connection == ConnectionState.CONNECTING ->
            "Connecting..." to ShadowAmber
        connection == ConnectionState.ERROR ->
            "Error — Retry" to ShadowCoral
        else -> "Live Ready" to palette.textSecondary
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
            fontWeight = FontWeight.Medium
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
            .padding(vertical = 13.dp),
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
private fun StatusCard(
    palette: ShadowPalette,
    icon: ImageVector,
    title: String,
    value: String,
    detail: String,
    modifier: Modifier,
    onClick: () -> Unit
) {
    SoftCard(modifier = modifier, onClick = onClick) {
        Column {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(palette.accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = palette.accent,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(title, color = palette.textSecondary, fontSize = 12.sp)
            Spacer(Modifier.height(3.dp))
            // Value/detail wrap or ellipsize cleanly — never
            // hard-clipped mid-glyph ("Listening" / "Hey Nova"
            // tag and long standby reasons stay readable).
            Text(
                value,
                color = palette.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                detail,
                color = palette.textSecondary,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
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

@Composable
private fun InputBar(
    palette: ShadowPalette,
    value: String,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = {
                Text(
                    "Nova se kuch bhi poocho...",
                    color = palette.textSecondary
                )
            },
            singleLine = true,
            shape = RoundedCornerShape(50),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = palette.textPrimary,
                unfocusedTextColor = palette.textPrimary,
                focusedBorderColor = Color.Transparent,
                unfocusedBorderColor = Color.Transparent,
                focusedContainerColor = palette.input,
                unfocusedContainerColor = palette.input,
                cursorColor = palette.accent
            ),
            modifier = Modifier
                .weight(1f)
                .shadow(8.dp, RoundedCornerShape(50))
        )
        Spacer(Modifier.size(10.dp))
        Box(
            modifier = Modifier
                .size(52.dp)
                .shadow(10.dp, CircleShape)
                .clip(CircleShape)
                .background(palette.accent)
                .clickable { onSend() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.Send,
                contentDescription = "Send",
                tint = palette.onAccent
            )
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
                NovaNavLogic.isSelected(tab, NovaTab.HOME)
            ) { onSelect(NovaTab.HOME) }
            DockItem(
                palette, Icons.Filled.PhotoCamera,
                NovaTab.CAMERA.label,
                NovaNavLogic.isSelected(tab, NovaTab.CAMERA)
            ) { onSelect(NovaTab.CAMERA) }
            Spacer(Modifier.size(64.dp))
            DockItem(
                palette, Icons.Filled.Psychology,
                NovaTab.BRAIN.label,
                NovaNavLogic.isSelected(tab, NovaTab.BRAIN)
            ) { onSelect(NovaTab.BRAIN) }
            DockItem(
                palette, Icons.Filled.Chat, NovaTab.CHAT.label,
                NovaNavLogic.isSelected(tab, NovaTab.CHAT)
            ) { onSelect(NovaTab.CHAT) }
        }
        // Raised center mic: blue in light, amber/coral in dark.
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
                        listOf(palette.accent, palette.accentDeep)
                    )
                )
                .clickable { onMic() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (micActive || speaking) Icons.Filled.Stop
                else Icons.Filled.Mic,
                contentDescription = "Voice",
                tint = palette.onAccent,
                modifier = Modifier.size(30.dp)
            )
        }
    }
}

@Composable
private fun DockItem(
    palette: ShadowPalette,
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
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

@Composable
private fun ToolsContent(
    palette: ShadowPalette,
    accessibilityActive: Boolean,
    safetyLog: List<String>,
    accessibilityStatusText: String? = null,
    reconnectBanner: Boolean = false
) {
    val tools = listOf(
        "open_app" to "Naam se app kholo",
        "go_home" to "Home screen par jao",
        "go_back" to "Back dabao",
        "scroll" to "Screen scroll karo",
        "tap_element" to "Button ya item tap karo",
        "type_text" to "Text type karke search/submit karo",
        "get_screen_elements" to "Screen par kya hai, khud dekho",
        "press_enter" to "Enter/Search dabao",
        "scroll_and_find" to "Scroll karke item dhundho",
        "web_search" to "Web par search karo",
        "see_screen" to "Screen ko visually dekho",
        "tap_coordinates" to "Exact jagah tap karo",
        "long_press" to "Item long-press karo",
        "swipe_gesture" to "Swipe gesture karo",
        "system_action" to "Flashlight, volume, notifications",
        "set_alarm" to "Alarm lagao",
        "set_timer" to "Timer lagao",
        "open_url" to "Link browser me kholo",
        "open_settings" to "Settings kholo",
        "toggle_mobile_data" to "Mobile data on/off (verified)",
        "toggle_hotspot" to "Hotspot on/off (verified)",
        "youtube_search" to "YouTube par seedha search",
        "maps_navigate" to "Maps navigation shuru karo",
        "prepare_call" to "Call draft (khud call nahi karta)",
        "prepare_sms" to "SMS draft (khud send nahi karta)",
        "prepare_whatsapp" to "WhatsApp draft (khud send nahi)",
        "open_system_panel" to "Wi-Fi/volume panel kholo",
        "save_study_profile" to "Study profile yaad rakho",
        "get_unread_notifications" to "Notifications padho (redacted)",
        "reply_notification" to "Notification ka reply (confirm karke)",
        "media_control" to "Music play/pause/next",
        "run_routine" to "Routine chalao (Study Time...)",
        "create_routine" to "Apni routine banao",
        "get_device_context" to "Battery/network haal",
        "read_clipboard_for_user" to "Copy kiya text padho (bolne par)",
        "submit_active_input" to "Send/Post button dabao",
        "save_study_flashcard" to "Revision flashcard save karo",
        "start_revision_quiz" to "SM-2 revision quiz lo",
        "extract_text_from_image" to "Photo/screen se text nikalo (OCR)",
        "get_focus_stats" to "Aaj ka screen time / focus",
        "scan_qr_code" to "QR scan karo (bina camera permission)",
        "set_nova_language" to "Language badlo (Hinglish/Hindi/English)",
        "set_study_dnd" to "Study Focus DND on/off (priority only)",
        "pomodoro_timer" to "Study Pomodoro focus timer (25/5, 50/10)",
        "type_and_submit" to "Type karke ek hi step me submit karo",
        "open_app_and_wait" to "App kholo aur screen ready hone tak ruko",
        "global_action" to "Home/back/recents/notifications/lock screen",
        "element_action" to "Double-tap, slider, expand/collapse, dismiss",
        "gesture" to "Drag, swipe, pinch zoom gesture",
        "device_control" to "Volume, brightness, auto-rotate, flashlight",
        "toggle_connectivity" to "Wi-Fi/data/Bluetooth/hotspot/location toggle",
        "prepare_email" to "Email draft banao (send nahi hota)",
        "create_calendar_event" to "Calendar event draft kholo",
        "lock_phone" to "Phone lock karo (verified)",
        "unlock_phone" to "Saved PIN/pattern se phone unlock karo",
        "nova_sleep" to "Nova ko standby me bhejo (so jao)",
        "device_settings" to "Settings toggle/volume/brightness/health (read-before-toggle)",
        "alarm_control" to "Alarm/timer list, on/off, delete, snooze",
        "contacts_comms" to "Contact dhundho, call/dial/SMS draft, call log",
        "notification_control" to "Notifications summary/reply/dismiss/share",
        "social_control" to "WhatsApp/Telegram/Instagram draft/send (header verified)",
        "browser_control" to "Browser open/search/tabs/find/read/click/fill",
        "everyday_control" to "YouTube/music/maps/calendar/notes/files/shopping guard",
        "edit_text" to "Focused field me exact word/sentence edit, undo/redo",
        "select_text" to "Word/phrase/all select, copy/cut, multi-select"
    )
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp)
    ) {
        Text(
            "Tools",
            color = palette.textPrimary,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            accessibilityStatusText ?: if (accessibilityActive) {
                "Accessibility Active hai — saare tools ready hain."
            } else {
                "Accessibility off hai — voice chalega, screen " +
                    "control ke liye Settings se on karo."
            },
            color = palette.textSecondary,
            fontSize = 14.sp
        )
        if (reconnectBanner) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Update ke baad Accessibility reconnect chahiye: " +
                    "Settings > Accessibility me Nova ko OFF " +
                    "karke dobara ON karo.",
                color = palette.accent,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        Spacer(Modifier.height(16.dp))
        tools.forEach { (name, desc) ->
            SoftCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Filled.Build,
                        contentDescription = null,
                        tint = palette.accent
                    )
                    Column(modifier = Modifier.padding(start = 12.dp)) {
                        Text(
                            name,
                            color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            desc,
                            color = palette.textSecondary,
                            fontSize = 13.sp
                        )
                    }
                }
            }
        }
        // Routines + pin-to-home (v1.5.5)
        val pinContext = LocalContext.current
        val routines = remember(pinContext) {
            runCatching {
                RoutinesStore(pinContext).loadAll()
            }.getOrDefault(emptyList())
        }
        var pinMessage by remember { mutableStateOf<String?>(null) }
        if (routines.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                "Routines",
                color = palette.textPrimary,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))
            routines.forEach { routine ->
                SoftCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                ) {
                    Row(
                        verticalAlignment =
                            Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                routine.name,
                                color = palette.textPrimary,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                routine.steps.joinToString(", ") {
                                    it.tool
                                },
                                color = palette.textSecondary,
                                fontSize = 13.sp
                            )
                        }
                        Text(
                            "Pin to Home",
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clickable {
                                pinMessage = if (
                                    NovaShortcuts
                                        .requestPinRoutine(
                                            pinContext,
                                            routine.name
                                        )
                                ) {
                                    "Launcher se pin confirm karo."
                                } else {
                                    "Is launcher par pin " +
                                        "support nahi hai."
                                }
                            }
                        )
                    }
                }
            }
            pinMessage?.let { msg ->
                Text(
                    msg,
                    color = palette.textSecondary,
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(8.dp))
            }
        }
        if (safetyLog.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                "SafetyGate recent decisions",
                color = palette.textPrimary,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))
            safetyLog.take(10).forEach { entry ->
                Text(
                    entry,
                    color = palette.textSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(bottom = 6.dp)
                )
            }
        }
        // Clearance above the bottom dock; every card scrolls free.
        Spacer(Modifier.height(24.dp))
    }
}
