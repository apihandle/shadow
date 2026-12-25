package com.shadow.agent.tile

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.shadow.agent.ShadowApplication
import com.shadow.agent.live.ConnectionState

/**
 * Quick Settings tile: shows the Gemini Live connection state and opens
 * Shadow on tap (mic + chat live in the app).
 */
class ShadowQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent().setClassName(packageName, MAIN_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_OPEN,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        val connected = (application as ShadowApplication).container
            .geminiLiveClient.connectionState.value ==
            ConnectionState.CONNECTED
        tile.state = if (connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Shadow"
        tile.icon = Icon.createWithResource(
            this, android.R.drawable.ic_btn_speak_now
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (connected) "Live · Connected" else "Tap to open"
        }
        tile.updateTile()
    }

    companion object {
        private const val MAIN_ACTIVITY = "com.shadow.agent.MainActivity"
        private const val REQUEST_OPEN = 4201
    }
}
