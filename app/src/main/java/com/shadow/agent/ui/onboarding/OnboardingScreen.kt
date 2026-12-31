package com.shadow.agent.ui.onboarding

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.SettingsAccessibility
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.shadow.agent.AppContainer
import com.shadow.agent.core.OnboardingLogic
import com.shadow.agent.core.PermissionStep
import com.shadow.agent.live.ApiKeyVerification
import com.shadow.agent.live.ApiKeyVerifier
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.ui.common.ShadowBackdrop
import com.shadow.agent.ui.common.SoftCard
import com.shadow.agent.ui.common.isAccessibilityEnabled
import com.shadow.agent.ui.common.openAccessibilitySettings
import com.shadow.agent.ui.theme.ShadowAmber
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowSurfaceRaised
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import kotlinx.coroutines.launch

/** Two-step onboarding: API key (verify/skip), then permissions. */
@Composable
fun OnboardingScreen(container: AppContainer, onFinished: () -> Unit) {
    var page by remember { mutableStateOf(1) }
    ShadowBackdrop {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 20.dp)
        ) {
            if (page == 1) {
                ApiKeyPage(container = container, onNext = { page = 2 })
            } else {
                PermissionsPage(container = container, onFinished = onFinished)
            }
        }
    }
}

@Composable
private fun ApiKeyPage(container: AppContainer, onNext: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var keyDraft by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var selectedModel by remember { mutableStateOf(LiveProtocol.DEFAULT_MODEL) }
    var verifying by remember { mutableStateOf(false) }
    var verified by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "Step 1 of 2", color = ShadowAmber,
            fontSize = 13.sp, fontWeight = FontWeight.SemiBold
        )
        TextButton(onClick = onNext) {
            Text("Skip", color = ShadowTextSecondary)
        }
    }
    Spacer(Modifier.height(18.dp))
    Text(
        "Apni Gemini API key lagao",
        color = ShadowTextPrimary, fontSize = 28.sp,
        fontWeight = FontWeight.Bold
    )
    Spacer(Modifier.height(8.dp))
    Text(
        "Nova tumhari apni key se Gemini Live voice chalata hai. " +
            "Key phone me encrypted rehti hai, kahin share nahi hoti.",
        color = ShadowTextSecondary, fontSize = 15.sp, lineHeight = 22.sp
    )
    Spacer(Modifier.height(8.dp))
    // Wake routing honesty (v1.5.24): "Hey Nova" needs the key.
    Text(
        "\"Hey Nova\" wake word bhi isi key se chalega — " +
            "bina key ke wake bolne par Nova yahin khulega " +
            "aur key mangega, voice start nahi hogi. Skip " +
            "karne par baad me Settings se key laga sakte ho.",
        color = ShadowTextSecondary, fontSize = 13.sp, lineHeight = 19.sp
    )
    Spacer(Modifier.height(28.dp))

    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            OutlinedTextField(
                value = keyDraft,
                onValueChange = {
                    keyDraft = it; verified = false; error = null
                },
                label = { Text("Gemini API Key") },
                singleLine = true,
                visualTransformation = if (showKey) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password
                ),
                trailingIcon = {
                    Row {
                        IconButton(onClick = {
                            val clipboard = context.getSystemService(
                                Context.CLIPBOARD_SERVICE
                            ) as? ClipboardManager
                            val clip: ClipData? = clipboard?.primaryClip
                            val pasted =
                                clip?.getItemAt(0)?.text?.toString()
                            if (!pasted.isNullOrBlank()) {
                                keyDraft = pasted.trim()
                                verified = false; error = null
                            }
                        }) {
                            Icon(
                                Icons.Filled.ContentPaste,
                                contentDescription = "Paste key",
                                tint = ShadowTextSecondary
                            )
                        }
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                if (showKey) Icons.Filled.VisibilityOff
                                else Icons.Filled.Visibility,
                                contentDescription = "Show or hide key",
                                tint = ShadowTextSecondary
                            )
                        }
                    }
                },
                colors = fieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(18.dp))
            Text(
                "Model tier", color = ShadowTextPrimary,
                fontWeight = FontWeight.SemiBold, fontSize = 15.sp
            )
            Spacer(Modifier.height(10.dp))
            ModelChoice(
                label = LiveProtocol.FREE_TIER_MODEL_LABEL,
                selected = selectedModel == LiveProtocol.FREE_TIER_MODEL
            ) { selectedModel = LiveProtocol.FREE_TIER_MODEL }
            Spacer(Modifier.height(8.dp))
            ModelChoice(
                label = LiveProtocol.DEFAULT_MODEL_LABEL,
                selected = selectedModel == LiveProtocol.PAID_TIER_MODEL
            ) { selectedModel = LiveProtocol.PAID_TIER_MODEL }
            Spacer(Modifier.height(16.dp))
            Text(
                "Get free key from Google AI Studio",
                color = ShadowAmber, fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.clickable {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("https://aistudio.google.com/apikey")
                            )
                        )
                    }
                }
            )
        }
    }

    if (verified) {
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.Check, contentDescription = null,
                tint = ShadowOfflineGreen
            )
            Text(
                "  Verified", color = ShadowOfflineGreen,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
    error?.let {
        Spacer(Modifier.height(18.dp))
        Text(it, color = Color(0xFFFF8A80), fontSize = 14.sp)
    }

    Spacer(Modifier.height(28.dp))
    Button(
        onClick = {
            if (verified) {
                onNext()
            } else {
                verifying = true; error = null
                scope.launch {
                    when (val result = ApiKeyVerifier.verify(keyDraft)) {
                        ApiKeyVerification.Verified -> {
                            container.apiKeyStore.saveApiKey(keyDraft)
                            container.preferencesStore
                                .setLiveModel(selectedModel)
                            verified = true; verifying = false
                        }
                        is ApiKeyVerification.Failed -> {
                            error = result.message; verifying = false
                        }
                    }
                }
            }
        },
        enabled = !verifying,
        colors = ButtonDefaults.buttonColors(
            containerColor = ShadowAmber,
            contentColor = ShadowBackground
        ),
        shape = RoundedCornerShape(50),
        modifier = Modifier.fillMaxWidth().height(56.dp)
    ) {
        if (verifying) {
            CircularProgressIndicator(
                color = ShadowBackground, modifier = Modifier.size(22.dp)
            )
            Text("  Verifying...")
        } else {
            Text(
                if (verified) "Continue" else "Verify & Continue",
                fontWeight = FontWeight.Bold, fontSize = 16.sp
            )
        }
    }
}

