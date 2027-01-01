package com.shadow.agent.invocation

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.shadow.agent.MainActivity
import com.shadow.agent.ShadowApplication
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.live.ToolCall
import com.shadow.agent.study.StudyProfileStore
import com.shadow.agent.widget.NovaWidgetLogic
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.shadow.agent.ui.theme.AppearanceMode
import com.shadow.agent.ui.theme.ShadowAmber
import com.shadow.agent.ui.theme.ShadowSurface
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import com.shadow.agent.ui.theme.ShadowTheme
import com.shadow.agent.ui.novaEdgeToEdgePadding

/**
 * Translucent Mini Orb sheet (v1.5.3): opened by ACTION_ASSIST
 * (default-assistant gesture), the Quick Settings tile, or the
 * voice-interaction session, floating over the current app.
 * excludeFromRecents + noHistory in the manifest; scrim tap or
 * back dismisses instantly. Orb tap starts/stops the real Gemini
 * Live voice session; without an API key it routes to Nova main
 * for onboarding instead of pretending to listen.
 */
class NovaAssistActivity : androidx.appcompat.app.AppCompatActivity() {

    /**
     * Pending wake/tap mic start (v1.5.24): expires after
     * 15 s and retries a failed startMic(), instead of a
     * bare boolean that could auto-start the mic on a much
     * later manual connect or drop a failed start silently.
     */
    private val pendingMic = PendingWakeMicLogic()
    private val micAttemptRunning =
        java.util.concurrent.atomic.AtomicBoolean(false)

    /** Mini Orb overlay-token ownership (v1.5.24). */
    private var ownsOrbToken = false
    @Volatile private var orbResumed = false

    /** True when leaving into Nova main (session continues). */
    private var openedNova = false

    /**
     * True only for a proven internal launch (one-time
     * [com.shadow.agent.safety.InternalLaunchTokens] token
     * or same-package referrer). This activity is exported
     * for ACTION_ASSIST, so intent extras alone are
     * attacker-controlled and never trusted (v1.5.22).
     */
    private var internalLaunchValid = false

    /** Routine awaiting the user's tap; never auto-run. */
    private var pendingRoutine by mutableStateOf<String?>(null)

    /** Study-mode switch awaiting the user's tap. */
    private var pendingStudy by mutableStateOf(false)

    private fun validateInternalLaunch(intent: Intent?) {
        val token = intent?.getStringExtra(
            com.shadow.agent.safety.InternalLaunchTokens
                .EXTRA_TOKEN
        )
        internalLaunchValid =
            com.shadow.agent.safety.InternalLaunchTokens
                .consume(token) ||
                referrer?.host == packageName
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val container = (application as ShadowApplication).container
        if (granted) {
            // Mic re-grant also resumes opted-in wake (v1.5.24).
            com.shadow.agent.ui.onboarding
                .resumeWakeAfterMicRegrant(this, wasGranted = false)
            // Only start now if actually connected; otherwise
            // the pending request fires on CONNECTED (within
            // its expiry) instead of erroring "connect first".
            if (container.geminiLiveClient.connectionState.value ==
                ConnectionState.CONNECTED
            ) {
                if (!pendingMic.isPending) {
                    pendingMic.request(System.currentTimeMillis())
                }
                attemptPendingMic()
            }
        } else {
            pendingMic.clear()
            container.geminiLiveClient.reportMicPermissionDenied()
        }
    }

