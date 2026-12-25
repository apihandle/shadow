package com.shadow.agent.ui.dashboard

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.shadow.agent.AppContainer
import com.shadow.agent.agent.AgentState
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.ui.theme.ShadowAccent
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowBorder
import com.shadow.agent.ui.theme.ShadowCard
import com.shadow.agent.ui.theme.ShadowDangerRed
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowSurface
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import com.shadow.agent.ui.theme.ShadowWarnAmber
import com.shadow.agent.voice.ShadowVoiceService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sin

/**
 * Reference dashboard: "Shadow" header with Offline pill, model dropdown
 * pill, matte dark-glass circular waveform button, command input, live
 * Activity card, and a Stop pill while the agent runs. Every value is
 * observed from real container state.
 */
@Composable
fun DashboardScreen(
    container: AppContainer,
    onOpenModels: () -> Unit
) {
    val context = LocalContext.current
    val preferences by container.preferencesStore.preferences
        .collectAsState(initial = null)
    val agentState by container.agentOrchestrator.state.collectAsState()
    val voiceListening by container.voiceIsListening.collectAsState()
    val lastTranscript by container.voiceLastTranscript.collectAsState()
    var command by remember { mutableStateOf("") }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            ShadowVoiceService.start(context)
        }
    }

    val profile = preferences?.hardwareProfile
        ?: container.hardwareProfiler.profile()
    val activeModel = preferences?.activeLlmId
        ?.let { container.modelRegistry.llmById(it) }
        ?: container.modelRegistry.recommendedLlm(profile)
    val agentRunning = agentState is AgentState.Thinking ||
        agentState is AgentState.Acting ||
        agentState is AgentState.AwaitingConfirmation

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
                text = "Shadow",
                style = MaterialTheme.typography.headlineMedium,
                color = ShadowTextPrimary
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .border(1.dp, ShadowBorder, RoundedCornerShape(50))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(ShadowOfflineGreen)
                )
                Text(
                    text = "Offline",
                    style = MaterialTheme.typography.labelMedium,
                    color = ShadowTextSecondary
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(ShadowSurface)
                    .border(1.dp, ShadowBorder, RoundedCornerShape(50))
                    .clickable { onOpenModels() }
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "${activeModel.name} · Local",
                    style = MaterialTheme.typography.labelLarge,
                    color = ShadowTextPrimary
                )
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = "Choose model",
                    tint = ShadowTextSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(44.dp))
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            VoiceWaveformButton(
                listening = voiceListening,
                onClick = {
                    if (voiceListening) {
                        ShadowVoiceService.stop(context)
                    } else if (
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        ShadowVoiceService.start(context)
                    } else {
                        micPermissionLauncher.launch(
                            Manifest.permission.RECORD_AUDIO
                        )
                    }
                }
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = when {
                voiceListening ->
                    "Listening for \"${preferences?.wakeWord ?: "hey shadow"}\""
                agentState is AgentState.Thinking -> "Thinking..."
                agentState is AgentState.Acting ->
                    (agentState as AgentState.Acting).actionDescription
                agentState is AgentState.Completed ->
                    (agentState as AgentState.Completed).summary
                agentState is AgentState.Error ->
                    (agentState as AgentState.Error).message
                !lastTranscript.isNullOrBlank() -> "\"$lastTranscript\""
                else -> "Tap to start listening"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = ShadowTextSecondary,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )

        Spacer(modifier = Modifier.height(36.dp))
        OutlinedTextField(
            value = command,
            onValueChange = { command = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Text(
                    text = "Type a command or ask Shadow...",
                    color = ShadowTextSecondary
                )
            },
            trailingIcon = {
                Icon(
                    imageVector = if (command.isBlank()) {
                        Icons.Filled.Mic
                    } else {
                        Icons.Filled.Send
                    },
                    contentDescription = "Run command",
                    tint = ShadowTextSecondary,
                    modifier = Modifier
                        .size(22.dp)
                        .clickable {
                            if (command.isNotBlank()) {
                                container.agentOrchestrator
                                    .executeGoal(command)
                                command = ""
                            }
                        }
                )
            },
            singleLine = true,
            shape = RoundedCornerShape(50),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = ShadowSurface,
                unfocusedContainerColor = ShadowSurface,
                focusedBorderColor = ShadowBorder,
                unfocusedBorderColor = ShadowBorder,
                focusedTextColor = ShadowTextPrimary,
                unfocusedTextColor = ShadowTextPrimary,
                cursorColor = ShadowAccent
            )
        )

        if (agentRunning) {
            Spacer(modifier = Modifier.height(16.dp))
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(ShadowTextPrimary)
                        .clickable {
                            container.agentOrchestrator.stop()
                        }
                        .padding(horizontal = 28.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .background(ShadowDangerRed)
                    )
                    Text(
                        text = "Stop",
                        style = MaterialTheme.typography.labelLarge,
                        color = ShadowBackground,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(22.dp))
        ShadowCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(18.dp)) {
                Text(
                    text = "Activity",
                    style = MaterialTheme.typography.titleMedium,
                    color = ShadowTextPrimary
                )
                Spacer(modifier = Modifier.height(10.dp))
                val history = container.agentOrchestrator.history()
                if (history.isEmpty()) {
                    Text(
                        text = "No agent activity yet. Say " +
                            "\"${preferences?.wakeWord ?: "hey shadow"}\" " +
                            "or type a command.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShadowTextSecondary
                    )
                } else {
                    val timeFormat = remember {
                        SimpleDateFormat("hh:mm a", Locale.getDefault())
                    }
                    history.takeLast(6).reversed().forEach { record ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${record.action.type} · " +
                                    timeFormat.format(Date(record.timestamp)),
                                style = MaterialTheme.typography.bodyMedium,
                                color = ShadowTextSecondary
                            )
                            val (tag, tagColor) = when (record.verdict.level) {
                                RiskLevel.SAFE -> "Safe" to ShadowOfflineGreen
                                RiskLevel.CONFIRM_REQUIRED ->
                                    "Confirm" to ShadowWarnAmber
                                RiskLevel.BLOCKED ->
                                    "Blocked" to ShadowDangerRed
                            }
                            Text(
                                text = tag,
                                style = MaterialTheme.typography.labelMedium,
                                color = tagColor
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(24.dp))
    }
}

