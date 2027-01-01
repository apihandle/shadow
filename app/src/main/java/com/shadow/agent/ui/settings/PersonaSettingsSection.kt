package com.shadow.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shadow.agent.AppContainer
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.persona.GfLanguage
import com.shadow.agent.persona.GfVibe
import com.shadow.agent.persona.NovaPersonaMode
import com.shadow.agent.ui.common.SoftCard
import kotlinx.coroutines.launch
import com.shadow.agent.ui.theme.LocalShadowPalette

/** Warm GF accent (v1.5.23), used for GF pill/chips. */
val GfAccent = Color(0xFFE56B8C)

/**
 * Settings -> Persona & GF Mode (v1.5.23): active mode
 * toggle, GF name, user nickname, separate GF voice
 * picker + preview, vibe chips, language, auto-remember
 * (ON), phone control in GF (OFF), biometric protect GF
 * chat, Clear GF Chat & Memory (GF only, confirmed).
 */
@Composable
fun PersonaSettingsSection(container: AppContainer) {
    val palette = LocalShadowPalette.current
    val scope = rememberCoroutineScope()
    val prefs by container.preferencesStore.preferences
        .collectAsState(initial = null)
    val persona = prefs?.persona
        ?: com.shadow.agent.persona.PersonaSettings()
    var gfNameDraft by remember(persona.gfName) {
        mutableStateOf(persona.gfName)
    }
    var nicknameDraft by remember(persona.userNickname) {
        mutableStateOf(persona.userNickname)
    }
    var clearConfirmOpen by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var previewing by remember { mutableStateOf(false) }

    fun switchMode(mode: NovaPersonaMode) {
        scope.launch {
            container.switchPersonaMode(mode)
            message = if (mode.isGf) {
                "GF mode on ho gaya."
            } else {
                "Normal mode on ho gaya."
            }
        }
    }

    PersonaCard("Persona & GF Mode") {
        Text(
            "Normal mode: Nova assistant, saare tools. " +
                "GF mode: caring dost-companion persona, " +
                "alag chat, alag memory, alag voice. " +
                "Bolke bhi switch hota hai: \"gf mode me " +
                "switch ho jao\" / \"simple mode me switch " +
                "ho jao\".",
            color = palette.textSecondary, fontSize = 13.sp,
            lineHeight = 19.sp
        )
        Spacer(Modifier.height(14.dp))
        PersonaChoiceRow(
            label = "Normal Mode",
            selected = !persona.mode.isGf
        ) { switchMode(NovaPersonaMode.NORMAL) }
        Spacer(Modifier.height(8.dp))
        PersonaChoiceRow(
            label = "GF Mode · ${persona.displayGfName}",
            selected = persona.mode.isGf,
            accent = GfAccent
        ) { switchMode(NovaPersonaMode.GF) }
        message?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = GfAccent, fontSize = 13.sp)
        }
    }

    Spacer(Modifier.height(16.dp))
    PersonaCard("GF Name & Nickname") {
        OutlinedTextField(
            value = gfNameDraft,
            onValueChange = { gfNameDraft = it },
            label = { Text("GF ka naam") },
            singleLine = true,
            colors = personaFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = nicknameDraft,
            onValueChange = { nicknameDraft = it },
            label = { Text("Tumhara nickname (wo tumhe bulayegi)") },
            singleLine = true,
            colors = personaFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = {
                scope.launch {
                    container.preferencesStore
                        .setGfName(gfNameDraft)
                    container.preferencesStore
                        .setGfNickname(nicknameDraft)
                    message = "Naam save ho gaya."
                }
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = GfAccent,
                contentColor = Color.White
            ),
            shape = RoundedCornerShape(50)
        ) {
            Text("Save karo", fontWeight = FontWeight.Bold)
        }
    }

    Spacer(Modifier.height(16.dp))
    PersonaCard("GF Voice") {
        Text(
            "GF mode ki alag Live voice. Normal mode ki " +
                "voice isse nahi badlegi.",
            color = palette.textSecondary, fontSize = 13.sp
        )
        Spacer(Modifier.height(12.dp))
        LiveProtocol.VOICE_PRESETS.forEach { voice ->
            PersonaChoiceRow(
                label = voice,
                selected = persona.gfVoice == voice,
                accent = GfAccent
            ) {
                scope.launch {
                    container.preferencesStore
                        .setGfVoice(voice)
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        Spacer(Modifier.height(6.dp))
        Button(
            onClick = {
                previewing = true
                scope.launch {
                    val result = container.geminiLiveClient
                        .testConnection(
                            apiKey = container.apiKeyStore
                                .apiKey().orEmpty(),
                            model = prefs?.liveModel
                                ?: LiveProtocol.DEFAULT_MODEL,
                            voiceName = persona.gfVoice
                        )
                    message = result.fold(
                        onSuccess = {
                            "${persona.gfVoice} voice ready hai."
                        },
                        onFailure = {
                            it.message ?: "Voice test fail hua."
                        }
                    )
                    previewing = false
                }
            },
            enabled = !previewing,
            colors = ButtonDefaults.buttonColors(
                containerColor = GfAccent,
                contentColor = Color.White
            ),
            shape = RoundedCornerShape(50)
        ) {
            Text(
                if (previewing) "Test ho raha hai..."
                else "Voice preview / test",
                fontWeight = FontWeight.Bold
            )
        }
    }

    Spacer(Modifier.height(16.dp))
    PersonaCard("Vibe") {
        GfVibe.entries.forEach { vibe ->
            PersonaChoiceRow(
                label = vibe.label,
                selected = persona.vibe == vibe,
                accent = GfAccent
            ) {
                scope.launch {
                    container.preferencesStore.setGfVibe(vibe)
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }

    Spacer(Modifier.height(16.dp))
    PersonaCard("GF Language") {
        GfLanguage.entries.forEach { language ->
            PersonaChoiceRow(
                label = language.label,
                selected = persona.language == language,
                accent = GfAccent
            ) {
                scope.launch {
                    container.preferencesStore
                        .setGfLanguage(language)
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }

    Spacer(Modifier.height(16.dp))
    PersonaCard("GF Memory & Control") {
        PersonaToggleRow(
            title = "Auto-remember (GF memory)",
            subtitle = "Pasand, na-pasand, routine aur " +
                "inside jokes GF memory me yaad rahenge. " +
                "Normal mode me kabhi nahi dikhenge.",
            checked = persona.autoRemember
        ) { enabled ->
            scope.launch {
                container.preferencesStore
                    .setGfAutoRemember(enabled)
            }
        }
        Spacer(Modifier.height(14.dp))
        PersonaToggleRow(
            title = "Allow phone control in GF Mode",
            subtitle = "Off (default): GF mode me sirf " +
                "baat-cheet, phone tools band. On: saare " +
                "tools GF lehje me chalenge.",
            checked = persona.phoneControlInGf
        ) { enabled ->
            scope.launch {
                container.preferencesStore
                    .setGfPhoneControl(enabled)
            }
        }
        Spacer(Modifier.height(14.dp))
        PersonaToggleRow(
            title = "Biometric protect GF chat",
            subtitle = "GF chat kholne par fingerprint/" +
                "face confirm lagega.",
            checked = persona.biometricProtectGfChat
        ) { enabled ->
            scope.launch {
                container.preferencesStore
                    .setGfBiometricProtect(enabled)
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    PersonaCard("Clear GF Chat & Memory") {
        Text(
            "Sirf GF chat, GF voice logs aur GF memory " +
                "delete hoga. Normal chat/memory bilkul " +
                "nahi chhuega.",
            color = palette.textSecondary, fontSize = 13.sp,
            lineHeight = 19.sp
        )
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = { clearConfirmOpen = true },
            colors = ButtonDefaults.buttonColors(
                containerColor = GfAccent,
                contentColor = Color.White
            ),
            shape = RoundedCornerShape(50)
        ) {
            Text(
                "Clear GF Chat & Memory",
                fontWeight = FontWeight.Bold
            )
        }
    }

    if (clearConfirmOpen) {
        AlertDialog(
            onDismissRequest = { clearConfirmOpen = false },
            title = {
                Text(
                    "GF chat aur memory delete karein?",
                    color = palette.textPrimary
                )
            },
            text = {
                Text(
                    "GF chat, voice logs aur GF memory " +
                        "hamesha ke liye delete ho jayega. " +
                        "Normal mode ka data safe rahega.",
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    clearConfirmOpen = false
                    scope.launch {
                        container.clearGfData()
                        message =
                            "GF chat aur memory clear ho gaya."
                    }
                }) {
                    Text("Delete karo", color = GfAccent)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { clearConfirmOpen = false }
                ) {
                    Text(
                        "Cancel",
                        color = palette.textSecondary
                    )
                }
            }
        )
    }
}

@Composable
private fun PersonaCard(
    title: String,
    content: @Composable () -> Unit
) {
    val palette = LocalShadowPalette.current
    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Text(
                title, color = palette.textPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(14.dp))
            content()
        }
    }
}

@Composable
private fun PersonaChoiceRow(
    label: String,
    selected: Boolean,
    accent: Color? = null,
    onClick: () -> Unit
) {
    val palette = LocalShadowPalette.current
    val accentColor = accent ?: palette.accent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) accentColor.copy(alpha = 0.16f)
                else palette.surfaceRaised
            )
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            label,
            color = if (selected) palette.textPrimary
            else palette.textSecondary,
            fontSize = 14.sp
        )
        if (selected) {
            Icon(
                Icons.Filled.Check, contentDescription = null,
                tint = accentColor, modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun PersonaToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    val palette = LocalShadowPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title, color = palette.textPrimary,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                subtitle, color = palette.textSecondary,
                fontSize = 13.sp, lineHeight = 18.sp
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.onAccent,
                checkedTrackColor = GfAccent
            )
        )
    }
}

@Composable
private fun personaFieldColors():
    androidx.compose.material3.TextFieldColors {
    val palette = LocalShadowPalette.current
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = palette.textPrimary,
        unfocusedTextColor = palette.textPrimary,
        focusedBorderColor = GfAccent,
        unfocusedBorderColor = palette.surfaceRaised,
        focusedLabelColor = GfAccent,
        unfocusedLabelColor = palette.textSecondary,
        cursorColor = GfAccent
    )
}
