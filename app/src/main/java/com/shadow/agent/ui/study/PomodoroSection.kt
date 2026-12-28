package com.shadow.agent.ui.study

import android.app.Activity
import android.content.ContextWrapper
import android.view.WindowManager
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shadow.agent.AppContainer
import com.shadow.agent.core.NovaHapticsController
import com.shadow.agent.study.PomodoroLogic
import com.shadow.agent.ui.common.SoftCard
import com.shadow.agent.ui.theme.ShadowPalette
import kotlinx.coroutines.delay

/**
 * Route-scoped screen-awake (v1.5.12): adds FLAG_KEEP_SCREEN_ON
 * only while [enabled] and this composable is in the foreground
 * composition, clears it in onDispose. This is the Zero-WakeLock
 * replacement for a WAKE_LOCK permission — the screen sleeps
 * immediately when the user leaves the Study/Pomodoro/PDF screen
 * or switches apps.
 */
@Composable
fun KeepScreenOnEffect(enabled: Boolean) {
    val context = LocalContext.current
    DisposableEffect(enabled, context) {
        val window = context.findActivity()?.window
        if (enabled) {
            window?.addFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
        onDispose {
            window?.clearFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
    }
}

private fun android.content.Context.findActivity(): Activity? {
    var ctx: android.content.Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return ctx as? Activity
}

/**
 * Study Pomodoro card (v1.5.12): 25/5 and 50/10 presets plus a
 * custom focus/break stepper. Countdown text ticks locally once
 * a second ONLY while this card is visible (pure recomposition);
 * the notification chronometer is OS-rendered with zero
 * per-second notify() calls. Screen stays awake only while a
 * phase is actively running on this screen.
 */
@Composable
fun PomodoroSection(
    container: AppContainer,
    palette: ShadowPalette
) {
    val controller = container.pomodoroController
    val state by controller.state.collectAsState()
    val view = LocalView.current
    var customFocus by remember {
        mutableStateOf(PomodoroLogic.DEFAULT_FOCUS_MINUTES)
    }
    var customBreak by remember {
        mutableStateOf(PomodoroLogic.DEFAULT_BREAK_MINUTES)
    }
    var remainingMs by remember { mutableLongStateOf(0L) }

    val active = PomodoroLogic.isActive(state.phase)
    val paused = PomodoroLogic.isPaused(state.phase)

    KeepScreenOnEffect(enabled = active)

    LaunchedEffect(state.phase, state.endElapsedMs) {
        remainingMs = controller.remainingMs()
        while (PomodoroLogic.isActive(controller.state.value.phase)) {
            delay(250L)
            remainingMs = controller.remainingMs()
        }
        remainingMs = controller.remainingMs()
    }

    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Text(
                "Pomodoro — focus timer",
                color = palette.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                when (state.phase) {
                    PomodoroLogic.Phase.IDLE ->
                        "25/5 ya 50/10 chuno, ya apna time banao. " +
                            "Focus ke dauran screen jagi rahegi, " +
                            "break par Nova bol kar batayega."
                    PomodoroLogic.Phase.DONE ->
                        "Pomodoro complete! Bahut badhiya padhai " +
                            "hui. Ek aur round?"
                    else ->
                        PomodoroLogic.phaseLabel(state.phase) +
                            " — " +
                            PomodoroLogic.formatRemaining(
                                remainingMs
                            ) +
                            " bacha hai"
                },
                color = palette.textSecondary,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
            if (active || paused) {
                Spacer(Modifier.height(8.dp))
                Text(
                    PomodoroLogic.formatRemaining(remainingMs),
                    color = palette.textPrimary,
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PomodoroLogic.PRESETS.forEach { preset ->
                    Button(
                        onClick = {
                            NovaHapticsController.confirm(view)
                            controller.start(
                                preset.focusMinutes,
                                preset.breakMinutes
                            )
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            preset.label,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                }
                if (active) {
                    TextButton(onClick = { controller.pause() }) {
                        Text(
                            "Pause",
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                if (paused) {
                    TextButton(onClick = {
                        NovaHapticsController.confirm(view)
                        controller.resume()
                    }) {
                        Text(
                            "Resume",
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                if (active || paused) {
                    TextButton(onClick = { controller.stop() }) {
                        Text(
                            "Stop",
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MinuteStepper(
                    label = "Focus",
                    minutes = customFocus,
                    palette = palette,
                    onChange = {
                        customFocus =
                            PomodoroLogic.clampFocus(it)
                    }
                )
                MinuteStepper(
                    label = "Break",
                    minutes = customBreak,
                    palette = palette,
                    onChange = {
                        customBreak =
                            PomodoroLogic.clampBreak(it)
                    }
                )
                TextButton(onClick = {
                    NovaHapticsController.confirm(view)
                    controller.start(customFocus, customBreak)
                }) {
                    Text(
                        "Custom start",
                        color = palette.accent,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun MinuteStepper(
    label: String,
    minutes: Int,
    palette: ShadowPalette,
    onChange: (Int) -> Unit
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            color = palette.textSecondary,
            fontSize = 13.sp
        )
        StepButton("-", palette) { onChange(minutes - 5) }
        Text(
            "$minutes min",
            color = palette.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        StepButton("+", palette) { onChange(minutes + 5) }
    }
}

@Composable
private fun StepButton(
    label: String,
    palette: ShadowPalette,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(palette.surfaceRaised)
            .clickable { onClick() }
            .padding(4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = palette.textPrimary,
            fontWeight = FontWeight.Bold
        )
    }
}
