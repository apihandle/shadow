package com.shadow.agent.ui.onboarding

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.shadow.agent.AppContainer
import com.shadow.agent.core.HardwareProfile
import com.shadow.agent.core.TurboDownloader
import com.shadow.agent.overlay.CursorTheme
import com.shadow.agent.ui.theme.ShadowAccent
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowBorder
import com.shadow.agent.ui.theme.ShadowCard
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowProgressBar
import com.shadow.agent.ui.theme.ShadowSegmentedControl
import com.shadow.agent.ui.theme.ShadowSurface
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import com.shadow.agent.ui.theme.formatBytes
import com.shadow.agent.ui.theme.formatSpeed
import kotlinx.coroutines.launch

/**
 * Four-step first-launch wizard with real device data: detected hardware,
 * recommended offline downloads with live TurboDownloader progress,
 * permission deep links (including the Android 13+ Restricted Settings
 * helper), and micro-pointer style choice.
 */
@Composable
fun OnboardingScreen(
    container: AppContainer,
    onFinished: () -> Unit
) {
    val preferences by container.preferencesStore.preferences
        .collectAsState(initial = null)
    var step by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val detectedProfile = remember { container.hardwareProfiler.profile() }
    val profile = preferences?.hardwareProfile ?: detectedProfile

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ShadowBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        Text(
            text = "Shadow",
            style = MaterialTheme.typography.headlineMedium,
            color = ShadowTextPrimary
        )
        Spacer(modifier = Modifier.height(14.dp))
        // Thin top progress bar.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(ShadowBorder)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth((step + 1) / 4f)
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(ShadowAccent)
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Step ${step + 1} of 4",
            style = MaterialTheme.typography.labelMedium,
            color = ShadowTextSecondary
        )
        Spacer(modifier = Modifier.height(24.dp))

        when (step) {
            0 -> HardwareStep(
                container = container,
                detectedProfile = detectedProfile,
                selectedProfile = profile,
                onSelect = { selected ->
                    scope.launch {
                        container.preferencesStore
                            .setHardwareProfile(selected)
                    }
                }
            )
            1 -> DownloadsStep(container = container, profile = profile)
            2 -> PermissionsStep(container = container)
            else -> CursorStyleStep(
                selectedTheme = CursorTheme.fromName(preferences?.cursorTheme),
                onSelect = { theme ->
                    scope.launch {
                        container.preferencesStore.setCursorTheme(theme.name)
                    }
                }
            )
        }

        Spacer(modifier = Modifier.height(32.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (step > 0) {
                Text(
                    text = "Back",
                    style = MaterialTheme.typography.labelLarge,
                    color = ShadowTextSecondary,
                    modifier = Modifier.clickable { step-- }
                )
            } else {
                Spacer(modifier = Modifier.size(1.dp))
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(ShadowTextPrimary)
                    .clickable {
                        if (step < 3) {
                            step++
                        } else {
                            scope.launch {
                                container.preferencesStore
                                    .setOnboardingCompleted(true)
                                onFinished()
                            }
                        }
                    }
                    .padding(horizontal = 28.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (step < 3) "Continue" else "Start Shadow",
                    style = MaterialTheme.typography.labelLarge,
                    color = ShadowBackground,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
        Spacer(modifier = Modifier.height(24.dp))
    }
}

@Composable
private fun HardwareStep(
    container: AppContainer,
    detectedProfile: HardwareProfile,
    selectedProfile: HardwareProfile,
    onSelect: (HardwareProfile) -> Unit
) {
    val totalRam = remember { container.hardwareProfiler.totalRamBytes() }
    val cores = remember { container.hardwareProfiler.cpuCoreCount() }
    Text(
        text = "Your phone",
        style = MaterialTheme.typography.titleLarge,
        color = ShadowTextPrimary
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = "Shadow runs fully on this device. " +
            "We detected your hardware and picked a profile that " +
            "keeps it fast without draining the battery.",
        style = MaterialTheme.typography.bodyMedium,
        color = ShadowTextSecondary
    )
    Spacer(modifier = Modifier.height(20.dp))
    ShadowCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp)) {
            DetailRow("RAM", formatBytes(totalRam))
            Spacer(modifier = Modifier.height(12.dp))
            DetailRow("CPU cores", cores.toString())
            Spacer(modifier = Modifier.height(12.dp))
            DetailRow(
                "Recommended",
                detectedProfile.name.lowercase()
                    .replaceFirstChar { it.uppercase() }
            )
        }
    }
    Spacer(modifier = Modifier.height(20.dp))
    ShadowSegmentedControl(
        options = listOf(
            HardwareProfile.ECO to "Eco",
            HardwareProfile.BALANCED to "Balanced",
            HardwareProfile.PERFORMANCE to "Performance"
        ),
        selected = selectedProfile,
        onSelect = onSelect
    )
    Spacer(modifier = Modifier.height(10.dp))
    Text(
        text = when (selectedProfile) {
            HardwareProfile.ECO ->
                "Smallest model, 1024 token context, 30fps cursor."
            HardwareProfile.BALANCED ->
                "Recommended balance, 2048 token context, 60fps cursor."
            HardwareProfile.PERFORMANCE ->
                "Largest context, 4096 tokens, 60fps cursor."
        },
        style = MaterialTheme.typography.bodySmall,
        color = ShadowTextSecondary
    )
}