/**
 * Matte dark-glass circular button with a thin waveform line. A subtle
 * breathing ring appears only while listening; there is no glow.
 */
@Composable
private fun VoiceWaveformButton(
    listening: Boolean,
    onClick: () -> Unit
) {
    val transition = rememberInfiniteTransition(label = "breathing")
    val breath by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breath"
    )
    Box(
        modifier = Modifier
            .size(168.dp)
            .clip(CircleShape)
            .background(Color(0xFF101012))
            .border(1.dp, ShadowBorder, CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            if (listening) {
                drawCircle(
                    color = ShadowTextSecondary.copy(
                        alpha = 0.18f + 0.22f * breath
                    ),
                    radius = size.minDimension * (0.40f + 0.035f * breath),
                    center = center,
                    style = Stroke(width = 1.2.dp.toPx())
                )
            }
            drawCircle(
                color = Color(0xFF17171A),
                radius = size.minDimension * 0.36f,
                center = center
            )
            drawCircle(
                color = ShadowBorder,
                radius = size.minDimension * 0.36f,
                center = center,
                style = Stroke(width = 1.dp.toPx())
            )
            // Thin waveform line, like the reference.
            val amplitude = size.height * if (listening) 0.11f else 0.085f
            val width = size.width * 0.42f
            val startX = center.x - width / 2f
            val path = Path()
            val points = 48
            for (index in 0..points) {
                val fraction = index.toFloat() / points
                val envelope = sin(fraction * Math.PI).toFloat()
                val wave = sin(fraction * Math.PI * 5).toFloat() *
                    envelope * amplitude
                val x = startX + width * fraction
                val y = center.y - wave
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path = path,
                color = ShadowAccent,
                style = Stroke(
                    width = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            )
        }
    }
}
