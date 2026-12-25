package com.shadow.agent.ui.settings

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.shadow.agent.AppContainer
import com.shadow.agent.accessibility.ShadowAccessibilityService
import com.shadow.agent.core.HardwareProfile
import com.shadow.agent.overlay.CursorTheme
import com.shadow.agent.ui.theme.ShadowAccent
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowBorder
import com.shadow.agent.ui.theme.ShadowGroupedCard
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowSectionLabel
import com.shadow.agent.ui.theme.ShadowSegmentedControl
import com.shadow.agent.ui.theme.ShadowSurface
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import com.shadow.agent.voice.ShadowVoiceService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reference Settings screen with real backing state: profile segmented
 * control, inference toggles, wake-word editor, cursor style, SafetyGate
 * strict mode, purge, and the Airplane-Mode Self-Check.
 */
@Composable
fun SettingsScreen(container: AppContainer) {
    val context = LocalContext.current
    val preferences by container.preferencesStore.preferences
        .collectAsState(initial = null)
    val accessibilityConnected by container.accessibilityConnected
        .collectAsState()
    val voiceListening by container.voiceIsListening.collectAsState()
    val scope = rememberCoroutineScope()

    var wakeWordDraft by remember(preferences?.wakeWord) {
        mutableStateOf(preferences?.wakeWord ?: "hey shadow")
    }
    var selfCheckResult by remember { mutableStateOf<String?>(null) }
    var purgeArmed by remember { mutableStateOf(false) }
    var purgeResult by remember { mutableStateOf<String?>(null) }

    val profile = preferences?.hardwareProfile
        ?: container.hardwareProfiler.profile()
    val config = container.hardwareProfiler.getInferenceConfig(profile)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ShadowBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        Text(
            text = "Settings",
            style = MaterialTheme.typography.headlineMedium,
            color = ShadowTextPrimary
        )
        Spacer(modifier = Modifier.height(18.dp))
        ShadowSegmentedControl(
            options = listOf(
                HardwareProfile.ECO to "Eco",
                HardwareProfile.BALANCED to "Balanced",
                HardwareProfile.PERFORMANCE to "Performance"
            ),
            selected = profile,
            onSelect = { selected ->
                scope.launch {
                    container.preferencesStore.setHardwareProfile(selected)
                }
            }
        )

        ShadowSectionLabel("INFERENCE")
        ShadowGroupedCard(
            rows = listOf(
                {
                    ToggleRow(
                        title = "Local Processing",
                        checked = preferences?.localProcessing ?: true,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                container.preferencesStore
                                    .setLocalProcessing(enabled)
                            }
                        }
                    )
                },
                {
                    ValueRow(
                        title = "Context Window",
                        value = "%,d tokens".format(config.nCtx)
                    )
                },
                {
                    ToggleRow(
                        title = "Model Pre-loading",
                        checked = preferences?.modelPreloading ?: false,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                container.preferencesStore
                                    .setModelPreloading(enabled)
                                if (enabled) {
                                    preloadActiveModel(container)
                                } else {
                                    container.llamaBridge.unloadModel()
                                }
                            }
                        }
                    )
                },
                {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            text = "Custom Wake Word",
                            style = MaterialTheme.typography.bodyLarge,
                            color = ShadowTextPrimary
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            OutlinedTextField(
                                value = wakeWordDraft,
                                onValueChange = { wakeWordDraft = it },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedContainerColor = ShadowBackground,
                                    unfocusedContainerColor = ShadowBackground,
                                    focusedBorderColor = ShadowBorder,
                                    unfocusedBorderColor = ShadowBorder,
                                    focusedTextColor = ShadowTextPrimary,
                                    unfocusedTextColor = ShadowTextPrimary,
                                    cursorColor = ShadowAccent
                                )
                            )
                            Text(
                                text = "Save",
                                style = MaterialTheme.typography.labelLarge,
                                color = ShadowTextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clickable {
                                    if (wakeWordDraft.isNotBlank()) {
                                        scope.launch {
                                            container.preferencesStore
                                                .setWakeWord(wakeWordDraft)
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            )
        )

        ShadowSectionLabel("CURSOR & SAFETY")
        ShadowGroupedCard(
            rows = listOf(
                {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            text = "Micro-pointer Style",
                            style = MaterialTheme.typography.bodyLarge,
                            color = ShadowTextPrimary
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        ShadowSegmentedControl(
                            options = CursorTheme.entries.map { theme ->
                                theme to theme.displayName
                                    .substringBefore(' ')
                            },
                            selected = CursorTheme.fromName(
                                preferences?.cursorTheme
                            ),
                            onSelect = { theme ->
                                scope.launch {
                                    container.preferencesStore
                                        .setCursorTheme(theme.name)
                                }
                                ShadowAccessibilityService.instance
                                    ?.cursorOverlayManager
                                    ?.setTheme(theme)
                            }
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = CursorTheme.fromName(
                                preferences?.cursorTheme
                            ).displayName,
                            style = MaterialTheme.typography.bodySmall,
                            color = ShadowTextSecondary
                        )
                    }
                },
                {
                    ToggleRow(
                        title = "SafetyGate Strict Mode",
                        checked = preferences?.safetyStrictMode ?: true,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                container.preferencesStore
                                    .setSafetyStrictMode(enabled)
                            }
                        }
                    )
                }
            )
        )

        ShadowSectionLabel("PRIVACY & STORAGE")
        ShadowGroupedCard(
            rows = listOf(
                {
                    ValueRow(
                        title = "Zero-Cloud Policy",
                        value = "Active",
                        valueColor = ShadowOfflineGreen
                    )
                },
                {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (!purgeArmed) {
                                        purgeArmed = true
                                    } else {
                                        purgeArmed = false
                                        scope.launch {
                                            purgeResult =
                                                purgeLocalMemory(container)
                                        }
                                    }
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = if (purgeArmed) {
                                    "Tap again to delete all local models"
                                } else {
                                    "Purge Local Memory"
                                },
                                style = MaterialTheme.typography.bodyLarge,
                                color = ShadowTextPrimary
                            )
                            androidx.compose.material3.Icon(
                                imageVector =
                                    Icons.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = ShadowTextSecondary
                            )
                        }
                        if (purgeResult != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = purgeResult!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = ShadowTextSecondary
                            )
                        }
                    }
                },
                {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selfCheckResult = runAirplaneSelfCheck(
                                        context = context,
                                        container = container,
                                        accessibilityConnected =
                                            accessibilityConnected,
                                        voiceListening = voiceListening
                                    )
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Airplane-Mode Self-Check",
                                style = MaterialTheme.typography.bodyLarge,
                                color = ShadowTextPrimary
                            )
                            androidx.compose.material3.Icon(
                                imageVector =
                                    Icons.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = ShadowTextSecondary
                            )
                        }
                        if (selfCheckResult != null) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = selfCheckResult!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = ShadowTextSecondary
                            )
                        }
                    }
                }
            )
        )
        Spacer(modifier = Modifier.height(28.dp))
    }
}

