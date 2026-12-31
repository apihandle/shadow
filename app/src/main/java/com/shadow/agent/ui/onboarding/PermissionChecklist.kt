package com.shadow.agent.ui.onboarding

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DoNotDisturbOn
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.SettingsAccessibility
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.shadow.agent.ShadowApplication
import com.shadow.agent.core.PermissionBadge
import com.shadow.agent.core.PermissionChecklistState
import com.shadow.agent.core.PermissionKind
import com.shadow.agent.core.PermissionLogic
import com.shadow.agent.core.PermissionRowState
import com.shadow.agent.core.RuntimePermissionAction
import com.shadow.agent.core.ScreenControlGuard
import com.shadow.agent.ui.common.ShadowBackdrop
import com.shadow.agent.ui.common.SoftCard
import com.shadow.agent.ui.common.isAccessibilityEnabled
import com.shadow.agent.ui.common.openAccessibilitySettings
import com.shadow.agent.ui.theme.ShadowAmber
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowOfflineGreen
import com.shadow.agent.ui.theme.ShadowSurfaceRaised
import com.shadow.agent.ui.theme.ShadowSurfaceSoft
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Mandatory first-launch permission checklist (after the existing
 * onboarding/API-key flow), also reachable from Home's Control card
 * and Settings. Badges are live: every return to the foreground
 * (ON_RESUME) re-reads the real grant state, so coming back from a
 * system Settings screen updates the row at once.
 *
 * Zero-Harm: required rows are labelled honestly, optional rows
 * never block, and "Continue anyway" is always available — Nova
 * never traps the user on this screen.
 *
 * @param onContinue explicit continue (also the acknowledgement
 *   that stops the first-open gate from showing again).
 * @param onBack non-null when opened from Home/Settings; null on
 *   the mandatory first-open showing (no back arrow).
 */
