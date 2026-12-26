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
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.shadow.agent.AppContainer
import com.shadow.agent.core.OnboardingLogic
import com.shadow.agent.live.ChatMessage
import com.shadow.agent.live.ChatRole
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.ui.common.ShadowBackdrop
import com.shadow.agent.ui.common.SoftCard
import com.shadow.agent.ui.common.isAccessibilityEnabled
import com.shadow.agent.ui.common.openAccessibilitySettings
import com.shadow.agent.ui.theme.ShadowAmber
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowCoral
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowSurfaceRaised
import com.shadow.agent.ui.theme.ShadowSurfaceSoft
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import com.shadow.agent.ui.update.UpdateBannerPill
import com.shadow.agent.ui.update.UpdateBottomSheet
import java.util.Calendar
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay

enum class HomeSection { HOME, HISTORY, TOOLS }

/**
 * v1.2.0 companion Home: greeting, living orb, quick pills, real status
 * cards, floating input, transcript sheet and 5-slot dock.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    container: AppContainer,
    onOpenSettings: () -> Unit,
    onOpenApiKeySettings: () -> Unit = onOpenSettings
) {
    val context = LocalContext.current
    val client = container.geminiLiveClient
    val connection by client.connectionState.collectAsState()
    val messages by client.messages.collectAsState()
    val error by client.errorMessage.collectAsState()
    val micActive by client.micActive.collectAsState()
    val accessibilityNeeded by client.accessibilityNeeded.collectAsState()
    val confirmation by client.confirmationNeeded.collectAsState()
    val accessibilityConnected by container.accessibilityConnected
        .collectAsState()
    val prefs by container.preferencesStore.preferences
        .collectAsState(initial = null)
    val micAmplitude by container.audioEngine.micAmplitude.collectAsState()
    val playbackAmplitude by container.audioEngine.playbackAmplitude
        .collectAsState()
    val speaking by container.audioEngine.isSpeaking.collectAsState()
    val safetyLog by container.toolExecutor.safetyLog.collectAsState()
    val updateState by container.appUpdateManager.uiState.collectAsState()

    var section by remember { mutableStateOf(HomeSection.HOME) }
    var input by remember { mutableStateOf("") }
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

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (connection == ConnectionState.CONNECTED) client.startMic()
        } else {
            client.reportMicPermissionDenied()
        }
    }

    fun micGranted() = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    fun toggleVoice() {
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
        if (OnboardingLogic.needsApiKeyPrompt(hasKey)) {
            keyPrompt = true
            return
        }
        input = ""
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
            TopBar(onMenu = { section = HomeSection.TOOLS },
                onSettings = onOpenSettings)
            Box(modifier = Modifier.weight(1f)) {
                when (section) {
                    HomeSection.HOME -> HomeContent(
                        greeting = OnboardingLogic.greeting(
                            Calendar.getInstance()
                                .get(Calendar.HOUR_OF_DAY)
                        ),
                        connection = connection,
                        hasKey = hasKey,
                        model = prefs?.liveModel ?: "gemini-4-live",
                        accessibilityActive = accessibilityConnected ||
                            isAccessibilityEnabled(context),
                        micActive = micActive,
                        speaking = speaking,
                        amplitude = maxOf(micAmplitude, playbackAmplitude),
                        error = error,
                        accessibilityNeeded = accessibilityNeeded,
                        confirmation = confirmation,
                        keyPrompt = keyPrompt,
                        onStatusPill = {
                            if (!hasKey) onOpenApiKeySettings()
                            else toggleVoice()
                        },
                        onApps = {
                            if (OnboardingLogic.needsApiKeyPrompt(hasKey)) {
                                keyPrompt = true
                            } else {
                                sheetOpen = true
                                if (connection !=
                                    ConnectionState.CONNECTED
                                ) container.connectLive()
                                client.sendText(
                                    "Mere phone ke main apps batao, " +
                                        "aur poochho kaunsa kholun."
                                )
                            }
                        },
                        onSettingsPill = onOpenSettings,
                        onVoicePill = { toggleVoice() },
                        onControlCard = {
                            if (!accessibilityConnected) {
                                openAccessibilitySettings(context)
                            }
                        },
                        onApiKeyCard = onOpenApiKeySettings,
                        onDismissError = { client.clearError() },
                        onRetryError = {
                            client.clearError()
                            container.connectLive()
                            client.retry()
                        },
                        onDismissAccessibility = {
                            client.clearAccessibilityBanner()
                            openAccessibilitySettings(context)
                        },
                        onDismissConfirmation = {
                            client.clearConfirmation()
                        },
                        onDismissKeyPrompt = { keyPrompt = false },
                        onAddKey = {
                            keyPrompt = false
                            onOpenApiKeySettings()
                        }
                    )
                    HomeSection.HISTORY -> HistoryContent(messages)
                    HomeSection.TOOLS -> ToolsContent(
                        accessibilityActive = accessibilityConnected,
safetyLog = safetyLog
                    )
                }
            }
            if (section == HomeSection.HOME) {
                UpdateBannerPill(
                    uiState = updateState,
                    onClick = { updateSheetOpen = true },
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 8.dp)
                )
            }
            if (section == HomeSection.HOME ||
                section == HomeSection.HISTORY
            ) {
                InputBar(
                    value = input,
                    onValueChange = {
                        input = it
                        if (it.isNotEmpty()) sheetOpen = true
                    },
                    onSend = { sendInput() }
                )
            }
            BottomDock(
                section = section,
                micActive = micActive,
                speaking = speaking,
                onHome = { section = HomeSection.HOME },
                onHistory = { section = HomeSection.HISTORY },
                onMic = { toggleVoice() },
                onTools = { section = HomeSection.TOOLS },
                onSettings = onOpenSettings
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
            containerColor = ShadowSurfaceSoft
        ) {
            error?.let { err ->
                Box(Modifier.padding(horizontal = 20.dp)) {
                    BannerCard(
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
private fun TopBar(onMenu: () -> Unit, onSettings: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircleIconButton(Icons.Filled.Menu, "Menu", onMenu)
        Text(
            "SHADOW", color = ShadowTextPrimary, fontSize = 17.sp,
            fontWeight = FontWeight.Bold, letterSpacing = 3.sp
        )
        CircleIconButton(Icons.Filled.Settings, "Settings", onSettings)
    }
}

@Composable
private fun CircleIconButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(46.dp)
            .shadow(8.dp, CircleShape)
            .clip(CircleShape)
            .background(ShadowSurfaceSoft)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = description,
            tint = ShadowTextPrimary)
    }
}

@Composable
private fun HomeContent(
    greeting: String,
    connection: ConnectionState,
    hasKey: Boolean,
    model: String,
    accessibilityActive: Boolean,
    micActive: Boolean,
    speaking: Boolean,
    amplitude: Float,
    error: String?,
    accessibilityNeeded: Boolean,
    confirmation: String?,
    keyPrompt: Boolean,
    onStatusPill: () -> Unit,
    onApps: () -> Unit,
    onSettingsPill: () -> Unit,
    onVoicePill: () -> Unit,
    onControlCard: () -> Unit,
    onApiKeyCard: () -> Unit,
    onDismissError: () -> Unit,
    onRetryError: () -> Unit,
    onDismissAccessibility: () -> Unit,
    onDismissConfirmation: () -> Unit,
    onDismissKeyPrompt: () -> Unit,
    onAddKey: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                greeting, color = ShadowTextPrimary, fontSize = 21.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            StatusPill(connection, hasKey, onStatusPill)
        }
        Spacer(Modifier.height(10.dp))
        LivingOrb(
            micActive = micActive, speaking = speaking,
            amplitude = amplitude,
            modifier = Modifier
                .fillMaxWidth()
                .height(205.dp)
        )
        Text(
            when {
                speaking -> "Shadow bol raha hai..."
                micActive -> "Sun raha hun, bolo..."
                connection == ConnectionState.CONNECTED ->
                    "Live connected. Mic dabao aur baat karo."
                else -> "Mic dabao, Shadow se baat karo."
            },
            color = ShadowTextSecondary, fontSize = 14.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            QuickPill(Icons.Filled.Apps, "Apps", Modifier.weight(1f), onApps)
            QuickPill(
                Icons.Filled.Settings, "Settings",
                Modifier.weight(1f), onSettingsPill
            )
            QuickPill(Icons.Filled.Mic, "Voice", Modifier.weight(1f),
                onVoicePill)
        }
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatusCard(
                title = "Voice",
                value = if (connection == ConnectionState.CONNECTED) {
                    "Connected"
                } else {
                    "Standby"
                },
                detail = model,
                modifier = Modifier.weight(1f),
                onClick = onVoicePill
            )
            StatusCard(
                title = "Control",
                value = if (accessibilityActive) "Active" else "Setup",
                detail = "Accessibility",
                modifier = Modifier.weight(1f),
                onClick = onControlCard
            )
            StatusCard(
                title = "API Key",
                value = if (hasKey) "Verified" else "Missing",
                detail = if (hasKey) "Saved securely" else "Tap to add",
                modifier = Modifier.weight(1f),
                onClick = onApiKeyCard
            )
        }
        if (keyPrompt) {
            Spacer(Modifier.height(16.dp))
            BannerCard(
                text = "Pehle Gemini API key add karo, phir voice " +
                    "aur chat chalega.",
                actionLabel = "Add API Key",
                onAction = onAddKey,
                onDismiss = onDismissKeyPrompt
            )
        }
        error?.let {
            Spacer(Modifier.height(16.dp))
            BannerCard(it, "Retry", onRetryError, onDismissError)
        }
        if (accessibilityNeeded) {
            Spacer(Modifier.height(16.dp))
            BannerCard(
                text = "Screen control ke liye Accessibility on karo.",
                actionLabel = "Open Settings",
                onAction = onDismissAccessibility,
                onDismiss = onDismissAccessibility
            )
        }
        confirmation?.let {
            Spacer(Modifier.height(16.dp))
            BannerCard(
                text = "Confirmation chahiye: $it",
                actionLabel = "Samajh gaya",
                onAction = onDismissConfirmation,
                onDismiss = onDismissConfirmation
            )
        }
        // Clearance so cards/banners never clip behind the
        // floating input bar + dock on short screens.
        Spacer(Modifier.height(110.dp))
    }
}

@Composable
private fun StatusPill(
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
        else -> "Live Ready" to ShadowTextSecondary
    }
    Row(
        modifier = Modifier
            .shadow(6.dp, RoundedCornerShape(50))
            .clip(RoundedCornerShape(50))
            .background(ShadowSurfaceSoft)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(8.dp).clip(CircleShape).background(dot)
        )
        Text(
            "  $label", color = ShadowTextPrimary, fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun QuickPill(
    icon: ImageVector,
    label: String,
    modifier: Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .shadow(8.dp, RoundedCornerShape(50))
            .clip(RoundedCornerShape(50))
            .background(ShadowSurfaceSoft)
            .clickable { onClick() }
            .padding(vertical = 13.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = label, tint = ShadowAmber,
            modifier = Modifier.size(18.dp))
        Text(
            "  $label", color = ShadowTextPrimary, fontSize = 14.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun StatusCard(
    title: String,
    value: String,
    detail: String,
    modifier: Modifier,
    onClick: () -> Unit
) {
    SoftCard(modifier = modifier, onClick = onClick) {
        Column {
            Text(title, color = ShadowTextSecondary, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                value, color = ShadowTextPrimary, fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1, softWrap = false
            )
            Spacer(Modifier.height(3.dp))
            Text(detail, color = ShadowTextSecondary, fontSize = 11.sp,
                maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun BannerCard(
    text: String,
    actionLabel: String,
    onAction: () -> Unit,
    onDismiss: () -> Unit
) {
    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Text(text, color = ShadowTextPrimary, fontSize = 14.sp,
                lineHeight = 20.sp)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    actionLabel, color = ShadowAmber,
                    fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    modifier = Modifier.clickable { onAction() }
                )
                Text(
                    "Band karo", color = ShadowTextSecondary,
                    fontSize = 14.sp,
                    modifier = Modifier.clickable { onDismiss() }
                )
            }
        }
    }
}

/** Living obsidian orb with amber/coral aura and orbital particles. */
@Composable
private fun LivingOrb(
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
        // Pulsating warm aura.
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    ShadowCoral.copy(alpha = 0.35f + amplitude * 0.3f),
                    ShadowAmber.copy(alpha = 0.18f),
                    Color.Transparent
                ),
                center = center,
                radius = radius * 2.1f
            ),
            radius = radius * 2.1f,
            center = center
        )
        // Orbital rings.
        for (ring in 0..2) {
            val ringRadius = radius * (1.25f + ring * 0.22f)
            drawCircle(
                color = ShadowAmber.copy(alpha = 0.20f - ring * 0.05f),
                radius = ringRadius,
                center = center,
                style = Stroke(width = 1.5f)
            )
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
                    color = if (i % 3 == 0) ShadowCoral else ShadowAmber,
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
                    "Shadow se kuch bhi poocho...",
                    color = ShadowTextSecondary
                )
            },
            singleLine = true,
            shape = RoundedCornerShape(50),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = ShadowTextPrimary,
                unfocusedTextColor = ShadowTextPrimary,
                focusedBorderColor = Color.Transparent,
                unfocusedBorderColor = Color.Transparent,
                focusedContainerColor = ShadowSurfaceSoft,
                unfocusedContainerColor = ShadowSurfaceSoft,
                cursorColor = ShadowAmber
            ),
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.size(10.dp))
        Box(
            modifier = Modifier
                .size(52.dp)
                .shadow(10.dp, CircleShape)
                .clip(CircleShape)
                .background(ShadowAmber)
                .clickable { onSend() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.Send, contentDescription = "Send",
                tint = ShadowBackground
            )
        }
    }
}

