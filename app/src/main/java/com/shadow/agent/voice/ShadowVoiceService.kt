package com.shadow.agent.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.shadow.agent.ShadowApplication
import com.shadow.agent.tile.ShadowQuickTileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Foreground service that owns continuous offline listening.
 *
 * It runs with the microphone foreground-service type on Android 10+,
 * checks RECORD_AUDIO before starting, shows the live listening state in
 * a persistent notification with a one-tap Stop action, and forwards
 * finalized transcripts to [transcriptCallback], which the agent
 * orchestrator registers in Phase 6.
 */
class ShadowVoiceService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeWord: String = "hey shadow"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        requestTileRefresh()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopListeningAndSelf()
            return START_NOT_STICKY
        }
        if (!hasRecordPermission()) {
            // Android 14+ rejects a microphone foreground service without
            // the permission; stop cleanly instead of crashing.
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundWithMicrophoneType(
            buildNotification("Shadow is starting")
        )
        startPipeline()
        return START_STICKY
    }

    override fun onDestroy() {
        val container = (application as ShadowApplication).container
        container.wakeWordDetector.stop()
        container.voskVoiceEngine.close()
        serviceScope.cancel()
        _isRunning.value = false
        requestTileRefresh()
        super.onDestroy()
    }

    private fun startPipeline() {
        val container = (application as ShadowApplication).container
        serviceScope.launch {
            try {
                val preferences = container.preferencesStore.preferences.first()
                wakeWord = preferences.wakeWord
                val packId = preferences.activeVoicePackId
                    ?: container.modelRegistry.downloadedVoicePacks()
                        .firstOrNull()?.id
                    ?: throw IllegalStateException(
                        "No voice pack is downloaded yet"
                    )
                container.voskVoiceEngine.load(packId)
                val started = container.wakeWordDetector.start(
                    wakeWord = wakeWord,
                    listener = voiceListener
                )
                if (!started) {
                    stopListeningAndSelf()
                    return@launch
                }
                updateNotification(listeningText())
            } catch (error: Exception) {
                updateNotification(
                    "Paused: ${error.message ?: "voice engine unavailable"}"
                )
                stopListeningAndSelf()
            }
        }
    }

    private val voiceListener = object : WakeWordDetector.Listener {
        override fun onWakeWordEvent(event: WakeWordDetector.WakeWordEvent) {
            vibrateCue()
            updateNotification("Recording command...")
        }

        override fun onVoiceCommandEvent(
            event: WakeWordDetector.VoiceCommandEvent
        ) {
            when (event) {
                is WakeWordDetector.VoiceCommandEvent.PartialTranscript -> {
                    updateNotification("Recording command: ${event.text}")
                }
                is WakeWordDetector.VoiceCommandEvent.FinalTranscript -> {
                    _lastTranscript.value = event.text
                    transcriptCallback?.invoke(event.text)
                    updateNotification(listeningText())
                }
            }
        }

        override fun onError(message: String) {
            updateNotification("Paused: $message")
            stopListeningAndSelf()
        }
    }

    private fun listeningText(): String =
        "Shadow listening for '${wakeWord.replaceFirstChar { it.uppercase() }}'"

    private fun stopListeningAndSelf() {
        val container = (application as ShadowApplication).container
        container.wakeWordDetector.stop()
        _isRunning.value = false
        requestTileRefresh()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    private fun startForegroundWithMicrophoneType(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, ShadowVoiceService::class.java)
            .setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openAppIntent = Intent().setClassName(packageName, MAIN_ACTIVITY)
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, ShadowApplication.CHANNEL_VOICE)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Shadow")
            .setContentText(text)
            .setContentIntent(openAppPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop",
                stopPendingIntent
            )
            .build()
    }

    private fun vibrateCue() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = getSystemService(VibratorManager::class.java)
                manager?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(60L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(
                        VibrationEffect.createOneShot(
                            60L,
                            VibrationEffect.DEFAULT_AMPLITUDE
                        )
                    )
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(60L)
                }
            }
        } catch (error: Exception) {
            // A missing vibrator must never break listening.
        }
    }

    private fun requestTileRefresh() {
        TileService.requestListeningState(
            this,
            ComponentName(this, ShadowQuickTileService::class.java)
        )
    }

    companion object {
        private const val ACTION_STOP = "com.shadow.agent.voice.ACTION_STOP"
        private const val NOTIFICATION_ID = 4101
        private const val REQUEST_STOP = 4102
        private const val REQUEST_OPEN_APP = 4103
        private const val MAIN_ACTIVITY = "com.shadow.agent.MainActivity"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _lastTranscript = MutableStateFlow<String?>(null)
        val lastTranscript: StateFlow<String?> = _lastTranscript.asStateFlow()

        /**
         * Finalized command transcripts are delivered here. The agent
         * orchestrator registers itself in Phase 6.
         */
        @Volatile
        var transcriptCallback: ((String) -> Unit)? = null

        /**
         * Starts the service only when RECORD_AUDIO is already granted,
         * as Android 14+ requires for a microphone foreground service.
         * Returns false when the caller must request permission first.
         */
        fun start(context: Context): Boolean {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
            val intent = Intent(context, ShadowVoiceService::class.java)
            ContextCompat.startForegroundService(context, intent)
            return true
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ShadowVoiceService::class.java))
        }
    }
}
