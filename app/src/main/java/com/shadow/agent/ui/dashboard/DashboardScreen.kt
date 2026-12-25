package com.shadow.agent.ui.dashboard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.shadow.agent.AppContainer
import com.shadow.agent.live.ChatMessage
import com.shadow.agent.live.ChatRole
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.ui.theme.ShadowAccent
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowBorder
import com.shadow.agent.ui.theme.ShadowDangerRed
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowSurface
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import com.shadow.agent.ui.theme.ShadowWarnAmber

/**
 * Gemini Live dashboard: connection pill, live chat bubbles (typed +
 * transcribed speech), mic toggle, text input, and honest banners for
 * errors, accessibility-off, and confirmation-required actions.
 */
@Composable
fun DashboardScreen(container: AppContainer, onOpenSettings: () -> Unit) {
    val client = container.geminiLiveClient
    val state by client.connectionState.collectAsState()
    val messages by client.messages.collectAsState()
    val error by client.errorMessage.collectAsState()
    val micActive by client.micActive.collectAsState()
    val accessibilityNeeded by client.accessibilityNeeded.collectAsState()
    val confirmation by client.confirmationNeeded.collectAsState()
    val accessibilityOn by container.accessibilityConnected.collectAsState()
    val hasKey = remember { container.apiKeyStore.hasApiKey() }
    val context = LocalContext.current
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) client.startMic() else client.reportMicPermissionDenied()
    }

    LaunchedEffect(messages.size, messages.lastOrNull()?.text) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ShadowBackground)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                "SHADOW",
                color = ShadowTextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 20.sp,
                letterSpacing = 3.sp
            )
            Spacer(Modifier.weight(1f))
            ConnectionPill(state) {
                when (state) {
                    ConnectionState.CONNECTED -> client.disconnect()
                    ConnectionState.CONNECTING -> Unit
                    else -> container.connectLive()
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Gemini Live voice · v1.1.0",
            color = ShadowTextSecondary,
            fontSize = 12.sp
        )

        if (!hasKey) {
            Banner(
                text = "Add your Gemini API key to start talking to Shadow.",
                actionLabel = "Open Settings",
                onAction = onOpenSettings
            )
        }
        error?.let { message ->
            Banner(
                text = message,
                actionLabel = "Dismiss",
                onAction = { client.clearError() },
                accent = ShadowDangerRed
            )
        }
        if (accessibilityNeeded || !accessibilityOn) {
            Banner(
                text = "Accessibility Service is off — Shadow can chat, " +
                    "but cannot control the phone until you enable it.",
                actionLabel = "Enable",
                onAction = {
                    client.clearAccessibilityBanner()
                    context.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    )
                },
                accent = ShadowWarnAmber
            )
        }
        confirmation?.let { text ->
            Banner(
                text = "Confirmation needed: $text. Tell Shadow \"yes\" " +
                    "only if you want this.",
                actionLabel = "Dismiss",
                onAction = { client.clearConfirmation() },
                accent = ShadowWarnAmber
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (messages.isEmpty()) {
                item {
                    Text(
                        "Tap Connect, then the mic — or type below. " +
                            "Try: \"WhatsApp kholo\" or \"scroll down\".",
                        color = ShadowTextSecondary,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 24.dp)
                    )
                }
            }
            items(messages, key = { it.id }) { message ->
                ChatBubble(message)
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = {
                    Text("Type to Shadow…", color = ShadowTextSecondary)
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(24.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = ShadowTextPrimary,
                    unfocusedTextColor = ShadowTextPrimary,
                    focusedBorderColor = ShadowBorder,
                    unfocusedBorderColor = ShadowBorder,
                    focusedContainerColor = ShadowSurface,
                    unfocusedContainerColor = ShadowSurface,
                    cursorColor = ShadowAccent
                ),
                singleLine = true
            )
            Spacer(Modifier.width(8.dp))
            IconButton(
                onClick = {
                    if (draft.isNotBlank()) {
                        client.sendText(draft)
                        draft = ""
                    }
                },
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(ShadowAccent)
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send",
                    tint = ShadowBackground
                )
            }
            Spacer(Modifier.width(8.dp))
            IconButton(
                onClick = {
                    when {
                        micActive -> client.stopMic()
                        ContextCompat.checkSelfPermission(
                            context, Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED ->
                            client.startMic()
                        else -> micPermissionLauncher.launch(
                            Manifest.permission.RECORD_AUDIO
                        )
                    }
                },
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(
                        if (micActive) ShadowDangerRed else ShadowSurface
                    )
                    .border(1.dp, ShadowBorder, CircleShape)
            ) {
                Icon(
                    if (micActive) Icons.Filled.MicOff else Icons.Filled.Mic,
                    contentDescription = if (micActive) "Stop mic" else "Start mic",
                    tint = if (micActive) Color.White else ShadowTextPrimary
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            when {
                micActive -> "Listening… speak now. Tap mic to mute."
                state == ConnectionState.CONNECTED ->
                    "Connected. Tap mic to talk, or type."
                else -> "Tap the pill above to connect."
            },
            color = ShadowTextSecondary,
            fontSize = 12.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )
    }
}

@Composable
private fun ConnectionPill(state: ConnectionState, onClick: () -> Unit) {
    val (label, dotColor) = when (state) {
        ConnectionState.CONNECTED -> "Live · Connected" to ShadowOfflineGreen
        ConnectionState.CONNECTING -> "Connecting…" to ShadowWarnAmber
        ConnectionState.ERROR -> "Tap to Reconnect" to ShadowDangerRed
        ConnectionState.DISCONNECTED -> "Tap to Connect" to ShadowTextSecondary
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(ShadowSurface)
            .border(1.dp, ShadowBorder, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(Modifier.width(7.dp))
        Text(label, color = ShadowTextPrimary, fontSize = 12.sp)
    }
}

@Composable
private fun ChatBubble(message: ChatMessage) {
    val isUser = message.role == ChatRole.USER
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.82f)
                .clip(
                    RoundedCornerShape(
                        topStart = 18.dp, topEnd = 18.dp,
                        bottomStart = if (isUser) 18.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 18.dp
                    )
                )
                .background(if (isUser) ShadowAccent else ShadowSurface)
                .border(
                    1.dp, ShadowBorder,
                    RoundedCornerShape(18.dp)
                )
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Text(
                if (isUser) "You" else "Shadow",
                color = if (isUser) ShadowBackground else ShadowTextSecondary,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Text(
                message.text,
                color = if (isUser) ShadowBackground else ShadowTextPrimary,
                fontSize = 15.sp
            )
        }
    }
}

@Composable
private fun Banner(
    text: String,
    actionLabel: String,
    onAction: () -> Unit,
    accent: Color = ShadowAccent
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(ShadowSurface)
            .border(1.dp, accent, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            text,
            color = ShadowTextPrimary,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onAction) {
            Text(actionLabel, color = accent, fontSize = 13.sp)
        }
    }
}