@Composable
fun PermissionChecklistScreen(
    onContinue: () -> Unit,
    onBack: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var state by remember {
        mutableStateOf(readPermissionChecklist(context))
    }
    // Rationale=true at first composition means the user denied
    // once in an earlier session but can still be asked again.
    var micRequested by remember {
        mutableStateOf(
            shouldShowRationale(context, Manifest.permission.RECORD_AUDIO)
        )
    }
    var notifRequested by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT >= 33 && shouldShowRationale(
                context, Manifest.permission.POST_NOTIFICATIONS
            )
        )
    }
    var micRationale by remember {
        mutableStateOf(
            shouldShowRationale(context, Manifest.permission.RECORD_AUDIO)
        )
    }
    var notifRationale by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT >= 33 && shouldShowRationale(
                context, Manifest.permission.POST_NOTIFICATIONS
            )
        )
    }

    fun refresh() {
        val wasMicGranted =
            state.row(PermissionKind.MICROPHONE).granted
        state = readPermissionChecklist(context)
        // Mic re-grant resume (v1.5.24): granting RECORD_AUDIO
        // here (dialog or back from system Settings) restarts
        // opted-in wake listening instead of leaving it dead
        // until the next app open.
        if (state.row(PermissionKind.MICROPHONE).granted) {
            resumeWakeAfterMicRegrant(context, wasMicGranted)
        }
        micRationale = shouldShowRationale(
            context, Manifest.permission.RECORD_AUDIO
        )
        notifRationale = Build.VERSION.SDK_INT >= 33 &&
            shouldShowRationale(
                context, Manifest.permission.POST_NOTIFICATIONS
            )
    }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        micRequested = true
        refresh()
    }
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        notifRequested = true
        refresh()
    }

    // v1.5.20 optional contacts/calls rows share one launcher.
    var optionalRequested by remember {
        mutableStateOf<Set<PermissionKind>>(emptySet())
    }
    var pendingOptional by remember {
        mutableStateOf<PermissionKind?>(null)
    }
    val optionalLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        pendingOptional?.let {
            optionalRequested = optionalRequested + it
        }
        pendingOptional = null
        refresh()
    }

    fun optionalPermission(kind: PermissionKind): String? =
        when (kind) {
            PermissionKind.CONTACTS ->
                Manifest.permission.READ_CONTACTS
            PermissionKind.CALL_LOG ->
                Manifest.permission.READ_CALL_LOG
            PermissionKind.CALL_PHONE ->
                Manifest.permission.CALL_PHONE
            PermissionKind.ANSWER_PHONE_CALLS ->
                Manifest.permission.ANSWER_PHONE_CALLS
            else -> null
        }

    fun onOptionalRowAction(kind: PermissionKind) {
        val permission = optionalPermission(kind) ?: return
        when (
            PermissionLogic.runtimeAction(
                granted = state.row(kind).granted,
                hasRequested = kind in optionalRequested,
                shouldShowRationale = shouldShowRationale(
                    context, permission
                )
            )
        ) {
            RuntimePermissionAction.GRANTED -> Unit
            RuntimePermissionAction.REQUEST -> {
                pendingOptional = kind
                optionalLauncher.launch(permission)
            }
            RuntimePermissionAction.OPEN_APP_SETTINGS ->
                openAppSettings(context)
        }
    }

    // Live badges: re-check on every foreground return (e.g. back
    // from Accessibility / Overlay / App Settings).
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun onRowAction(kind: PermissionKind) {
        when (kind) {
            PermissionKind.MICROPHONE -> when (
                PermissionLogic.runtimeAction(
                    granted = state.row(kind).granted,
                    hasRequested = micRequested,
                    shouldShowRationale = micRationale
                )
            ) {
                RuntimePermissionAction.GRANTED -> Unit
                RuntimePermissionAction.REQUEST ->
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                // Permanently denied: dialog would auto-deny.
                RuntimePermissionAction.OPEN_APP_SETTINGS ->
                    openAppSettings(context)
            }
            PermissionKind.NOTIFICATIONS -> when (
                PermissionLogic.runtimeAction(
                    granted = state.row(kind).granted,
                    hasRequested = notifRequested,
                    shouldShowRationale = notifRationale
                )
            ) {
                RuntimePermissionAction.GRANTED -> Unit
                RuntimePermissionAction.REQUEST ->
                    if (Build.VERSION.SDK_INT >= 33) {
                        notifLauncher.launch(
                            Manifest.permission.POST_NOTIFICATIONS
                        )
                    } else {
                        refresh()
                    }
                RuntimePermissionAction.OPEN_APP_SETTINGS ->
                    openAppSettings(context)
            }
            PermissionKind.OVERLAY -> openOverlaySettings(context)
            PermissionKind.ACCESSIBILITY ->
                openAccessibilitySettings(context)
            PermissionKind.WRITE_SETTINGS ->
                openWriteSettings(context)
            PermissionKind.DND_POLICY -> openDndPolicySettings(context)
            PermissionKind.CONTACTS,
            PermissionKind.CALL_LOG,
            PermissionKind.CALL_PHONE,
            PermissionKind.ANSWER_PHONE_CALLS ->
                onOptionalRowAction(kind)
        }
    }

    fun actionLabel(row: PermissionRowState): String = when (row.kind) {
        PermissionKind.MICROPHONE ->
            if (PermissionLogic.runtimeAction(
                    row.granted, micRequested, micRationale
                ) == RuntimePermissionAction.OPEN_APP_SETTINGS
            ) {
                "Open App Settings"
            } else {
                "Allow Microphone"
            }
        PermissionKind.NOTIFICATIONS ->
            if (PermissionLogic.runtimeAction(
                    row.granted, notifRequested, notifRationale
                ) == RuntimePermissionAction.OPEN_APP_SETTINGS
            ) {
                "Open App Settings"
            } else {
                "Allow Notifications"
            }
        PermissionKind.OVERLAY -> "Allow Overlay"
        PermissionKind.ACCESSIBILITY -> "Enable Accessibility"
        PermissionKind.WRITE_SETTINGS -> "Allow (Optional)"
        PermissionKind.DND_POLICY -> "Allow (Optional)"
        PermissionKind.CONTACTS,
        PermissionKind.CALL_LOG,
        PermissionKind.CALL_PHONE,
        PermissionKind.ANSWER_PHONE_CALLS ->
            if (PermissionLogic.runtimeAction(
                    row.granted,
                    row.kind in optionalRequested,
                    optionalPermission(row.kind)?.let {
                        shouldShowRationale(context, it)
                    } ?: false
                ) == RuntimePermissionAction.OPEN_APP_SETTINGS
            ) {
                "Open App Settings"
            } else {
                "Allow (Optional)"
            }
    }

    ShadowBackdrop {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 20.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(ShadowSurfaceSoft)
                            .clickable { onBack() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = ShadowTextPrimary
                        )
                    }
                    Spacer(Modifier.size(14.dp))
                }
                Text(
                    "Permissions", color = ShadowAmber,
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(Modifier.height(18.dp))
            Text(
                "Nova ki permissions",
                color = ShadowTextPrimary, fontSize = 28.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Required ${state.requiredGrantedCount}/" +
                    "${state.requiredTotal} granted. Optional wali " +
                    "kabhi block nahi karti — jab chaho on kar lo.",
                color = ShadowTextSecondary,
                fontSize = 15.sp, lineHeight = 22.sp
            )
            Spacer(Modifier.height(24.dp))

            state.rows.forEach { row ->
                PermissionChecklistRow(
                    row = row,
                    actionLabel = actionLabel(row),
                    onAction = { onRowAction(row.kind) }
                )
                Spacer(Modifier.height(12.dp))
            }

            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onContinue,
                colors = ButtonDefaults.buttonColors(
                    containerColor = ShadowAmber,
                    contentColor = ShadowBackground
                ),
                shape = RoundedCornerShape(50),
                modifier = Modifier.fillMaxWidth().height(56.dp)
            ) {
                Text(
                    when {
                        onBack != null -> "Done"
                        state.requiredComplete -> "Continue to Home"
                        else -> "Continue anyway"
                    },
                    fontWeight = FontWeight.Bold, fontSize = 16.sp
                )
            }
            if (!state.requiredComplete) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "Koi zabardasti nahi. Bachi hui required " +
                        "permissions baad me Home ke Control card " +
                        "ya Settings → Permissions se de sakte ho.",
                    color = ShadowTextSecondary, fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            }
        }
    }
}

