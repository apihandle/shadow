package com.shadow.agent.ui.settings

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shadow.agent.AppContainer
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.persona.GfLanguage
import com.shadow.agent.persona.GfAvatarLogic
import com.shadow.agent.persona.NovaPersonaMode
import com.shadow.agent.ui.common.SoftCard
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.shadow.agent.ui.theme.LocalShadowPalette

/** Warm GF accent (v1.5.23), used for GF pill/chips. */
val GfAccent = Color(0xFFE56B8C)

/**
 * Settings -> Persona & GF Mode (v1.5.23): active mode
 * toggle, GF name, user nickname, separate GF voice
 * picker + preview, 3D character image, language,
 * auto-remember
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
    GfAvatarCard(persona.displayGfName) { msg -> message = msg }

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
            subtitle = "On (default): GF mode me saare " +
                "66 tools GF lehje me chalenge — app " +
                "kholna, message, alarm, sab. Off: sirf " +
                "baat-cheet, phone tools band (mode switch " +
                "phir bhi chalega).",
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


/**
 * GF 3D character image (v1.5.27): 1-tap Photo Picker
 * (button or tap the preview), copied into app-private
 * filesDir/gf_avatar.png (no gallery duplicate), shown
 * immediately. No custom file -> bundled default asset;
 * Reset deletes the custom file and returns to bundled.
 * Home reads the same resolution for its portrait.
 */
@Composable
private fun GfAvatarCard(
    gfName: String,
    onMessage: (String) -> Unit
) {
    val palette = LocalShadowPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var avatarVersion by remember { mutableStateOf(0) }
    val avatarFile = GfAvatarLogic.avatarFile(context.filesDir)
    // Custom pick overrides; otherwise the bundled default
    // character shows (Reset returns to it, v1.5.27).
    val customBitmap = remember(avatarVersion) {
        loadGfAvatarBitmap(avatarFile)
    }
    val bundledBitmap = remember {
        loadBundledGfAvatarBitmap(context)
    }
    val bitmap = customBitmap ?: bundledBitmap
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                saveGfAvatarFromUri(context, uri)
            }
            if (saved) {
                avatarVersion++
                onMessage("GF character image save ho gayi.")
            } else {
                onMessage(
                    "Image save nahi hui — dusri photo try karo."
                )
            }
        }
    }
    fun openPicker() {
        picker.launch(
            PickVisualMediaRequest(
                ActivityResultContracts
                    .PickVisualMedia.ImageOnly
            )
        )
    }
    PersonaCard("GF 3D Character Image") {
        Text(
            "GF mode me Home par orb ki jagah ye portrait " +
                "dikhega. Photo sirf app ke andar save " +
                "hoti hai, gallery me copy nahi banti.",
            color = palette.textSecondary, fontSize = 13.sp,
            lineHeight = 19.sp
        )
        Spacer(Modifier.height(12.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            GfAccent.copy(alpha = 0.55f),
                            palette.accentDeep
                        )
                    )
                )
                .clickable { openPicker() },
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "GF character image",
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.TopCenter,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(
                    GfAvatarLogic.fallbackInitial(gfName),
                    color = Color.White, fontSize = 72.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { openPicker() },
                colors = ButtonDefaults.buttonColors(
                    containerColor = GfAccent,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(50)
            ) {
                Text(
                    "Set GF 3D Character Image",
                    fontWeight = FontWeight.Bold
                )
            }
            if (customBitmap != null) {
                TextButton(onClick = {
                    scope.launch {
                        val deleted = withContext(
                            Dispatchers.IO
                        ) {
                            GfAvatarLogic.deleteAvatar(
                                context.filesDir
                            )
                        }
                        if (deleted) {
                            avatarVersion++
                            onMessage(
                                "Default character wapas aa gaya."
                            )
                        } else {
                            onMessage(
                                "Image delete nahi hui."
                            )
                        }
                    }
                }) {
                    Text("Reset", color = GfAccent)
                }
            }
        }
    }
}

/**
 * Sampled decode of the saved GF avatar (shared with
 * Home's portrait stage). Null when no file / corrupt —
 * callers show the gradient fallback, never crash.
 */
internal fun loadGfAvatarBitmap(
    file: File,
    maxDimension: Int = 1200
): Bitmap? {
    if (!GfAvatarLogic.hasAvatar(file)) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return@runCatching null
        }
        BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sampleSizeFor(
                    bounds.outWidth, bounds.outHeight,
                    maxDimension
                )
            }
        )
    }.getOrNull()
}

/**
 * Bundled default GF character from assets (v1.5.27),
 * sampled decode. Null only if the asset is missing /
 * corrupt — callers then show the gradient fallback.
 */
internal fun loadBundledGfAvatarBitmap(
    context: android.content.Context,
    maxDimension: Int = 1200
): Bitmap? = runCatching {
    val bytes = context.assets.open(
        GfAvatarLogic.BUNDLED_ASSET_NAME
    ).use { it.readBytes() }
    decodeSampledBitmap(bytes, maxDimension)
}.getOrNull()

/**
 * Photo Picker result -> app-private gf_avatar.png
 * (shared by Settings and GF Home tap-to-pick): sampled
 * decode validates the image, caps size and strips EXIF
 * via PNG re-encode. A non-image pick saves nothing and
 * keeps any old avatar. Call off the main thread.
 */
internal fun saveGfAvatarFromUri(
    context: android.content.Context,
    uri: android.net.Uri
): Boolean = runCatching {
    val bytes = context.contentResolver
        .openInputStream(uri)?.use { it.readBytes() }
        ?: return@runCatching false
    val decoded = decodeSampledBitmap(
        bytes, maxDimension = 1600
    ) ?: return@runCatching false
    val out = ByteArrayOutputStream()
    decoded.compress(Bitmap.CompressFormat.PNG, 100, out)
    GfAvatarLogic.saveAvatar(
        context.filesDir, out.toByteArray()
    )
}.getOrDefault(false)

private fun decodeSampledBitmap(
    bytes: ByteArray,
    maxDimension: Int
): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
        return@runCatching null
    }
    BitmapFactory.decodeByteArray(
        bytes, 0, bytes.size,
        BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(
                bounds.outWidth, bounds.outHeight,
                maxDimension
            )
        }
    )
}.getOrNull()

private fun sampleSizeFor(
    width: Int,
    height: Int,
    maxDimension: Int
): Int {
    var sample = 1
    while (maxOf(width, height) / sample > maxDimension &&
        sample <= 1024
    ) {
        sample *= 2
    }
    return sample
}