@Composable
private fun BottomDock(
    section: HomeSection,
    micActive: Boolean,
    speaking: Boolean,
    onHome: () -> Unit,
    onHistory: () -> Unit,
    onMic: () -> Unit,
    onTools: () -> Unit,
    onSettings: () -> Unit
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
                .background(ShadowSurfaceSoft)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            DockItem(
                Icons.Filled.Home, "Home",
                section == HomeSection.HOME, onHome
            )
            DockItem(
                Icons.Filled.History, "History",
                section == HomeSection.HISTORY, onHistory
            )
            Spacer(Modifier.size(64.dp))
            DockItem(
                Icons.Filled.Build, "Tools",
                section == HomeSection.TOOLS, onTools
            )
            DockItem(Icons.Filled.Settings, "Settings", false, onSettings)
        }
        // Raised glowing center mic.
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .offset(y = (-18).dp)
                .size(68.dp)
                .shadow(
                    18.dp, CircleShape,
                    ambientColor = ShadowAmber, spotColor = ShadowCoral
                )
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        listOf(ShadowCoral, ShadowAmber)
                    )
                )
                .clickable { onMic() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (micActive || speaking) Icons.Filled.Stop
                else Icons.Filled.Mic,
                contentDescription = "Voice",
                tint = ShadowBackground,
                modifier = Modifier.size(30.dp)
            )
        }
    }
}

