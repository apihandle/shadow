package com.shadow.agent.ui.onboarding

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.shadow.agent.AppContainer
import com.shadow.agent.ui.theme.ShadowAccent
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowBorder
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowSurface
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import kotlinx.coroutines.launch

/**
 * First launch: Gemini API key, mic permission, accessibility service.
 * No downloads — Shadow v1.1.0 is a lightweight Gemini Live client.
 */
@Composable
fun OnboardingScreen(container: AppContainer, onFinished: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accessibilityOn by container.accessibilityConnected.collectAsState()
    var keyDraft by remember { mutableStateOf("") }
    var keySaved by remember {
        mutableStateOf(container.apiKeyStore.hasApiKey())
    }
    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> micGranted = granted }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ShadowBackground)
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        Text(
            "SHADOW",
            color = ShadowTextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 28.sp,
            letterSpacing = 4.sp
        )
        Text(
            "Real-time voice control for Android, powered by Gemini Live.",
            color = ShadowTextSecondary,
            fontSize = 15.sp
        )
        Spacer(Modifier.height(24.dp))

        StepCard(
            step = "1",
            title = "Gemini API Key",
            done = keySaved,
            body = "Get a free key from Google AI Studio (aistudio.google.com), " +
                "then paste it here. It is stored encrypted on this phone only."
        ) {
            OutlinedTextField(
                value = keyDraft,
                onValueChange = { keyDraft = it },
                placeholder = { Text("AIza…", color = ShadowTextSecondary) },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = ShadowTextPrimary,
                    unfocusedTextColor = ShadowTextPrimary,
                    focusedBorderColor = ShadowBorder,
                    unfocusedBorderColor = ShadowBorder,
                    focusedContainerColor = ShadowBackground,
                    unfocusedContainerColor = ShadowBackground,
                    cursorColor = ShadowAccent
                )
            )
            Spacer(Modifier.height(10.dp))
            PrimaryButton("Save Key") {
                if (keyDraft.isNotBlank()) {
                    container.apiKeyStore.saveApiKey(keyDraft)
                    keyDraft = ""
                    keySaved = true
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        StepCard(
            step = "2",
            title = "Microphone",
            done = micGranted,
            body = "Shadow listens only while the mic is on, and streams " +
                "your voice to Gemini Live for real-time replies."
        ) {
            PrimaryButton(
                if (micGranted) "Microphone Allowed" else "Allow Microphone"
            ) {
                if (!micGranted) {
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        StepCard(
            step = "3",
            title = "Accessibility Service",
            done = accessibilityOn,
            body = "Lets Shadow open apps, tap, scroll and type for you. " +
                "SafetyGate blocks payments, OTPs and destructive actions. " +
                "On Android 13+, if the toggle is greyed out: Settings → " +
                "Apps → Shadow → ⋮ → Allow restricted settings."
        ) {
            PrimaryButton(
                if (accessibilityOn) "Accessibility On" else "Open Accessibility Settings"
            ) {
                if (!accessibilityOn) {
                    context.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    )
                }
            }
        }

        Spacer(Modifier.height(24.dp))
        Button(
            onClick = {
                scope.launch {
                    container.preferencesStore.setOnboardingCompleted(true)
                    onFinished()
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(50),
            colors = ButtonDefaults.buttonColors(
                containerColor = ShadowAccent,
                contentColor = ShadowBackground
            )
        ) {
            Text(
                if (keySaved) "Start Using Shadow" else "Continue Without Key",
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp
            )
        }
        if (!keySaved) {
            Spacer(Modifier.height(8.dp))
            Text(
                "You can add the key later in Settings — chat needs it to connect.",
                color = ShadowTextSecondary,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun StepCard(
    step: String,
    title: String,
    done: Boolean,
    body: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(ShadowSurface)
            .border(
                1.dp,
                if (done) ShadowOfflineGreen else ShadowBorder,
                RoundedCornerShape(18.dp)
            )
            .padding(16.dp)
    ) {
        Text(
            "$step · $title${if (done) "  ✓" else ""}",
            color = ShadowTextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp
        )
        Spacer(Modifier.height(6.dp))
        Text(body, color = ShadowTextSecondary, fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))
        content()
    }
}

@Composable
private fun PrimaryButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = ShadowAccent,
            contentColor = ShadowBackground
        )
    ) { Text(label, fontWeight = FontWeight.Bold) }
}