@Composable
private fun PermissionChecklistRow(
    row: PermissionRowState,
    actionLabel: String,
    onAction: () -> Unit
) {
    val (icon, title, subtitle) = rowCopy(row.kind)
    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(
                            if (row.granted) {
                                ShadowOfflineGreen.copy(alpha = 0.16f)
                            } else {
                                ShadowAmber.copy(alpha = 0.16f)
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (row.granted) Icons.Filled.Check else icon,
                        contentDescription = null,
                        tint = if (row.granted) ShadowOfflineGreen
                        else ShadowAmber
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 14.dp)
                ) {
                    Text(
                        title, color = ShadowTextPrimary,
                        fontWeight = FontWeight.SemiBold, fontSize = 16.sp
                    )
                    Text(
                        subtitle, color = ShadowTextSecondary,
                        fontSize = 13.sp, lineHeight = 18.sp
                    )
                }
                Spacer(Modifier.size(10.dp))
                PermissionBadgeChip(row)
            }
            if (row.kind == PermissionKind.ACCESSIBILITY &&
                !row.granted
            ) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "Restricted setting aaye to: App Info kholo → " +
                        "upar ⋮ (3 dots) → " +
                        "\"Allow restricted settings\" on karo.\n" +
                        "Phir yahan wapas aakar Accessibility on karo.",
                    color = ShadowTextSecondary, fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            }
            if (!row.granted) {
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onAction,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShadowAmber,
                        contentColor = ShadowBackground
                    ),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Text(actionLabel, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun PermissionBadgeChip(row: PermissionRowState) {
    val (label, bg, fg) = when (row.badge) {
        PermissionBadge.GRANTED -> Triple(
            if (row.applicable) "Granted" else "Granted · N/A",
            ShadowOfflineGreen.copy(alpha = 0.16f),
            ShadowOfflineGreen
        )
        PermissionBadge.REQUIRED -> Triple(
            "Required",
            ShadowAmber.copy(alpha = 0.16f),
            ShadowAmber
        )
        PermissionBadge.OPTIONAL -> Triple(
            "Optional",
            ShadowSurfaceRaised,
            ShadowTextSecondary
        )
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            label, color = fg,
            fontSize = 12.sp, fontWeight = FontWeight.SemiBold
        )
    }
}

