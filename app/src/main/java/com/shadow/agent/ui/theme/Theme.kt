package com.shadow.agent.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Semantic colors for one appearance. Screens read these through
 * [LocalShadowPalette] instead of hard-coding the dark constants, so
 * Light (default) and Dark (matte black + amber) share one layout.
 */
data class ShadowPalette(
    val isDark: Boolean,
    val backgroundStart: Color,
    val backgroundEnd: Color,
    val card: Color,
    val surfaceRaised: Color,
    val dock: Color,
    val input: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accent: Color,
    val accentDeep: Color,
    val onAccent: Color,
    val aura: Color,
    val ring: Color,
    val border: Color,
    /**
     * SafetyGate semantic colors (v1.5.12): fixed high-contrast
     * red/amber in EVERY palette, including Material You dynamic
     * color — wallpaper palettes must never wash out a warning.
     */
    val safetyError: Color = ShadowDangerRed,
    val safetyWarn: Color = ShadowWarnAmber
)

/** Light: #EDF4FF -> #DCE8FC gradient, white cards, navy text. */
val NovaLightPalette = ShadowPalette(
    isDark = false,
    backgroundStart = NovaLightBackgroundStart,
    backgroundEnd = NovaLightBackgroundEnd,
    card = NovaLightCard,
    surfaceRaised = NovaLightSurfaceRaised,
    dock = NovaLightCard,
    input = NovaLightCard,
    textPrimary = NovaLightTextPrimary,
    textSecondary = NovaLightTextSecondary,
    accent = NovaBlue,
    accentDeep = NovaBlueDeep,
    onAccent = Color.White,
    aura = NovaPeach,
    ring = NovaGold,
    border = Color.Transparent
)

/** Dark: existing matte black + amber look, unchanged. */
val ShadowDarkPalette = ShadowPalette(
    isDark = true,
    backgroundStart = ShadowBackground,
    backgroundEnd = ShadowBackground,
    card = ShadowSurfaceSoft,
    surfaceRaised = ShadowSurfaceRaised,
    dock = ShadowSurfaceSoft,
    input = ShadowSurfaceSoft,
    textPrimary = ShadowTextPrimary,
    textSecondary = ShadowTextSecondary,
    accent = ShadowAmber,
    accentDeep = ShadowCoral,
    onAccent = ShadowBackground,
    aura = ShadowCoral,
    ring = ShadowAmber,
    border = ShadowBorder
)

fun paletteFor(mode: AppearanceMode): ShadowPalette =
    if (ThemeLogic.isDark(mode)) ShadowDarkPalette else NovaLightPalette

/** Current appearance palette; defaults to light outside [ShadowTheme]. */
val LocalShadowPalette = staticCompositionLocalOf { NovaLightPalette }

private val ShadowDarkColorScheme = darkColorScheme(
    primary = ShadowAccent,
    onPrimary = ShadowBackground,
    secondary = ShadowTextSecondary,
    onSecondary = ShadowBackground,
    background = ShadowBackground,
    onBackground = ShadowTextPrimary,
    surface = ShadowSurface,
    onSurface = ShadowTextPrimary,
    surfaceVariant = ShadowSurface,
    onSurfaceVariant = ShadowTextSecondary,
    outline = ShadowBorder,
    outlineVariant = ShadowBorder,
    error = ShadowDangerRed,
    onError = ShadowTextPrimary
)

private val NovaLightColorScheme = lightColorScheme(
    primary = NovaBlue,
    onPrimary = Color.White,
    secondary = NovaLightTextSecondary,
    onSecondary = Color.White,
    background = NovaLightBackgroundStart,
    onBackground = NovaLightTextPrimary,
    surface = NovaLightCard,
    onSurface = NovaLightTextPrimary,
    surfaceVariant = NovaLightSurfaceRaised,
    onSurfaceVariant = NovaLightTextSecondary,
    outline = Color.Transparent,
    outlineVariant = Color.Transparent,
    error = ShadowDangerRed,
    onError = Color.White
)

/**
 * Dynamic scheme with SafetyGate semantic colors pinned back to
 * the fixed brand red (v1.5.12): surfaces/containers follow the
 * wallpaper, error/warning never does.
 */
fun withFixedSafetyColors(scheme: ColorScheme): ColorScheme =
    scheme.copy(
        error = ShadowDangerRed,
        onError = Color.White,
        errorContainer = Color(0xFF7F1D1D),
        onErrorContainer = Color.White
    )

/** ShadowPalette derived from a Material You dynamic scheme. */
fun dynamicPalette(
    scheme: ColorScheme,
    isDark: Boolean
): ShadowPalette = ShadowPalette(
    isDark = isDark,
    backgroundStart = scheme.background,
    backgroundEnd = scheme.surfaceContainerLow,
    card = scheme.surfaceContainerLow,
    surfaceRaised = scheme.surfaceContainerHigh,
    dock = scheme.surfaceContainer,
    input = scheme.surfaceContainerLow,
    textPrimary = scheme.onBackground,
    textSecondary = scheme.onSurfaceVariant,
    accent = scheme.primary,
    accentDeep = scheme.primary,
    onAccent = scheme.onPrimary,
    aura = scheme.tertiaryContainer,
    ring = scheme.tertiary,
    border = scheme.outlineVariant
    // safetyError/safetyWarn keep their fixed defaults.
)

