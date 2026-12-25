package com.shadow.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shadow.agent.AppContainer
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.overlay.CursorTheme
import com.shadow.agent.ui.theme.ShadowAccent
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowBorder
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowSurface
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import kotlinx.coroutines.launch

/**
 * Settings: Gemini API key (encrypted), Live model, voice preset,
 * SafetyGate strict mode, and cursor style.
 */
@Composable
fun SettingsScreen(container: AppContainer) {
    val preferences by container.preferencesStore.preferences
        .collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    var keyDraft by remember { mutableStateOf("") }
    var keySaved by remember { mutableStateOf(container.apiKeyStore.hasApiKey()) }
    var savedNote by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ShadowBackground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Text(
            "Settings",
            color = ShadowTextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 22.sp
        )
        Spacer(Modifier.height(16.dp))

        SectionCard("Gemini API Key") {
            Text(
                if (keySaved) {
                    "A key is saved securely on this phone (Keystore). " +
                        "Paste a new one to replace it."
                } else {
                    "Paste your Gemini API key from Google AI Studio. " +
                        "It stays on this phone, encrypted — never shared."
                },
                color = ShadowTextSecondary,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = keyDraft,
                onValueChange = { keyDraft = it },
                placeholder = {
                    Text("AIza…", color = ShadowTextSecondary)
                },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = fieldColors()
            )
            Spacer(Modifier.height(10.dp))
            Row {
                Button(
                    onClick = {
                        if (keyDraft.isNotBlank()) {
                            container.apiKeyStore.saveApiKey(keyDraft)
                            keyDraft = ""
                            keySaved = true
                            savedNote = "API key saved."
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShadowAccent,
                        contentColor = ShadowBackground
                    ),
                    shape = RoundedCornerShape(50)
                ) { Text("Save Key") }
                if (keySaved) {
                    Spacer(Modifier.padding(horizontal = 6.dp))
                    Button(
                        onClick = {
                            container.apiKeyStore.clearApiKey()
                            keySaved = false
                            savedNote = "API key removed."
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ShadowSurface,
                            contentColor = ShadowTextPrimary
                        ),
                        shape = RoundedCornerShape(50)
                    ) { Text("Remove") }
                }
            }
            savedNote?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = ShadowOfflineGreen, fontSize = 13.sp)
            }
        }

        Spacer(Modifier.height(14.dp))
        SectionCard("Live Model") {
            Text(
                "gemini-live-1 needs a paid-tier key. " +
                    "gemini-4-live works on the free tier.",
                color = ShadowTextSecondary,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(10.dp))
            LiveProtocol.MODEL_OPTIONS.forEach { model ->
                ChoiceRow(
                    label = model,
                    selected = preferences?.liveModel == model
                ) {
                    scope.launch {
                        container.preferencesStore.setLiveModel(model)
                    }
                }
            }
            Text(
                "Reconnect after changing model or voice.",
                color = ShadowTextSecondary,
                fontSize = 12.sp
            )
        }

        Spacer(Modifier.height(14.dp))
        SectionCard("Voice") {
            LiveProtocol.VOICE_PRESETS.forEach { voice ->
                ChoiceRow(
                    label = voice,
                    selected = preferences?.voicePreset == voice
                ) {
                    scope.launch {
                        container.preferencesStore.setVoicePreset(voice)
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        SectionCard("SafetyGate") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Strict mode",
                        color = ShadowTextPrimary,
                        fontSize = 15.sp
                    )
                    Text(
                        "Ask before sending, posting, or granting " +
                            "permissions. Payments and OTPs are always blocked.",
                        color = ShadowTextSecondary,
                        fontSize = 12.sp
                    )
                }
                Switch(
                    checked = preferences?.safetyStrictMode ?: true,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            container.preferencesStore
                                .setSafetyStrictMode(enabled)
                        }
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = ShadowBackground,
                        checkedTrackColor = ShadowAccent,
                        uncheckedThumbColor = ShadowTextSecondary,
                        uncheckedTrackColor = ShadowSurface,
                        uncheckedBorderColor = ShadowBorder
                    )
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        SectionCard("Cursor Style") {
            CursorTheme.entries.forEach { theme ->
                ChoiceRow(
                    label = theme.displayName,
                    selected = preferences?.cursorTheme == theme.name
                ) {
                    scope.launch {
                        container.preferencesStore.setCursorTheme(theme.name)
                    }
                }
            }
        }

        Spacer(Modifier.height(18.dp))
        Text(
            "Shadow v1.1.0 · Gemini Live",
            color = ShadowTextSecondary,
            fontSize = 12.sp
        )
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(ShadowSurface)
            .border(1.dp, ShadowBorder, RoundedCornerShape(18.dp))
            .padding(16.dp)
    ) {
        Text(
            title,
            color = ShadowTextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp
        )
        Spacer(Modifier.height(8.dp))
        content()
    }
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 9.dp)
    ) {
        Text(
            if (selected) "●" else "○",
            color = if (selected) ShadowOfflineGreen else ShadowTextSecondary,
            fontSize = 13.sp
        )
        Spacer(Modifier.padding(horizontal = 6.dp))
        Text(
            label,
            color = if (selected) ShadowTextPrimary else ShadowTextSecondary,
            fontSize = 14.sp
        )
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = ShadowTextPrimary,
    unfocusedTextColor = ShadowTextPrimary,
    focusedBorderColor = ShadowBorder,
    unfocusedBorderColor = ShadowBorder,
    focusedContainerColor = ShadowBackground,
    unfocusedContainerColor = ShadowBackground,
    cursorColor = ShadowAccent
)
