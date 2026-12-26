package com.shadow.agent.ui.update

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.shadow.agent.update.AppUpdateManager
import com.shadow.agent.update.UpdateLogic
import com.shadow.agent.update.UpdateState
import com.shadow.agent.update.UpdateUiState
import com.shadow.agent.ui.theme.ShadowAmber
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowCoral
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowSurfaceRaised
import com.shadow.agent.ui.theme.ShadowSurfaceSoft
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary

/** Compact non-intrusive "Update vX available" pill for Home. */
@Composable
fun UpdateBannerPill(
    uiState: UpdateUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val release = uiState.release ?: return
    if (!uiState.showBanner) return
    Row(
        modifier = modifier
            .shadow(8.dp, RoundedCornerShape(50))
            .clip(RoundedCornerShape(50))
            .background(ShadowAmber.copy(alpha = 0.16f))
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Filled.SystemUpdate,
            contentDescription = null,
            tint = ShadowAmber,
            modifier = Modifier.size(18.dp)
        )
        Text(
            "  Update v${release.versionName} available",
            color = ShadowTextPrimary, fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
        Box(
            Modifier.padding(start = 10.dp).size(8.dp)
                .clip(CircleShape).background(ShadowOfflineGreen)
        )
    }
}

/**
 * Soft-3D update bottom sheet: version badge, size, notes, SHA badge,
 * live progress + Cancel, Update Now / Later (disabled when forced),
 * Allow Installs gate, exact errors with Retry.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateBottomSheet(
    manager: AppUpdateManager,
    uiState: UpdateUiState,
    onDismiss: () -> Unit
) {
    val release = uiState.release ?: return
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) manager.onResume()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    ModalBottomSheet(
        onDismissRequest = {
            if (!release.forceUpdate) onDismiss()
        },
        sheetState = rememberModalBottomSheetState(),
        containerColor = ShadowSurfaceSoft
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.SystemUpdate,
                    contentDescription = null, tint = ShadowAmber,
                    modifier = Modifier.size(26.dp)
                )
                Text(
                    "  Shadow Update", color = ShadowTextPrimary,
                    fontSize = 20.sp, fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(14.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Badge("v${manager.currentVersionName}")
                Text(
                    "→", color = ShadowTextSecondary, fontSize = 16.sp
                )
                Badge("v${release.versionName}", accent = true)
                Badge(UpdateLogic.formatMb(release.sizeBytes))
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Check, contentDescription = null,
                    tint = ShadowOfflineGreen,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    "  SHA-256 verified download · " +
                        release.sha256.take(12) + "…",
                    color = ShadowTextSecondary, fontSize = 12.sp
                )
            }
            if (release.changelog.isNotBlank()) {
                Spacer(Modifier.height(14.dp))
                Text(
                    UpdateLogic.cleanReleaseNotes(release.changelog),
                    color = ShadowTextSecondary,
                    fontSize = 14.sp, lineHeight = 20.sp
                )
            }

            uiState.signatureWarning?.let { warning ->
                Spacer(Modifier.height(14.dp))
                Text(warning, color = ShadowCoral, fontSize = 14.sp)
            }
            uiState.error?.let { error ->
                if (error != uiState.signatureWarning) {
                    Spacer(Modifier.height(14.dp))
                    Text(error, color = ShadowCoral, fontSize = 14.sp)
                }
            }

            when (uiState.state) {
                UpdateState.DOWNLOADING, UpdateState.VERIFYING -> {
                    Spacer(Modifier.height(18.dp))
                    val percent = UpdateLogic.progressPercent(
                        uiState.downloadedBytes, uiState.totalBytes
                    )
                    LinearProgressIndicator(
                        progress = { percent / 100f },
                        modifier = Modifier.fillMaxWidth().height(8.dp)
                            .clip(RoundedCornerShape(50)),
                        color = ShadowAmber,
                        trackColor = ShadowSurfaceRaised
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (uiState.state == UpdateState.VERIFYING) {
                            "Verifying SHA-256..."
                        } else {
                            "${UpdateLogic.formatMb(
                                uiState.downloadedBytes
                            )} / ${UpdateLogic.formatMb(
                                uiState.totalBytes
                            )} · $percent%"
                        },
                        color = ShadowTextSecondary, fontSize = 13.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = { manager.cancelDownload() }) {
                        Text("Cancel", color = ShadowTextSecondary)
                    }
                }
                UpdateState.READY_TO_INSTALL -> {
                    Spacer(Modifier.height(18.dp))
                    if (uiState.needsInstallPermission ||
                        !manager.canInstall()
                    ) {
                        Text(
                            "Install karne ke liye Shadow ko " +
                                "\"Allow installs\" permission chahiye.",
                            color = ShadowTextSecondary, fontSize = 14.sp
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = {
                                manager.openInstallPermissionSettings()
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = ShadowAmber,
                                contentColor = ShadowBackground
                            ),
                            shape = RoundedCornerShape(50)
                        ) {
                            Text(
                                "Allow Installs",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else {
                        PrimaryButton("Install Update") {
                            manager.install()
                        }
                    }
                }
                else -> {
                    Spacer(Modifier.height(20.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PrimaryButton(
                            label = if (uiState.state ==
                                UpdateState.ERROR
                            ) "Retry" else "Update Now",
                            enabled = uiState.signatureWarning == null
                        ) { manager.download() }
                        if (!release.forceUpdate) {
                            TextButton(onClick = {
                                manager.dismiss()
                                onDismiss()
                            }) {
                                Text(
                                    "Later",
                                    color = ShadowTextSecondary
                                )
                            }
                        }
                    }
                    if (release.forceUpdate) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Ye update zaroori hai.",
                            color = ShadowAmber, fontSize = 13.sp
                        )
                    }
                }
            }
            Spacer(Modifier.height(28.dp))
        }
    }
}

@Composable
private fun Badge(text: String, accent: Boolean = false) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(
                if (accent) ShadowAmber.copy(alpha = 0.18f)
                else ShadowSurfaceRaised
            )
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text,
            color = if (accent) ShadowAmber else ShadowTextPrimary,
            fontSize = 13.sp, fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun PrimaryButton(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = ShadowAmber,
            contentColor = ShadowBackground
        ),
        shape = RoundedCornerShape(50)
    ) {
        Text(label, fontWeight = FontWeight.Bold)
    }
}