@Composable
private fun DownloadsStep(
    container: AppContainer,
    profile: HardwareProfile
) {
    val downloads by container.turboDownloader.progress.collectAsState()
    val preferences by container.preferencesStore.preferences
        .collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    val registry = container.modelRegistry
    val recommendedLlm = registry.recommendedLlm(profile)
    val selectedVoicePack = preferences?.activeVoicePackId
        ?.let { registry.voicePackById(it) }
        ?: registry.voicePacks.first()

    Text(
        text = "Offline downloads",
        style = MaterialTheme.typography.titleLarge,
        color = ShadowTextPrimary
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = "One language model and one voice pack. " +
            "After this, Shadow works in Airplane Mode. " +
            "Downloads use 8 parallel connections and resume " +
            "automatically if the network drops.",
        style = MaterialTheme.typography.bodyMedium,
        color = ShadowTextSecondary
    )
    Spacer(modifier = Modifier.height(20.dp))

    DownloadCard(
        title = recommendedLlm.name,
        subtitle = "Language model · ${formatBytes(recommendedLlm.sizeBytes)}",
        downloaded = registry.isLlmDownloaded(recommendedLlm),
        progress = downloads[recommendedLlm.id],
        onDownload = {
            runCatching {
                container.turboDownloader.start(
                    TurboDownloader.DownloadRequest(
                        id = recommendedLlm.id,
                        url = recommendedLlm.downloadUrl,
                        targetFile = registry.llmFile(recommendedLlm),
                        expectedSha256 = recommendedLlm.sha256
                    )
                )
            }
            scope.launch {
                container.preferencesStore.setActiveLlmId(recommendedLlm.id)
            }
        },
        onPause = { container.turboDownloader.pause(recommendedLlm.id) },
        onResume = { container.turboDownloader.resume(recommendedLlm.id) }
    )
    Spacer(modifier = Modifier.height(14.dp))

    Text(
        text = "Voice language",
        style = MaterialTheme.typography.labelLarge,
        color = ShadowTextPrimary
    )
    Spacer(modifier = Modifier.height(10.dp))
    ShadowSegmentedControl(
        options = registry.voicePacks.map { spec ->
            spec.id to when (spec.languageCode) {
                "en-IN" -> "Indian English"
                "en-US" -> "US English"
                "hi-IN" -> "Hindi"
                else -> spec.languageCode
            }
        },
        selected = selectedVoicePack.id,
        onSelect = { packId ->
            scope.launch {
                container.preferencesStore.setActiveVoicePackId(packId)
            }
        }
    )
    Spacer(modifier = Modifier.height(14.dp))
    DownloadCard(
        title = selectedVoicePack.name,
        subtitle = "Voice pack · ${formatBytes(selectedVoicePack.sizeBytes)}",
        downloaded = registry.isVoicePackDownloaded(selectedVoicePack),
        progress = downloads[selectedVoicePack.id],
        onDownload = {
            runCatching {
                container.turboDownloader.start(
                    TurboDownloader.DownloadRequest(
                        id = selectedVoicePack.id,
                        url = selectedVoicePack.downloadUrl,
                        targetFile = registry.voicePackZipFile(selectedVoicePack),
                        expectedSha256 = selectedVoicePack.sha256,
                        extractToDirectory = registry
                            .voicePackInstallDirectory(selectedVoicePack)
                    )
                )
            }
            scope.launch {
                container.preferencesStore
                    .setActiveVoicePackId(selectedVoicePack.id)
            }
        },
        onPause = { container.turboDownloader.pause(selectedVoicePack.id) },
        onResume = { container.turboDownloader.resume(selectedVoicePack.id) }
    )
}