private fun rowCopy(
    kind: PermissionKind
): Triple<ImageVector, String, String> = when (kind) {
    PermissionKind.MICROPHONE -> Triple(
        Icons.Filled.Mic, "Microphone",
        "Gemini Live me real-time baat karne ke liye."
    )
    PermissionKind.NOTIFICATIONS -> Triple(
        Icons.Filled.Notifications, "Notifications",
        "Active voice session aur agent alerts ke liye."
    )
    PermissionKind.OVERLAY -> Triple(
        Icons.Filled.Layers, "Display over other apps",
        "Screen control ke time cursor aur pulse dikhane ke liye."
    )
    PermissionKind.ACCESSIBILITY -> Triple(
        Icons.Filled.SettingsAccessibility, "Accessibility Control",
        "Hands-free app open aur screen control ke liye."
    )
    PermissionKind.WRITE_SETTINGS -> Triple(
        Icons.Filled.Tune, "Modify system settings (Optional)",
        "Brightness jaise system settings badalne ke liye. " +
            "Optional hai, kabhi block nahi karega."
    )
    PermissionKind.DND_POLICY -> Triple(
        Icons.Filled.DoNotDisturbOn, "Do Not Disturb access (Optional)",
        "Focus/Study time par DND lagane ke liye. " +
            "Optional hai, kabhi block nahi karega."
    )
    PermissionKind.CONTACTS -> Triple(
        Icons.Filled.Notifications, "Contacts (Optional)",
        "Naam se call/message draft ke liye. Optional hai."
    )
    PermissionKind.CALL_LOG -> Triple(
        Icons.Filled.Notifications, "Call log (Optional)",
        "Recent calls batane ke liye. Optional hai."
    )
    PermissionKind.CALL_PHONE -> Triple(
        Icons.Filled.Notifications, "Call phone (Optional)",
        "'Call karo' par seedha call lagane ke liye. " +
            "Optional hai."
    )
    PermissionKind.ANSWER_PHONE_CALLS -> Triple(
        Icons.Filled.Notifications,
        "Answer phone calls (Optional)",
        "Call answer/end karne ke liye. Optional hai."
    )
}

/**
 * Live grant map for every checklist row, read from the real
 * Android state (never cached). Notifications below API 33 report
 * granted here and are marked N/A by [PermissionLogic.evaluate].
 */
fun readPermissionGrants(
    context: Context
): Map<PermissionKind, Boolean> = mapOf(
    PermissionKind.MICROPHONE to (
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        ),
    PermissionKind.NOTIFICATIONS to (
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ),
    PermissionKind.OVERLAY to Settings.canDrawOverlays(context),
    PermissionKind.ACCESSIBILITY to isAccessibilityEnabled(context),
    PermissionKind.WRITE_SETTINGS to Settings.System.canWrite(context),
    PermissionKind.DND_POLICY to (
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationPolicyAccessGranted == true
        ),
    PermissionKind.CONTACTS to (
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        ),
    PermissionKind.CALL_LOG to (
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_CALL_LOG
        ) == PackageManager.PERMISSION_GRANTED
        ),
    PermissionKind.CALL_PHONE to (
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        ),
    PermissionKind.ANSWER_PHONE_CALLS to (
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.ANSWER_PHONE_CALLS
        ) == PackageManager.PERMISSION_GRANTED
        )
)

