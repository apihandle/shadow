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
import com.shadow.agent.ui.theme.LocalShadowPalette
import com.shadow.agent.ui.theme.NovaLightTextPrimary

/**
 * Full-bleed appearance background. Light: #EDF4FF -> #DCE8FC vertical
 * gradient with a faint peach aura. Dark: matte black with subtle warm
 * amber depth (existing look).
 */
@Composable
fun ShadowBackdrop(content: @Composable () -> Unit) {
    val palette = LocalShadowPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(palette.backgroundStart, palette.backgroundEnd)
                )
            )
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        palette.aura.copy(
                            alpha = if (palette.isDark) 0.10f else 0.16f
                        ),
                        Color.Transparent
                    ),
                    radius = 900f
                )
            )
    ) { content() }
}

/**
 * Soft elevated card: 24dp radius, diffused shadow, no border in either
 * appearance. Light cards are white on the blue gradient; dark cards
 * keep the existing soft zinc surface.
 */
@Composable
fun SoftCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val palette = LocalShadowPalette.current
    val shape = RoundedCornerShape(24.dp)
    var mod = modifier
        .shadow(
            elevation = if (palette.isDark) 12.dp else 10.dp,
            shape = shape,
            clip = false,
            ambientColor = if (palette.isDark) {
                Color.Black
            } else {
                NovaLightTextPrimary.copy(alpha = 0.16f)
            },
            spotColor = if (palette.isDark) {
                Color.Black
            } else {
                NovaLightTextPrimary.copy(alpha = 0.16f)
            }
        )
        .clip(shape)
        .background(palette.card)
    if (onClick != null) mod = mod.clickable { onClick() }
    Surface(
        modifier = mod,
        color = Color.Transparent,
        contentColor = palette.textPrimary,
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

/**
 * True when Shadow's accessibility service is enabled in
 * Settings (check 1 of AccessibilityHealthChecker, v1.5.19).
 * Delegates to the checker so every screen reads the same
 * real-time state; "enabled" alone does not mean connected —
 * use AccessibilityHealthChecker.check(context).isHealthy
 * for screen-control readiness.
 */
fun isAccessibilityEnabled(context: Context): Boolean =
    com.shadow.agent.accessibility.AccessibilityHealthChecker
        .check(context).settingsEnabled