    /**
     * Runs pending mic-start attempts with retry/backoff
     * until success, expiry, or attempts exhausted.
     */
    private fun attemptPendingMic() {
        if (!micAttemptRunning.compareAndSet(false, true)) return
        val container = (application as ShadowApplication).container
        container.applicationScope.launch {
            try {
                while (pendingMic.shouldAttempt(
                        System.currentTimeMillis()
                    )
                ) {
                    if (container.geminiLiveClient
                            .connectionState.value !=
                        ConnectionState.CONNECTED
                    ) {
                        break
                    }
                    if (ContextCompat.checkSelfPermission(
                            this@NovaAssistActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        pendingMic.clear()
                        break
                    }
                    val started = container.geminiLiveClient
                        .startMic()
                    when (pendingMic.onAttemptResult(
                        started, System.currentTimeMillis()
                    )) {
                        PendingWakeMicLogic.AttemptOutcome
                            .RETRY -> delay(
                            PendingWakeMicLogic.retryDelayMs(
                                pendingMic.attemptCount
                            )
                        )
                        else -> break
                    }
                }
            } finally {
                micAttemptRunning.set(false)
            }
        }
    }

    /**
     * Scrim/back dismiss (v1.5.24, unified v1.5.26): stops
     * Live/TTS through the manual mic-stop = voice-sleep
     * path, which re-arms the wake word when enabled (green
     * dot stays) instead of leaving wake hard-paused by a
     * session the user thought they had closed. Opening
     * Nova main is the separate path that keeps the session.
     */
    private fun dismissAndStop() {
        pendingMic.clear()
        val container = (application as ShadowApplication).container
        container.manualMicStop()
        releaseOrbToken()
        finish()
    }

    /**
     * External-overlay hard guard (v1.5.26): the dark Mini
     * Orb sheet is NEVER shown while MainActivity is
     * foreground (resumed OR started/visible — Android
     * pauses MainActivity before creating this translucent
     * activity, so a resumed-only flag missed exactly this
     * launch). A verified wake redirects to Live in Home;
     * any other entry (tile/widget/assist) just brings Nova
     * main forward with NO auto-started Live session — the
     * user taps the mic there. Returns true when redirected
     * (caller must not show the sheet).
     */
    private fun redirectIfMainForeground(
        intent: Intent?
    ): Boolean {
        if (!com.shadow.agent.overlay.OverlayVisibility
                .isMainActivityForeground()
        ) {
            return false
        }
        val container = (application as ShadowApplication).container
        val verifiedWake = internalLaunchValid &&
            intent?.getBooleanExtra(
                NovaWakeWordService.EXTRA_WAKE, false
            ) == true
        if (verifiedWake &&
            !container.apiKeyStore.hasApiKey()
        ) {
            // No key: the existing OPEN_MAIN route below
            // explains and lands on key entry; it never
            // shows the sheet either.
            return false
        }
        pendingMic.clear()
        releaseOrbToken()
        openedNova = true
        if (verifiedWake) {
            container.onVerifiedWakeInForeground()
        }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
        )
        finish()
        return true
    }

    private fun acquireOrbToken() {
        if (!ownsOrbToken) {
            ownsOrbToken = com.shadow.agent.overlay
                .OverlayVisibility.acquire(
                    com.shadow.agent.overlay.OverlayVisibility
                        .TOKEN_MINI_ORB
                )
        }
    }