/** Current checklist snapshot for routing and badge rendering. */
fun readPermissionChecklist(
    context: Context
): PermissionChecklistState = PermissionLogic.evaluate(
    sdkInt = Build.VERSION.SDK_INT,
    granted = readPermissionGrants(context)
)

/**
 * Pre-flight guard for screen-control entry points — reusable by
 * ToolExecutor (live/) before any tap/swipe/screen tool runs:
 * returns true when Accessibility is ON and the function may
 * proceed; when OFF it informs the user (toast) and opens Android
 * Accessibility Settings, returning false so the caller stops
 * instead of failing silently. Decision logic is the pure
 * [PermissionLogic.screenControlGuard].
 */
fun ensureAccessibilityForScreenControl(context: Context): Boolean =
    when (
        PermissionLogic.screenControlGuard(
            isAccessibilityEnabled(context)
        )
    ) {
        ScreenControlGuard.ALLOW -> true
        ScreenControlGuard.BLOCKED_ACCESSIBILITY_OFF -> {
            Toast.makeText(
                context,
                "Screen control ke liye pehle Accessibility " +
                    "on karo — Settings khul raha hai.",
                Toast.LENGTH_LONG
            ).show()
            openAccessibilitySettings(context)
            false
        }
    }

private fun shouldShowRationale(
    context: Context,
    permission: String
): Boolean {
    val activity = context.findActivity() ?: return false
    return ActivityCompat.shouldShowRequestPermissionRationale(
        activity, permission
    )
}

private fun Context.findActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

/** App Info page: the only path back from a permanent denial. */
private fun openAppSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:com.shadow.agent")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

private fun openOverlaySettings(context: Context) {
    val opened = runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:com.shadow.agent")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.isSuccess
    if (!opened) openAppSettings(context)
}

private fun openWriteSettings(context: Context) {
    val opened = runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:com.shadow.agent")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.isSuccess
    if (!opened) openAppSettings(context)
}

private fun openDndPolicySettings(context: Context) {
    val opened = runCatching {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.isSuccess
    if (!opened) openAppSettings(context)
}

/**
 * RECORD_AUDIO re-grant -> wake resume (v1.5.24), shared by
 * the permission checklist, onboarding and the Mini Orb.
 * Only a denied -> granted transition resumes, only when
 * wake is opted in, and never past a notification-Stop
 * opt-out latch ([WakePermissionResumeLogic]).
 */
fun resumeWakeAfterMicRegrant(
    context: Context,
    wasGranted: Boolean
) {
    if (wasGranted) return
    val app = context.applicationContext as? ShadowApplication
        ?: return
    val container = app.container
    container.applicationScope.launch {
        val prefs = runCatching {
            container.preferencesStore.preferences.first()
        }.getOrNull() ?: return@launch
        val action = com.shadow.agent.invocation
            .WakePermissionResumeLogic.decide(
                wasGranted = false,
                nowGranted = true,
                wakeOptedIn = prefs.wakeWordOptIn,
                // Persisted latch, not just the in-memory
                // mirror: a Stop tapped before process
                // death must still block the resume.
                stopOptOutLatched = com.shadow.agent.invocation
                    .NovaWakeWordService
                    .isStopLatched(context)
            )
        if (action == com.shadow.agent.invocation
                .WakePermissionResumeLogic.Action.RESUME_WAKE
        ) {
            com.shadow.agent.invocation.NovaWakeWordService
                .start(context.applicationContext)
        }
    }
}
