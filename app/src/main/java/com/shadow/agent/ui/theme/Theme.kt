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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private val ShadowColorScheme = darkColorScheme(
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

@Composable
fun ShadowTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ShadowColorScheme,
        typography = ShadowTypography,
        content = content
    )
}

/** Hairline-bordered matte card: #141416 fill, 1dp #26262A border. */
@Composable
fun ShadowCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .border(1.dp, ShadowBorder, RoundedCornerShape(16.dp)),
        color = ShadowSurface,
        contentColor = ShadowTextPrimary,
        shape = RoundedCornerShape(16.dp)
    ) {
        content()
    }
}

/** Flat segmented control in the reference style: zinc track, silver thumb. */
@Composable
fun <T> ShadowSegmentedControl(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(ShadowSurface)
            .border(1.dp, ShadowBorder, RoundedCornerShape(12.dp))
            .padding(4.dp),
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
                        if (isSelected) Color(0xFF2C2C30) else Color.Transparent
                    )
                    .clickable { onSelect(value) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isSelected) {
                        ShadowTextPrimary
                    } else {
                        ShadowTextSecondary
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
        color = ShadowTextSecondary,
        modifier = modifier.padding(top = 24.dp, bottom = 10.dp)
    )
}

/** Thin flat progress bar with tabular percentage, reference style. */
@Composable
fun ShadowProgressBar(
    fraction: Float,
    modifier: Modifier = Modifier
) {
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
                .background(ShadowBorder)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(ShadowAccent)
            )
        }
        Text(
            text = "${(clamped * 100).toInt()}%",
            style = MaterialTheme.typography.labelMedium,
            color = ShadowTextSecondary
        )
    }
}

/** Grouped rows inside one hairline card, separated by hairlines. */
@Composable
fun ShadowGroupedCard(
    modifier: Modifier = Modifier,
    rows: List<@Composable () -> Unit>
) {
    ShadowCard(modifier = modifier.fillMaxWidth()) {
        Column {
            rows.forEachIndexed { index, row ->
                if (index > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(ShadowBorder)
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
