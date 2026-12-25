package com.shadow.agent.tile

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.shadow.agent.ShadowApplication
import com.shadow.agent.voice.ShadowVoiceService

/**
 * Quick Settings tile that toggles offline voice listening without opening
 * the app. When the microphone permission or a downloaded Vosk voice pack
 * is missing, the tile opens onboarding instead of starting a service that
 * cannot listen.
 */
class ShadowQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        if (ShadowVoiceService.isRunning.value) {
            ShadowVoiceService.stop(this)
            syncTileState()
            return
        }
        if (!hasRecordPermission() || !hasDownloadedVoicePack()) {
            openOnboarding()
            return
        }
        val started = ShadowVoiceService.start(this)
        if (!started) {
            openOnboarding()
            return
        }
        syncTileState()
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        val listening = ShadowVoiceService.isRunning.value
        tile.state = if (listening) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Shadow"
        tile.icon = Icon.createWithResource(
            this,
            android.R.drawable.ic_btn_speak_now
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (listening) "Listening" else "Tap to start"
        }
        tile.updateTile()
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    private fun hasDownloadedVoicePack(): Boolean {
        val container = (application as ShadowApplication).container
        return container.modelRegistry.downloadedVoicePacks().isNotEmpty()
    }

    private fun openOnboarding() {
        val intent = Intent().setClassName(packageName, MAIN_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_ONBOARDING,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        private const val MAIN_ACTIVITY = "com.shadow.agent.MainActivity"
        private const val REQUEST_ONBOARDING = 4201
    }
}
