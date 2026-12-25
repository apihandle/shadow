package com.shadow.agent.ui.common

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.shadow.agent.ui.theme.ShadowAmber
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowSurfaceSoft
import com.shadow.agent.ui.theme.ShadowTextPrimary

/** Full-bleed obsidian background with subtle warm ambient depth. */
@Composable
fun ShadowBackdrop(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ShadowBackground)
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        ShadowAmber.copy(alpha = 0.10f),
                        Color.Transparent
                    ),
                    radius = 900f
                )
            )
    ) { content() }
}

/** Soft elevated surface: 24dp radius, diffused shadow, no borders. */
@Composable
fun SoftCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(24.dp)
    var mod = modifier
        .shadow(12.dp, shape, clip = false)
        .clip(shape)
        .background(ShadowSurfaceSoft)
    if (onClick != null) mod = mod.clickable { onClick() }
    Surface(
        modifier = mod,
        color = Color.Transparent,
        contentColor = ShadowTextPrimary,
        shape = shape
    ) {
        Box(modifier = Modifier.padding(18.dp)) { content() }
    }
}

/** Opens Android Accessibility Settings (real system screen). */
fun openAccessibilitySettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

/** True when Shadow's accessibility service is enabled in Settings. */
fun isAccessibilityEnabled(context: Context): Boolean {
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    val target = "${context.packageName}/" +
        "com.shadow.agent.accessibility.ShadowAccessibilityService"
    return enabled.split(':').any { it.equals(target, ignoreCase = true) }
}