@Composable
private fun DownloadCard(
    title: String,
    subtitle: String,
    downloaded: Boolean,
    progress: TurboDownloader.DownloadProgress?,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit
) {
    ShadowCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = ShadowTextPrimary
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = ShadowTextSecondary
                    )
                }
                if (downloaded) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = "Downloaded and verified",
                        tint = ShadowOfflineGreen,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            val downloading = progress != null &&
                (progress.state == TurboDownloader.State.Downloading ||
                    progress.state == TurboDownloader.State.Merging ||
                    progress.state == TurboDownloader.State.Verifying)
            if (downloading && progress != null) {
                Spacer(modifier = Modifier.height(14.dp))
                ShadowProgressBar(
                    fraction = if (progress.totalBytes > 0) {
                        progress.bytesDownloaded.toFloat() /
                            progress.totalBytes.toFloat()
                    } else {
                        0f
                    }
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "${formatBytes(progress.bytesDownloaded)} / " +
                        "${formatBytes(progress.totalBytes)} · " +
                        "${formatSpeed(progress.speedBytesPerSec)} · " +
                        "${progress.activeThreads} connections",
                    style = MaterialTheme.typography.bodySmall,
                    color = ShadowTextSecondary
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            when {
                downloaded -> Text(
                    text = "Downloaded · SHA-256 verified",
                    style = MaterialTheme.typography.labelLarge,
                    color = ShadowOfflineGreen
                )
                downloading -> Text(
                    text = "Pause",
                    style = MaterialTheme.typography.labelLarge,
                    color = ShadowTextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable { onPause() }
                )
                progress?.state == TurboDownloader.State.Paused -> Text(
                    text = "Resume download",
                    style = MaterialTheme.typography.labelLarge,
                    color = ShadowTextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable { onResume() }
                )
                else -> Text(
                    text = "Download",
                    style = MaterialTheme.typography.labelLarge,
                    color = ShadowTextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable { onDownload() }
                )
            }
            if (progress?.state == TurboDownloader.State.Error) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = progress.errorMessage ?: "Download failed",
                    style = MaterialTheme.typography.bodySmall,
                    color = ShadowTextSecondary
                )
            }
        }
    }
}