@Composable
private fun ModelChoice(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) ShadowAmber.copy(alpha = 0.16f)
                else ShadowSurfaceRaised
            )
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            label,
            color = if (selected) ShadowTextPrimary
            else ShadowTextSecondary,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold
            else FontWeight.Normal
        )
        if (selected) {
            Icon(
                Icons.Filled.Check, contentDescription = null,
                tint = ShadowAmber, modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun PermissionsPage(
    container: AppContainer,
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    fun micGranted() = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    fun notifGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    var state by remember {
        mutableStateOf(
            OnboardingLogic.initialPermissionState(
                sdkInt = Build.VERSION.SDK_INT,
                microphoneGranted = micGranted(),
                notificationsGranted = notifGranted(),
                accessibilityEnabled = isAccessibilityEnabled(context)
            )
        )
    }

    fun refresh() {
        val wasMicGranted = state.microphoneVerified
        state = OnboardingLogic.refresh(
            state = state,
            sdkInt = Build.VERSION.SDK_INT,
            microphoneGranted = micGranted(),
            notificationsGranted = notifGranted(),
            accessibilityEnabled = isAccessibilityEnabled(context)
        )
        if (state.microphoneVerified) {
            resumeWakeAfterMicRegrant(context, wasMicGranted)
        }
    }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh() }
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Text(
        "Step 2 of 2", color = ShadowAmber,
        fontSize = 13.sp, fontWeight = FontWeight.SemiBold
    )
    Spacer(Modifier.height(18.dp))
    Text(
        "Teen chhoti permissions",
        color = ShadowTextPrimary, fontSize = 28.sp,
        fontWeight = FontWeight.Bold
    )
    Spacer(Modifier.height(8.dp))
    Text(
        "${state.verifiedCount}/3 Verified",
        color = ShadowTextSecondary, fontSize = 15.sp
    )
    Spacer(Modifier.height(28.dp))

    PermissionStepCard(
        icon = Icons.Filled.Mic,
        title = "Microphone",
        subtitle = "Gemini Live me real-time baat karne ke liye.",
        verified = state.microphoneVerified,
        expanded = state.currentStep == PermissionStep.MICROPHONE,
        buttonLabel = "Allow Microphone",
        onButton = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
    )
    Spacer(Modifier.height(14.dp))
    PermissionStepCard(
        icon = Icons.Filled.Notifications,
        title = "Notifications",
        subtitle = "Active voice session aur agent alerts ke liye.",
        verified = state.notificationsVerified,
        expanded = state.currentStep == PermissionStep.NOTIFICATIONS,
        buttonLabel = "Allow Notifications",
        onButton = {
            if (Build.VERSION.SDK_INT >= 33) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                refresh()
            }
        }
    )
    Spacer(Modifier.height(14.dp))
    PermissionStepCard(
        icon = Icons.Filled.SettingsAccessibility,
        title = "Accessibility Control",
        subtitle = "Hands-free app open aur screen control ke liye. " +
            "Restricted setting aaye to App Info → ⋮ → " +
            "Allow restricted settings",
        verified = state.accessibilityVerified,
        expanded = state.currentStep == PermissionStep.ACCESSIBILITY,
        buttonLabel = "Enable Accessibility",
        onButton = { openAccessibilitySettings(context) },
        skipLabel = if (state.accessibilityVerified) null
        else "Skip (Voice-only mode)",
        onSkip = { state = OnboardingLogic.skipAccessibility(state) }
    )

    Spacer(Modifier.height(32.dp))
    Button(
        onClick = {
            scope.launch {
                container.preferencesStore.setOnboardingCompleted(true)
                onFinished()
            }
        },
        enabled = state.canContinueToHome,
        colors = ButtonDefaults.buttonColors(
            containerColor = ShadowAmber,
            contentColor = ShadowBackground,
            disabledContainerColor = ShadowSurfaceRaised,
            disabledContentColor = ShadowTextSecondary
        ),
        shape = RoundedCornerShape(50),
        modifier = Modifier.fillMaxWidth().height(56.dp)
    ) {
        Text(
            "Continue to Home",
            fontWeight = FontWeight.Bold, fontSize = 16.sp
        )
    }
    if (!state.canContinueToHome) {
        Spacer(Modifier.height(10.dp))
        Text(
            "Pehle Microphone allow karo, phir aage badho.",
            color = ShadowTextSecondary, fontSize = 13.sp
        )
    }
}