@Composable
private fun ToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = ShadowTextPrimary
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = ShadowBackground,
                checkedTrackColor = ShadowTextPrimary,
                checkedBorderColor = ShadowTextPrimary,
                uncheckedThumbColor = ShadowTextSecondary,
                uncheckedTrackColor = ShadowSurface,
                uncheckedBorderColor = ShadowBorder
            )
        )
    }
}

@Composable
private fun ValueRow(
    title: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color = ShadowTextSecondary
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = ShadowTextPrimary
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = valueColor
        )
    }
}

private suspend fun preloadActiveModel(container: AppContainer) {
    val preferences = container.preferencesStore.preferences.first()
    val profile = preferences.hardwareProfile
        ?: container.hardwareProfiler.profile()
    val spec = preferences.activeLlmId
        ?.let { container.modelRegistry.llmById(it) }
        ?: container.modelRegistry.recommendedLlm(profile)
    if (container.modelRegistry.isLlmDownloaded(spec) &&
        !container.llamaBridge.isModelLoaded()
    ) {
        container.llamaBridge.loadModel(
            container.modelRegistry.llmFile(spec).absolutePath,
            container.hardwareProfiler.getInferenceConfig(profile)
        )
    }
}

private suspend fun purgeLocalMemory(container: AppContainer): String {
    container.agentOrchestrator.stop()
    ShadowVoiceService.stop(container.appContext)
    container.llamaBridge.unloadModel()
    container.voskVoiceEngine.close()
    withContext(Dispatchers.IO) {
        container.modelRegistry.llmDirectory().deleteRecursively()
        container.modelRegistry.voiceDirectory().deleteRecursively()
    }
    container.preferencesStore.setActiveLlmId(null)
    container.preferencesStore.setActiveVoicePackId(null)
    return "Local models and voice packs deleted. " +
        "Download them again from Models when you are ready."
}

/**
 * Real offline readiness check: airplane-mode state, active network,
 * downloaded model and voice pack, accessibility connection, and whether
 * the native model is already in memory.
 */
private fun runAirplaneSelfCheck(
    context: Context,
    container: AppContainer,
    accessibilityConnected: Boolean,
    voiceListening: Boolean
): String {
    val airplaneMode = Settings.Global.getInt(
        context.contentResolver,
        Settings.Global.AIRPLANE_MODE_ON,
        0
    ) != 0
    val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
    val network = connectivityManager.activeNetwork
    val capabilities = network?.let {
        connectivityManager.getNetworkCapabilities(it)
    }
    val hasInternet = capabilities?.hasCapability(
        NetworkCapabilities.NET_CAPABILITY_INTERNET
    ) == true
    val llmReady = container.modelRegistry.downloadedLlms().isNotEmpty()
    val voiceReady = container.modelRegistry.downloadedVoicePacks().isNotEmpty()
    val modelLoaded = container.llamaBridge.isModelLoaded()

    fun mark(ok: Boolean): String = if (ok) "Ready" else "Not ready"
    val lines = listOf(
        "Airplane mode: ${if (airplaneMode) "On" else "Off"}",
        "Internet connection: ${if (hasInternet) "Present" else "None"}",
        "Local LLM downloaded: ${mark(llmReady)}",
        "Voice pack downloaded: ${mark(voiceReady)}",
        "Accessibility service: ${mark(accessibilityConnected)}",
        "Voice listening: ${if (voiceListening) "On" else "Off"}",
        "Model in memory: ${if (modelLoaded) "Yes" else "Loads on first command"}"
    )
    val verdict = if (llmReady && voiceReady && accessibilityConnected) {
        "Shadow can work fully offline now. " +
            "Turn on Airplane Mode and try a command."
    } else {
        "Finish the Not ready items above, then Shadow will work " +
            "fully offline."
    }
    return lines.joinToString(separator = "\n") + "\n\n" + verdict
}