@Composable
fun ShadowTheme(
    appearance: AppearanceMode = ThemeLogic.DEFAULT,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val dark = ThemeLogic.isDark(appearance)
    // Material You (v1.5.12): opt-in + API 31+ only; API 26-30 and
    // opt-out fall back to the fixed Dark Shadow palette.
    val useDynamic = AdaptiveLogic.dynamicColorAllowed(
        Build.VERSION.SDK_INT, dynamicColor
    )
    val scheme = when {
        useDynamic && dark ->
            withFixedSafetyColors(dynamicDarkColorScheme(context))
        useDynamic ->
            withFixedSafetyColors(dynamicLightColorScheme(context))
        dark -> ShadowDarkColorScheme
        else -> NovaLightColorScheme
    }
    CompositionLocalProvider(
        LocalShadowPalette provides if (useDynamic) {
            dynamicPalette(scheme, dark)
        } else {
            paletteFor(appearance)
        }
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = ShadowTypography,
            content = content
        )
    }
}

/**
 * Card in the current appearance. Light: white, 24dp radius, soft
 * shadow, no border. Dark: existing hairline-bordered matte card.
 */
@Composable
fun ShadowCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val palette = LocalShadowPalette.current
    val radius = if (palette.isDark) 16.dp else 24.dp
    val shape = RoundedCornerShape(radius)
    var mod = modifier
    if (!palette.isDark) {
        mod = mod.shadow(
            elevation = 10.dp,
            shape = shape,
            clip = false,
            ambientColor = NovaLightTextPrimary.copy(alpha = 0.18f),
            spotColor = NovaLightTextPrimary.copy(alpha = 0.18f)
        )
    }
    mod = mod.clip(shape)
    if (palette.isDark) {
        mod = mod.border(1.dp, palette.border, shape)
    }
    Surface(
        modifier = mod,
        color = if (palette.isDark) ShadowSurface else palette.card,
        contentColor = palette.textPrimary,
        shape = shape
    ) {
        content()
    }
}

/** Flat segmented control: raised track, selected thumb. */
@Composable
fun <T> ShadowSegmentedControl(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalShadowPalette.current
    val trackShape = RoundedCornerShape(if (palette.isDark) 12.dp else 16.dp)
    var track = modifier
        .fillMaxWidth()
        .clip(trackShape)
        .background(palette.card)
    if (palette.isDark) {
        track = track.border(1.dp, palette.border, trackShape)
    }
    Row(
        modifier = track.padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(
                        when {
                            !isSelected -> Color.Transparent
                            palette.isDark -> Color(0xFF2C2C30)
                            else -> palette.surfaceRaised
                        }
                    )
                    .clickable { onSelect(value) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isSelected) {
                        palette.textPrimary
                    } else {
                        palette.textSecondary
                    },
                    fontWeight = if (isSelected) {
                        FontWeight.SemiBold
                    } else {
                        FontWeight.Normal
                    }
                )
            }
        }
    }
}

/** Small section heading, e.g. INFERENCE / PRIVACY & STORAGE. */
@Composable
fun ShadowSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = LocalShadowPalette.current.textSecondary,
        modifier = modifier.padding(top = 24.dp, bottom = 10.dp)
    )
}

/** Thin flat progress bar with tabular percentage, reference style. */
@Composable
fun ShadowProgressBar(
    fraction: Float,
    modifier: Modifier = Modifier
) {
    val palette = LocalShadowPalette.current
    val clamped = fraction.coerceIn(0f, 1f)
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(
                    if (palette.isDark) palette.border
                    else palette.surfaceRaised
                )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(
                        if (palette.isDark) ShadowAccent else palette.accent
                    )
            )
        }
        Text(
            text = "${(clamped * 100).toInt()}%",
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary
        )
    }
}

/** Grouped rows inside one card, separated by hairlines (dark only). */
@Composable
fun ShadowGroupedCard(
    modifier: Modifier = Modifier,
    rows: List<@Composable () -> Unit>
) {
    val palette = LocalShadowPalette.current
    ShadowCard(modifier = modifier.fillMaxWidth()) {
        Column {
            rows.forEachIndexed { index, row ->
                if (index > 0 && palette.isDark) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(palette.border)
                    )
                }
                row()
            }
        }
    }
}

/** Human file size with tabular-friendly fixed decimals. */
fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "%.1f GB".format(bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> "%.0f MB".format(bytes / 1_000_000.0)
    bytes >= 1_000L -> "%.0f KB".format(bytes / 1_000.0)
    else -> "$bytes B"
}

/** Download speed label, e.g. "4.2 MB/s". */
fun formatSpeed(bytesPerSec: Long): String =
    if (bytesPerSec <= 0L) "0 MB/s"
    else "%.1f MB/s".format(bytesPerSec / 1_000_000.0)
