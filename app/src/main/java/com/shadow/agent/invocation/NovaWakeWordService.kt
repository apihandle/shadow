package com.shadow.agent.invocation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import com.shadow.agent.ShadowApplication
import com.shadow.agent.core.ThermalLogic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Foreground service hosting the "Hey Nova" wake-word engine
 * (v1.5.13, model trained locally from the user's own voice).
 *
 * Started only on explicit opt-in (Settings toggle / app open
 * with opt-in already on). The engine itself re-checks every
 * Zero-Harm guard before touching the mic; this service adds
 * the live environment (battery, saver, call, screen), pauses
 * on thermal pressure, and stops immediately on opt-out,
 * emergency stop, or the notification Stop action. Wake opens
 * the Mini Orb and starts the Gemini Live session.
 */
class NovaWakeWordService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var engine: NovaWakeWordEngine? = null
    @Volatile private var optedIn = false
    @Volatile private var thermalPaused = false
    @Volatile private var threshold = WakeWordConstants.THRESHOLD

    private val envReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshEngine()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        if (!startForegroundCompat()) {
            // e.g. mic-type FGS without RECORD_AUDIO (API 34+):
            // surface the exact reason, never die silently.
            stopSelf()
            return
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        registerReceiver(envReceiver, filter)
        val app = application as ShadowApplication
        scope.launch {
            app.container.preferencesStore.preferences.collect { prefs ->
                optedIn = prefs.wakeWordOptIn
                threshold = prefs.wakeThreshold
                engine?.threshold = threshold
                if (!optedIn) {
                    WakeWordRuntime.publish(
                        WakeWordRuntime.Status(
                            running = false,
                            reason = "Wake word band hai (Settings se ON karo)",
                            threshold = threshold
                        )
                    )
                    stopSelf()
                } else {
                    refreshEngine()
                }
            }
        }
        scope.launch {
            app.thermalGuard.tier.collect { tier ->
                thermalPaused = ThermalLogic.policyFor(tier).pauseWakeWord
                refreshEngine()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // Notification Stop = opt out, so it stays off.
            scope.launch {
                (application as ShadowApplication).container
                    .preferencesStore.setWakeWordOptIn(false)
            }
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundCompat()) {
            stopSelf()
            return START_NOT_STICKY
        }
        refreshEngine()
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        runCatching { unregisterReceiver(envReceiver) }
        engine?.destroy()
        engine = null
        if (!WakeWordRuntime.status.value.testMode) {
            WakeWordRuntime.update {
                it.copy(running = false, rms = 0f, confidence = 0f)
            }
        }
        scope.cancel()
        super.onDestroy()
    }

    @Synchronized
    private fun refreshEngine() {
        if (testPaused) {
            engine?.stop()
            return
        }
        if (!optedIn) {
            engine?.stop()
            return
        }
        if (thermalPaused) {
            engine?.stop()
            WakeWordRuntime.publish(
                WakeWordRuntime.Status(
                    running = false, threshold = threshold,
                    reason = "Phone garam hai — wake word pause hai"
                )
            )
            return
        }
        val current = engine ?: NovaWakeWordEngine(
            applicationContext,
            onLevel = { rms, conf ->
                WakeWordRuntime.update {
                    it.copy(rms = rms, confidence = conf)
                }
            }
        ) { onWake() }.also { engine = it }
        current.threshold = threshold
        if (current.isRunning) {
            WakeWordRuntime.update {
                it.copy(running = true, threshold = threshold,
                    reason = "Listening")
            }
            return
        }
        val result = current.start(
            listeningModeOn = true,
            environment = environment()
        )
        Log.i(TAG, "engine start result=$result " +
            "decision=${current.lastDecision} " +
            "detail=${current.lastFailureDetail}")
        WakeWordRuntime.publish(
            WakeWordRuntime.Status(
                running = result ==
                    NovaWakeWordEngine.StartResult.STARTED ||
                    result ==
                    NovaWakeWordEngine.StartResult.ALREADY_RUNNING,
                reason = WakeWordRuntime.reasonFor(
                    result, current.lastDecision,
                    current.lastFailureDetail
                ),
                threshold = threshold
            )
        )
        if (result == NovaWakeWordEngine.StartResult.MODEL_MISSING ||
            result == NovaWakeWordEngine.StartResult.MODEL_INVALID ||
            result == NovaWakeWordEngine.StartResult.NO_PERMISSION
        ) {
            // Nothing to wait for: stop instead of idling.
            // Reason stays published for Home/Settings.
            stopSelf()
        }
        // NOT_READY / MIC_FAILED: stay foreground, envReceiver
        // and next app-open retry on change.
    }

    private fun onWake() {
        // Immediate feedback so the user knows it worked:
        // haptic (foreground view if Nova is on screen; the
        // orb activity also fires one), subtle chime, and an
        // orb-pulse timestamp Home/Mini Orb render.
        com.shadow.agent.core.NovaHapticsController.confirm()
        WakeWordRuntime.update {
            it.copy(
                running = false, rms = 0f, confidence = 0f,
                reason = "Hey Nova suna gaya!",
                wakePulseAtMs = System.currentTimeMillis()
            )
        }
        playWakeChime()
        // Engine already stopped itself (mic handoff to Live).
        val intent = Intent(this, NovaAssistActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            .putExtra(EXTRA_WAKE, true)
        runCatching { startActivity(intent) }
        // Re-arm listening after the orb session; prefs/thermal
        // collectors also refresh, this covers the common path.
        scope.launch {
            kotlinx.coroutines.delay(REARM_DELAY_MS)
            val stillIn = runCatching {
                (application as ShadowApplication).container
                    .preferencesStore.preferences.first().wakeWordOptIn
            }.getOrDefault(false)
            optedIn = stillIn
            refreshEngine()
        }
    }

    /** Short local chime, no permission, self-releasing. */
    private fun playWakeChime() {
        Thread {
            runCatching {
                val tone = android.media.ToneGenerator(
                    android.media.AudioManager.STREAM_NOTIFICATION,
                    40
                )
                tone.startTone(
                    android.media.ToneGenerator.TONE_PROP_BEEP, 150
                )
                Thread.sleep(250)
                tone.release()
            }.onFailure { Log.w(TAG, "wake chime failed", it) }
        }.apply { isDaemon = true; start() }
    }

    private fun environment(): InvocationLogic.WakeEnvironment {
        val battery = registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else 100
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val power = getSystemService(PowerManager::class.java)
        val audio = getSystemService(AudioManager::class.java)
        return InvocationLogic.WakeEnvironment(
            userOptIn = optedIn,
            modelBundled = NovaWakeWordEngine.isModelAssetPresent(this),
            batteryPercent = percent,
            charging = charging,
            batterySaverOn = power?.isPowerSaveMode == true,
            inCall = audio?.mode == AudioManager.MODE_IN_CALL ||
                audio?.mode == AudioManager.MODE_IN_COMMUNICATION,
            screenOn = power?.isInteractive == true
        )
    }

    private fun startForegroundCompat(): Boolean {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, "Hey Nova wake word",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Nova 'Hey Nova' sun raha hai"
                setShowBadge(false)
            }
        )
        val stopIntent = PendingIntent.getService(
            this, 41,
            Intent(this, NovaWakeWordService::class.java)
                .setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 42,
            Intent().setClassName(packageName, "com.shadow.agent.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification =
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("\"Hey Nova\" sun raha hai")
                .setContentText("Bolne par Nova khul jayega. Band karne ke liye Stop dabao.")
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
                .build()
        return runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.onFailure {
            Log.e(TAG, "startForeground failed", it)
            WakeWordRuntime.publish(
                WakeWordRuntime.Status(
                    running = false, threshold = threshold,
                    reason = "Wake service start fail: " +
                        (it.message ?: it.javaClass.simpleName) +
                        " (mic permission check karo)"
                )
            )
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "NovaWakeWord"
        @Volatile private var instance: NovaWakeWordService? = null
        @Volatile private var testPaused = false

        /** Settings test meter owns the mic while it runs. */
        fun pauseForTest() {
            testPaused = true
            instance?.engine?.stop()
        }

        fun resumeAfterTest(context: Context) {
            testPaused = false
            val svc = instance
            if (svc != null) svc.refreshEngine() else start(context)
        }

        const val EXTRA_WAKE = "com.shadow.agent.extra.WAKE"
        private const val ACTION_STOP = "com.shadow.agent.action.WAKE_STOP"
        private const val CHANNEL_ID = "nova_wake_word"
        private const val NOTIFICATION_ID = 1513
        private const val REARM_DELAY_MS = 60_000L

        /**
         * Start only from a foreground context (toggle / app
         * open). Permission is checked first: a microphone-type
         * FGS without RECORD_AUDIO throws on API 34+ and was
         * the silent-death path. Failure reason is published.
         */
        fun start(context: Context): Boolean {
            if (ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                WakeWordRuntime.publish(
                    WakeWordRuntime.Status(
                        running = false,
                        reason = WakeWordRuntime.reasonFor(
                            NovaWakeWordEngine.StartResult
                                .NO_PERMISSION
                        )
                    )
                )
                Log.w(TAG, "start refused: no RECORD_AUDIO")
                return false
            }
            return runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, NovaWakeWordService::class.java)
                )
                true
            }.onFailure {
                Log.e(TAG, "startForegroundService failed", it)
                WakeWordRuntime.publish(
                    WakeWordRuntime.Status(
                        running = false,
                        reason = "Wake service start fail: " +
                            (it.message
                                ?: it.javaClass.simpleName)
                    )
                )
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(
                    Intent(context, NovaWakeWordService::class.java)
                )
            }
        }
    }
}