@Composable
private fun PermissionsStep(container: AppContainer) {
    val context = LocalContext.current
    val accessibilityConnected by container.accessibilityConnected
        .collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshTick++ }
    var restrictedExpanded by remember { mutableStateOf(false) }

    fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            permission
        ) == PackageManager.PERMISSION_GRANTED

    // Reading refreshTick makes permission rows recompose after a grant.
    val tick = refreshTick
    val micGranted = remember(tick) {
        hasPermission(Manifest.permission.RECORD_AUDIO)
    }
    val notificationsGranted = remember(tick) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            hasPermission(Manifest.permission.POST_NOTIFICATIONS)
    }
    val batteryExempt = remember(tick) {
        val powerManager =
            context.getSystemService(android.content.Context.POWER_SERVICE)
                as PowerManager
        powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    Text(
        text = "Permissions",
        style = MaterialTheme.typography.titleLarge,
        color = ShadowTextPrimary
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = "Shadow needs these to hear you and act on screen. " +
            "Everything stays on this phone.",
        style = MaterialTheme.typography.bodyMedium,
        color = ShadowTextSecondary
    )
    Spacer(modifier = Modifier.height(20.dp))

    PermissionRow(
        title = "Microphone",
        subtitle = "Hear the wake word and your commands, offline",
        granted = micGranted,
        onClick = {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    )
    Spacer(modifier = Modifier.height(12.dp))
    PermissionRow(
        title = "Notifications",
        subtitle = "Show listening state and download progress",
        granted = notificationsGranted,
        onClick = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                permissionLauncher.launch(
                    Manifest.permission.POST_NOTIFICATIONS
                )
            }
        }
    )
    Spacer(modifier = Modifier.height(12.dp))
    PermissionRow(
        title = "Accessibility Service",
        subtitle = "Read the screen and tap for you, with SafetyGate",
        granted = accessibilityConnected,
        onClick = {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            )
        }
    )
    Spacer(modifier = Modifier.height(12.dp))

    // Android 13+ Restricted Settings helper.
    ShadowCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { restrictedExpanded = !restrictedExpanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Android 13+ Restricted Settings",
                    style = MaterialTheme.typography.titleMedium,
                    color = ShadowTextPrimary
                )
                Icon(
                    imageVector = if (restrictedExpanded) {
                        Icons.Filled.KeyboardArrowDown
                    } else {
                        Icons.Filled.KeyboardArrowRight
                    },
                    contentDescription = null,
                    tint = ShadowTextSecondary
                )
            }
            if (restrictedExpanded) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "If Accessibility is greyed out with " +
                        "\"Restricted setting\", Android is blocking " +
                        "apps installed outside the Play Store. Fix it:\n\n" +
                        "1. Open App Info for Shadow (button below).\n" +
                        "2. Tap the 3-dot menu at the top right.\n" +
                        "3. Tap \"Allow restricted settings\" and confirm.\n" +
                        "4. Come back here and turn on the " +
                        "Accessibility Service.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ShadowTextSecondary
                )
                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = "Open App Info",
                    style = MaterialTheme.typography.labelLarge,
                    color = ShadowTextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${context.packageName}")
                            )
                        )
                    }
                )
            }
        }
    }
    Spacer(modifier = Modifier.height(12.dp))
    PermissionRow(
        title = "Battery Optimization (optional)",
        subtitle = "Keep listening alive in the background",
        granted = batteryExempt,
        onClick = {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${context.packageName}")
                    )
                )
            }
        }
    )
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    onClick: () -> Unit
) {
    ShadowCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onClick() }
                .padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = ShadowTextPrimary
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = ShadowTextSecondary
                )
            }
            if (granted) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(ShadowOfflineGreen)
                    )
                    Text(
                        text = "On",
                        style = MaterialTheme.typography.labelLarge,
                        color = ShadowTextPrimary
                    )
                }
            } else {
                Text(
                    text = "Allow",
                    style = MaterialTheme.typography.labelLarge,
                    color = ShadowTextPrimary,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun CursorStyleStep(
    selectedTheme: CursorTheme,
    onSelect: (CursorTheme) -> Unit
) {
    Text(
        text = "Cursor style",
        style = MaterialTheme.typography.titleLarge,
        color = ShadowTextPrimary
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = "A refined micro-pointer glides to each target " +
            "before Shadow taps. Pick the finish you like.",
        style = MaterialTheme.typography.bodyMedium,
        color = ShadowTextSecondary
    )
    Spacer(modifier = Modifier.height(20.dp))
    CursorTheme.entries.forEach { theme ->
        val selected = theme == selectedTheme
        ShadowCard(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onSelect(theme) }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    CursorPreview(theme = theme)
                    Text(
                        text = theme.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = ShadowTextPrimary
                    )
                }
                if (selected) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = "Selected",
                        tint = ShadowOfflineGreen,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

/** Small realistic micro-pointer preview, drawn at true scale. */
@Composable
private fun CursorPreview(theme: CursorTheme) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(ShadowSurface)
            .border(1.dp, ShadowBorder, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(30.dp)) {
            val tip = Offset(size.width * 0.34f, size.height * 0.22f)
            val pointerSize = size.height * 0.52f
            if (theme == CursorTheme.PRECISION_RETICLE) {
                drawCircle(
                    color = Color(theme.ringColor).copy(alpha = 0.65f),
                    radius = size.minDimension * 0.30f,
                    center = tip,
                    style = Stroke(width = 1.dp.toPx())
                )
            }
            val path = Path().apply {
                moveTo(tip.x, tip.y)
                lineTo(tip.x, tip.y + pointerSize)
                lineTo(tip.x + pointerSize * 0.34f, tip.y + pointerSize * 0.72f)
                lineTo(tip.x + pointerSize * 0.52f, tip.y + pointerSize * 1.08f)
                lineTo(tip.x + pointerSize * 0.68f, tip.y + pointerSize)
                lineTo(tip.x + pointerSize * 0.5f, tip.y + pointerSize * 0.66f)
                lineTo(tip.x + pointerSize * 0.82f, tip.y + pointerSize * 0.66f)
                close()
            }
            drawPath(path = path, color = Color(theme.fillColor))
            drawPath(
                path = path,
                color = Color(theme.strokeColor),
                style = Stroke(width = 1.dp.toPx())
            )
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = ShadowTextSecondary
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = ShadowTextPrimary,
            fontWeight = FontWeight.Medium
        )
    }
}
