package com.shadow.agent.invocation

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.shadow.agent.ShadowApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Wake-word re-arm receiver (v1.5.24): BOOT_COMPLETED,
 * MY_PACKAGE_REPLACED (app update) and the bounded restart
 * retry alarm ([WakeBootLogic.ACTION_RESTART_RETRY]).
 *
 * Re-arms the microphone foreground service only when the
 * user opted in, RECORD_AUDIO is still granted and no
 * persisted Stop/emergency latch is set ([WakeBootLogic]).
 * BOOT_COMPLETED / MY_PACKAGE_REPLACED are exempt from the
 * Android 12+ foreground-service start restrictions; if the
 * Android 14 mic while-in-use rules still refuse the start,
 * [NovaWakeWordService.start] catches it, publishes the
 * reason and schedules the bounded backoff retry, ending in
 * a tap-to-rearm notification — never a silent death and
 * never a surprise mic.
 *
 * Manifest-declared, not exported: both system actions are
 * protected broadcasts, and the retry alarm is an explicit
 * PendingIntent created by Nova itself. LOCKED_BOOT_COMPLETED
 * is deliberately not handled: opt-in lives in
 * credential-encrypted DataStore, unreadable before first
 * unlock, so BOOT_COMPLETED is the earliest honest re-arm.
 */
class NovaWakeBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (!WakeBootLogic.isRearmAction(action)) return
        val appContext = context.applicationContext
        // DataStore read is async; goAsync keeps the process
        // alive for it, with a hard timeout so a wedged read
        // cannot hold the broadcast open.
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val app = appContext as? ShadowApplication
                val optIn = if (app == null) {
                    false
                } else {
                    withTimeoutOrNull(PREFS_TIMEOUT_MS) {
                        app.container.preferencesStore
                            .preferences.first().wakeWordOptIn
                    } ?: false
                }
                val micGranted = ContextCompat
                    .checkSelfPermission(
                        appContext,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                val decision = WakeBootLogic.decide(
                    action = action,
                    wakeWordOptIn = optIn,
                    recordAudioGranted = micGranted,
                    stopLatched = NovaWakeWordService
                        .isStopLatched(appContext)
                )
                Log.i(TAG, "re-arm $action -> $decision")
                when (decision) {
                    WakeBootLogic.Decision.REARM -> {
                        val started = NovaWakeWordService
                            .start(appContext)
                        Log.i(TAG, "re-arm start=$started")
                    }
                    WakeBootLogic.Decision.NO_MIC_PERMISSION -> {
                        // Opted in but permission revoked while
                        // we were gone: honest diagnostic, the
                        // next app open surfaces it; no retry
                        // loop can fix a missing permission.
                        WakeWordRuntime.update {
                            WakeWordRuntime.error(
                                it,
                                WakeWordRuntime.reasonFor(
                                    NovaWakeWordEngine
                                        .StartResult
                                        .NO_PERMISSION
                                )
                            ).copy(
                                serviceState =
                                    WakeServiceState.STOPPED
                            )
                        }
                        NovaWakeWordService
                            .postRearmNotification(
                                appContext,
                                "Mic permission band hai — " +
                                    "Nova kholkar wake word " +
                                    "dobara ON karo."
                            )
                    }
                    else -> Unit // opted out / latched / ignored
                }
            } catch (e: Exception) {
                Log.e(TAG, "re-arm failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "NovaWakeBoot"
        const val PREFS_TIMEOUT_MS = 8_000L
    }
}