@Composable
private fun PermissionStepCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    verified: Boolean,
    expanded: Boolean,
    buttonLabel: String,
    onButton: () -> Unit,
    skipLabel: String? = null,
    onSkip: (() -> Unit)? = null
) {
    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(
                            if (verified) {
                                ShadowOfflineGreen.copy(alpha = 0.16f)
                            } else {
                                ShadowAmber.copy(alpha = 0.16f)
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (verified) Icons.Filled.Check else icon,
                        contentDescription = null,
                        tint = if (verified) ShadowOfflineGreen
                        else ShadowAmber
                    )
                }
                Column(modifier = Modifier.padding(start = 14.dp)) {
                    Text(
                        title, color = ShadowTextPrimary,
                        fontWeight = FontWeight.SemiBold, fontSize = 16.sp
                    )
                    Text(
                        if (verified) "Verified ✓" else subtitle,
                        color = if (verified) ShadowOfflineGreen
                        else ShadowTextSecondary,
                        fontSize = 13.sp
                    )
                }
            }
            if (expanded && !verified) {
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = onButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShadowAmber,
                        contentColor = ShadowBackground
                    ),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.fillMaxWidth().height(50.dp)
                ) {
                    Text(buttonLabel, fontWeight = FontWeight.Bold)
                }
                if (skipLabel != null && onSkip != null) {
                    TextButton(
                        onClick = onSkip,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(skipLabel, color = ShadowTextSecondary)
                    }
                }
            }
        }
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = ShadowTextPrimary,
    unfocusedTextColor = ShadowTextPrimary,
    focusedBorderColor = ShadowAmber,
    unfocusedBorderColor = ShadowSurfaceRaised,
    focusedLabelColor = ShadowAmber,
    unfocusedLabelColor = ShadowTextSecondary,
    cursorColor = ShadowAmber
)