    private fun releaseOrbToken() {
        if (ownsOrbToken) {
            ownsOrbToken = false
            com.shadow.agent.overlay.OverlayVisibility.release(
                com.shadow.agent.overlay.OverlayVisibility
                    .TOKEN_MINI_ORB
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        validateInternalLaunch(intent)
        // Hard guard before any sheet content exists: never
        // show the dark overlay over foreground Nova.
        if (redirectIfMainForeground(intent)) return
        applyWakeLockScreenFlags(intent)
        val container = (application as ShadowApplication).container
        val hasApiKey = container.apiKeyStore.hasApiKey()
        val route = InvocationLogic.assistRoute(
            intent?.action, hasApiKey
        )
        if (route == InvocationLogic.AssistRoute.OPEN_MAIN) {
            // No-key wake/assist (v1.5.24): say WHY Nova main
            // is opening instead of silently landing there;
            // the extra lets main route to key entry.
            if (!hasApiKey) {
                Toast.makeText(
                    this,
                    InvocationLogic.NO_API_KEY_WAKE_EXPLANATION,
                    Toast.LENGTH_LONG
                ).show()
            }
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(
                        InvocationLogic.EXTRA_WAKE_NO_API_KEY,
                        !hasApiKey
                    )
            )
            openedNova = true
            finish()
            return
        }
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    dismissAndStop()
                }
            }
        )
        handleWidgetAction(intent)
        if (isFinishing) return
        setContent {
            val connection by container.geminiLiveClient
                .connectionState.collectAsState()
            LaunchedEffect(connection) {
                if (connection == ConnectionState.CONNECTED &&
                    pendingMic.isPending
                ) {
                    // Expiry/retry inside attemptPendingMic: a
                    // stale request clears instead of starting.
                    attemptPendingMic()
                }
            }
            // Overlay-token heartbeat (v1.5.24): while the orb
            // is resumed it holds TOKEN_MINI_ORB so wake stays
            // hard-paused over it even with no Live session;
            // the lease only lapses if this activity is gone.
            LaunchedEffect(Unit) {
                while (true) {
                    if (orbResumed && ownsOrbToken) {
                        com.shadow.agent.overlay.OverlayVisibility
                            .renew(
                                com.shadow.agent.overlay
                                    .OverlayVisibility
                                    .TOKEN_MINI_ORB
                            )
                    }
                    delay(30_000L)
                }
            }
            ShadowTheme(appearance = AppearanceMode.DARK) {
                var cameraOpen by remember { mutableStateOf(false) }
                MiniOrbSheet(
                    connection = container.geminiLiveClient
                        .connectionState.collectAsState().value,
                    micActive = container.geminiLiveClient
                        .micActive.collectAsState().value,
                    error = container.geminiLiveClient
                        .errorMessage.collectAsState().value,
                    pendingLabel = when {
                        pendingRoutine != null ->
                            "\"${pendingRoutine}\" routine " +
                                "chalao?"
                        pendingStudy -> "Study Mode chalu karun?"
                        else -> null
                    },
                    onPendingTap = { confirmPendingAction() },
                    onOrbTap = { toggleVoice() },
                    onCameraLens = { cameraOpen = true },
                    onDismiss = { dismissAndStop() },
                    onOpenNova = {
                        openedNova = true
                        releaseOrbToken()
                        startActivity(
                            Intent(this, MainActivity::class.java)
                                .addFlags(
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                                )
                        )
                        finish()
                    }
                )
                if (cameraOpen) {
                    com.shadow.agent.camera.CameraLensSheet(
                        onDismiss = { cameraOpen = false },
                        onCaptureJpeg = { jpeg ->
                            val client = container.geminiLiveClient
                            val sent = client.sendScreenImage(jpeg)
                            if (sent) {
                                client.sendText(
                                    "Camera photo dekho aur is " +
                                        "sawal ko step by step " +
                                        "solve karo."
                                )
                            }
                            sent
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Hard guard re-check: if Nova main became
        // foreground/visible behind this sheet (recents,
        // split-screen), yield to it instead of stacking
        // the dark overlay over her. The session is kept
        // (redirect, not dismissAndStop).
        if (redirectIfMainForeground(intent)) return
        orbResumed = true
        acquireOrbToken()
        com.shadow.agent.security.BiometricGate.register(this)
    }

    override fun onPause() {
        orbResumed = false
        // Backgrounded orb must not pause wake forever; the
        // session (if any) still hard-pauses on its own.
        releaseOrbToken()
        com.shadow.agent.security.BiometricGate.unregister(this)
        super.onPause()
    }

    override fun onDestroy() {
        releaseOrbToken()
        if (isFinishing && !openedNova &&
            !isChangingConfigurations
        ) {
            // Explicit dismiss already stopped mic/session;
            // any other finish must not leave a pending mic
            // request armed behind it.
            pendingMic.clear()
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        validateInternalLaunch(intent)
        if (redirectIfMainForeground(intent)) return
        applyWakeLockScreenFlags(intent)
        handleWidgetAction(intent)
    }

    /**
     * Wake-word entry only (v1.5.21): show the compact orb
     * over the lock screen and turn the display on, pairing
     * with the service's 2 s ACQUIRE_CAUSES_WAKEUP lock.
     * Assist/widget entries keep normal lock behaviour.
     */
    private fun applyWakeLockScreenFlags(intent: Intent?) {
        // Lock-screen display is a privileged extra: honoured
        // only for a proven internal launch, never from a
        // forged EXTRA_WAKE by another app.
        if (!internalLaunchValid ||
            intent?.getBooleanExtra(
                NovaWakeWordService.EXTRA_WAKE, false
            ) != true
        ) {
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window?.addFlags(
                android.view.WindowManager.LayoutParams
                    .FLAG_SHOW_WHEN_LOCKED or
                    android.view.WindowManager.LayoutParams
                    .FLAG_TURN_SCREEN_ON
            )
        }
    }

    /**
     * Widget/shortcut entry (v1.5.5): Talk = plain Mini Orb,
     * Study = teacher mode on the next/live session, Routine =
     * run it through the SafetyGate-checked ToolExecutor and
     * show the honest result, Quick Ask = main text input.
     */
    private fun handleWidgetAction(intent: Intent?) {
        // Hey Nova wake: auto mic + lock-screen orb only for
        // a proven internal launch. A forged EXTRA_WAKE from
        // another app just shows the plain orb; the user taps
        // to talk.
        if (intent?.getBooleanExtra(
                NovaWakeWordService.EXTRA_WAKE, false
            ) == true
        ) {
            if (internalLaunchValid) {
                window?.decorView?.let {
                    com.shadow.agent.core.NovaHapticsController
                        .confirm(it)
                }
                onWakeDetected()
            }
            return
        }
        val action = NovaWidgetLogic.Action.fromId(
            intent?.getStringExtra(NovaWidgetLogic.EXTRA_ACTION)
        )
        when (action) {
            NovaWidgetLogic.Action.TALK -> Unit
            // Extras never execute anything by themselves
            // (exported activity): study/routine wait for the
            // user's explicit tap on the orb sheet.
            NovaWidgetLogic.Action.STUDY -> pendingStudy = true
            NovaWidgetLogic.Action.ROUTINE -> {
                pendingRoutine = intent?.getStringExtra(
                    NovaWidgetLogic.EXTRA_ROUTINE
                ) ?: NovaWidgetLogic.DEFAULT_TOP_ROUTINE
            }
            NovaWidgetLogic.Action.QUICK_ASK -> Unit
        }
    }

    /** User tapped the pending study/routine confirmation. */
    private fun confirmPendingAction() {
        val container = (application as ShadowApplication).container
        val routine = pendingRoutine
        when {
            routine != null -> {
                pendingRoutine = null
                val args = mapOf("name" to routine)
                container.toolExecutor
                    .grantConfirmationFromUserTap(
                        "run_routine", args
                    )
                container.applicationScope.launch {
                    val outcome = runCatching {
                        container.toolExecutor.execute(
                            ToolCall(
                                id = "widget-routine-" +
                                    System.currentTimeMillis(),
                                name = "run_routine",
                                args = args +
                                    ("confirmed" to "true")
                            )
                        )
                    }.getOrNull()
                    container.geminiLiveClient.appendLocalExchange(
                        "$routine routine chalao",
                        outcome?.result
                            ?: "Routine chal nahi paya."
                    )
                }
            }
            pendingStudy -> {
                pendingStudy = false
                val profile = runCatching {
                    StudyProfileStore(applicationContext).load()
                }.getOrNull()
                container.geminiLiveClient
                    .reconnectWithMode(true, profile)
            }
            else -> Unit
        }
    }

    /**
     * Wake-word entry: never drop the event. In Error state,
     * explicitly clear + retry the Live session and start the
     * mic once connected (pendingMic); CONNECTING queues
     * the mic; CONNECTED starts it now.
     */
    private fun onWakeDetected() {
        val container = (application as ShadowApplication).container
        val client = container.geminiLiveClient
        val micGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        when (client.connectionState.value) {
            ConnectionState.CONNECTED -> {
                pendingMic.request(System.currentTimeMillis())
                if (micGranted) attemptPendingMic()
                else micPermissionLauncher.launch(
                    Manifest.permission.RECORD_AUDIO
                )
            }
            ConnectionState.CONNECTING -> {
                pendingMic.request(System.currentTimeMillis())
                // Race (v1.5.22): session may have connected
                // between the when-check and here, with no
                // further state change to re-fire the
                // LaunchedEffect — start the mic directly.
                if (client.connectionState.value ==
                    ConnectionState.CONNECTED && micGranted
                ) {
                    attemptPendingMic()
                }
            }
            ConnectionState.ERROR -> {
                pendingMic.request(System.currentTimeMillis())
                client.clearError()
                container.connectLive()
                client.retry()
                if (!micGranted) {
                    micPermissionLauncher.launch(
                        Manifest.permission.RECORD_AUDIO
                    )
                }
            }
            else -> toggleVoice()
        }
    }

    private fun toggleVoice() {
        val container = (application as ShadowApplication).container
        val client = container.geminiLiveClient
        val micGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        when {
            // Mic stop = voice-sleep path (v1.5.26): stop
            // Live/TTS only, re-arm wake when enabled.
            client.micActive.value -> container.manualMicStop()
            client.connectionState.value ==
                ConnectionState.CONNECTED -> {
                pendingMic.request(System.currentTimeMillis())
                if (micGranted) attemptPendingMic()
                else micPermissionLauncher.launch(
                    Manifest.permission.RECORD_AUDIO
                )
            }
            client.connectionState.value ==
                ConnectionState.CONNECTING -> {
                // Queue the tap (v1.5.24): mic starts on
                // connect within the pending expiry instead
                // of the tap doing nothing.
                pendingMic.request(System.currentTimeMillis())
                if (!micGranted) {
                    micPermissionLauncher.launch(
                        Manifest.permission.RECORD_AUDIO
                    )
                }
            }
            else -> {
                pendingMic.request(System.currentTimeMillis())
                container.connectLive()
                if (!micGranted) {
                    micPermissionLauncher.launch(
                        Manifest.permission.RECORD_AUDIO
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniOrbSheet(
    connection: ConnectionState,
    micActive: Boolean,
    error: String?,
    pendingLabel: String? = null,
    onPendingTap: () -> Unit = {},
    onOrbTap: () -> Unit,
    onCameraLens: () -> Unit = {},
    onDismiss: () -> Unit,
    onOpenNova: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable { onDismiss() },
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .novaEdgeToEdgePadding()
                .padding(16.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(ShadowSurface)
                .clickable(enabled = false) {}
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(88.dp)
                    .clip(CircleShape)
                    .background(
                        if (micActive) ShadowAmber
                        else ShadowTextSecondary
                    )
                    .clickable { onOrbTap() },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "N", color = Color.Black, fontSize = 34.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                when {
                    micActive -> "Sun raha hun, bolo..."
                    connection == ConnectionState.CONNECTING ->
                        "Connect ho raha hai..."
                    connection == ConnectionState.CONNECTED ->
                        "Orb dabao aur bolo"
                    else -> "Nova se baat karne ke liye orb dabao"
                },
                color = ShadowTextPrimary, fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )
            if (!error.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    error, color = ShadowAmber, fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }
            if (pendingLabel != null) {
                Spacer(Modifier.height(14.dp))
                Text(
                    pendingLabel, color = Color.Black,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(ShadowAmber)
                        .clickable { onPendingTap() }
                        .padding(
                            horizontal = 18.dp,
                            vertical = 10.dp
                        )
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                "Camera lens", color = ShadowAmber,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onCameraLens() }
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "Nova kholo", color = ShadowAmber,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onOpenNova() }
            )
        }
    }
}
