package com.shadow.agent.ui.models

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.shadow.agent.AppContainer
import com.shadow.agent.core.TurboDownloader
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowBorder
import com.shadow.agent.ui.theme.ShadowCard
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowProgressBar
import com.shadow.agent.ui.theme.ShadowSegmentedControl
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import com.shadow.agent.ui.theme.formatBytes
import com.shadow.agent.ui.theme.formatSpeed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class ModelTab { LLMS, VOICE_PACKS }

/**
 * Reference Models screen: real catalog from [com.shadow.agent.core.ModelRegistry],
 * live TurboDownloader progress, verified pills for downloaded files, and
 * Download / Pause / Resume / Set Active / Delete controls.
 */
@Composable
fun ModelManagerScreen(container: AppContainer) {
    val preferences by container.preferencesStore.preferences
        .collectAsState(initial = null)
    val downloads by container.turboDownloader.progress.collectAsState()
    var tab by remember { mutableStateOf(ModelTab.LLMS) }
    val scope = rememberCoroutineScope()

    val registry = container.modelRegistry
    val downloadedCount = registry.downloadedLlms().size +
        registry.downloadedVoicePacks().size

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ShadowBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Models",
                style = MaterialTheme.typography.headlineMedium,
                color = ShadowTextPrimary
            )
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = "Models are added from the verified catalog below",
                tint = ShadowTextPrimary,
                modifier = Modifier.size(26.dp)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Local AI Models · $downloadedCount downloaded",
            style = MaterialTheme.typography.bodyMedium,
            color = ShadowTextSecondary
        )
        Spacer(modifier = Modifier.height(18.dp))
        ShadowSegmentedControl(
            options = listOf(
                ModelTab.LLMS to "Local LLMs (.gguf)",
                ModelTab.VOICE_PACKS to "Voice Packs (Vosk)"
            ),
            selected = tab,
            onSelect = { tab = it }
        )
        Spacer(modifier = Modifier.height(18.dp))

        when (tab) {
            ModelTab.LLMS -> {
                registry.llmModels.forEach { spec ->
                    val downloaded = registry.isLlmDownloaded(spec)
                    val progress = downloads[spec.id]
                    ModelCard(
                        name = spec.name,
                        subtitle = when {
                            progress != null &&
                                progress.state ==
                                TurboDownloader.State.Downloading ->
                                "Downloading · " +
                                    "${formatBytes(progress.bytesDownloaded)} / " +
                                    "${formatBytes(progress.totalBytes)} · " +
                                    formatSpeed(progress.speedBytesPerSec)
                            downloaded ->
                                "Local · ${formatBytes(spec.sizeBytes)}"
                            else ->
                                "Available · ${formatBytes(spec.sizeBytes)}"
                        },
                        downloaded = downloaded,
                        isActive = preferences?.activeLlmId == spec.id,
                        progress = progress,
                        onDownload = {
                            runCatching {
                                container.turboDownloader.start(
                                    TurboDownloader.DownloadRequest(
                                        id = spec.id,
                                        url = spec.downloadUrl,
                                        targetFile = registry.llmFile(spec),
                                        expectedSha256 = spec.sha256
                                    )
                                )
                            }
                        },
                        onPause = { container.turboDownloader.pause(spec.id) },
                        onResume = { container.turboDownloader.resume(spec.id) },
                        onSetActive = {
                            scope.launch {
                                container.preferencesStore
                                    .setActiveLlmId(spec.id)
                            }
                        },
                        onDelete = {
                            scope.launch {
                                container.turboDownloader.cancel(spec.id)
                                withContext(Dispatchers.IO) {
                                    registry.llmFile(spec).delete()
                                }
                                if (preferences?.activeLlmId == spec.id) {
                                    container.preferencesStore
                                        .setActiveLlmId(null)
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }

            ModelTab.VOICE_PACKS -> {
                registry.voicePacks.forEach { spec ->
                    val downloaded = registry.isVoicePackDownloaded(spec)
                    val progress = downloads[spec.id]
                    ModelCard(
                        name = spec.name,
                        subtitle = when {
                            progress != null &&
                                progress.state ==
                                TurboDownloader.State.Downloading ->
                                "Downloading · " +
                                    "${formatBytes(progress.bytesDownloaded)} / " +
                                    "${formatBytes(progress.totalBytes)} · " +
                                    formatSpeed(progress.speedBytesPerSec)
                            downloaded ->
                                "Local · ${formatBytes(spec.sizeBytes)} · " +
                                    spec.languageCode
                            else ->
                                "Available · ${formatBytes(spec.sizeBytes)} · " +
                                    spec.languageCode
                        },
                        downloaded = downloaded,
                        isActive = preferences?.activeVoicePackId == spec.id,
                        progress = progress,
                        onDownload = {
                            runCatching {
                                container.turboDownloader.start(
                                    TurboDownloader.DownloadRequest(
                                        id = spec.id,
                                        url = spec.downloadUrl,
                                        targetFile = registry.voicePackZipFile(spec),
                                        expectedSha256 = spec.sha256,
                                        extractToDirectory =
                                            registry.voicePackInstallDirectory(spec)
                                    )
                                )
                            }
                        },
                        onPause = { container.turboDownloader.pause(spec.id) },
                        onResume = { container.turboDownloader.resume(spec.id) },
                        onSetActive = {
                            scope.launch {
                                container.preferencesStore
                                    .setActiveVoicePackId(spec.id)
                            }
                        },
                        onDelete = {
                            scope.launch {
                                container.turboDownloader.cancel(spec.id)
                                withContext(Dispatchers.IO) {
                                    registry.voicePackZipFile(spec).delete()
                                    registry.voicePackInstallDirectory(spec)
                                        .deleteRecursively()
                                }
                                if (preferences?.activeVoicePackId == spec.id) {
                                    container.preferencesStore
                                        .setActiveVoicePackId(null)
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun ModelCard(
    name: String,
    subtitle: String,
    downloaded: Boolean,
    isActive: Boolean,
    progress: TurboDownloader.DownloadProgress?,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onSetActive: () -> Unit,
    onDelete: () -> Unit
) {
    ShadowCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = name,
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
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .border(1.dp, ShadowBorder, RoundedCornerShape(50))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = ShadowOfflineGreen,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "Verified",
                            style = MaterialTheme.typography.labelMedium,
                            color = ShadowTextSecondary
                        )
                    }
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
            } else if (downloaded) {
                Spacer(modifier = Modifier.height(14.dp))
                ShadowProgressBar(fraction = 1f)
            }
            if (progress?.state == TurboDownloader.State.Error) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = progress.errorMessage ?: "Download failed",
                    style = MaterialTheme.typography.bodySmall,
                    color = ShadowTextSecondary
                )
            }

            Spacer(modifier = Modifier.height(14.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when {
                    downloading -> {
                        ActionText("Pause", onPause)
                    }
                    progress?.state == TurboDownloader.State.Paused -> {
                        ActionText("Resume", onResume)
                    }
                    !downloaded -> {
                        Row(
                            modifier = Modifier.clickable { onDownload() },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Download,
                                contentDescription = null,
                                tint = ShadowTextPrimary,
                                modifier = Modifier.size(17.dp)
                            )
                            Text(
                                text = "Download",
                                style = MaterialTheme.typography.labelLarge,
                                color = ShadowTextPrimary,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    isActive -> {
                        Text(
                            text = "Active",
                            style = MaterialTheme.typography.labelLarge,
                            color = ShadowOfflineGreen,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    else -> {
                        ActionText("Set Active", onSetActive)
                    }
                }
                if (downloaded || downloading ||
                    progress?.state == TurboDownloader.State.Paused
                ) {
                    Row(
                        modifier = Modifier.clickable { onDelete() },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Delete,
                            contentDescription = null,
                            tint = ShadowTextSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Delete",
                            style = MaterialTheme.typography.labelLarge,
                            color = ShadowTextSecondary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionText(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        color = ShadowTextPrimary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clickable { onClick() }
    )
}