@Composable
private fun DockItem(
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
            icon, contentDescription = label,
            tint = if (selected) ShadowAmber else ShadowTextSecondary
        )
        Text(
            label, fontSize = 11.sp,
            color = if (selected) ShadowAmber else ShadowTextSecondary
        )
    }
}

@Composable
private fun TranscriptList(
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
                color = ShadowTextSecondary, fontSize = 14.sp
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
            ChatBubble(message)
        }
    }
}

@Composable
private fun ChatBubble(message: ChatMessage) {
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
                    if (isUser) ShadowAmber.copy(alpha = 0.18f)
                    else ShadowSurfaceRaised
                )
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
                message.text + if (message.partial) " ..." else "",
                color = ShadowTextPrimary, fontSize = 15.sp,
                lineHeight = 21.sp
            )
        }
    }
}

@Composable
private fun HistoryContent(messages: List<ChatMessage>) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 22.dp)
    ) {
        Text(
            "History", color = ShadowTextPrimary, fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(14.dp))
        TranscriptList(
            messages = messages,
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
private fun ToolsContent(
    accessibilityActive: Boolean,
    safetyLog: List<String>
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
        "open_settings" to "Settings kholo"
    )
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp)
    ) {
        Text(
            "Tools", color = ShadowTextPrimary, fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            if (accessibilityActive) {
                "Accessibility Active hai — saare tools ready hain."
            } else {
                "Accessibility off hai — voice chalega, screen " +
                    "control ke liye Settings se on karo."
            },
            color = ShadowTextSecondary, fontSize = 14.sp
        )
        Spacer(Modifier.height(16.dp))
        tools.forEach { (name, desc) ->
            SoftCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Filled.Build, contentDescription = null,
                        tint = ShadowAmber
                    )
                    Column(modifier = Modifier.padding(start = 12.dp)) {
                        Text(
                            name, color = ShadowTextPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            desc, color = ShadowTextSecondary,
                            fontSize = 13.sp
                        )
                    }
                }
            }
        }
        if (safetyLog.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                "SafetyGate recent decisions",
                color = ShadowTextPrimary, fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))
            safetyLog.take(10).forEach { entry ->
                Text(
                    entry, color = ShadowTextSecondary, fontSize = 12.sp,
                    modifier = Modifier.padding(bottom = 6.dp)
                )
            }
        }
        // Clearance above the bottom dock; every card scrolls free.
        Spacer(Modifier.height(110.dp))
    }
}
