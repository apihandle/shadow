package com.shadow.agent.tile

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.shadow.agent.ShadowApplication
import com.shadow.agent.invocation.InvocationLogic
import com.shadow.agent.invocation.NovaAssistActivity
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.safety.InternalLaunchTokens

/**
 * Quick Settings "Ask Nova" Ghost Tile (v1.5.3): collapses the
 * shade and opens the translucent Mini Orb sheet over the current
 * app. API 34+ must use startActivityAndCollapse(PendingIntent)
 * with FLAG_IMMUTABLE; API 26-33 uses the Intent overload.
 * Branching decision is pure logic in [InvocationLogic].
 */
class NovaQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, NovaAssistActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            // One-time internal token (v1.5.22), minted at
            // click time so it is fresh when the PendingIntent
            // fires immediately below.
            .putExtra(
                InternalLaunchTokens.EXTRA_TOKEN,
                InternalLaunchTokens.mint()
            )
        when (InvocationLogic.tileLaunchMode(Build.VERSION.SDK_INT)) {
            InvocationLogic.TileLaunchMode.PENDING_INTENT -> {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    REQUEST_ASK_NOVA,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pendingIntent)
            }
            InvocationLogic.TileLaunchMode.LEGACY_INTENT -> {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        val connected = (application as ShadowApplication).container
            .geminiLiveClient.connectionState.value ==
            ConnectionState.CONNECTED
        tile.state = if (connected) Tile.STATE_ACTIVE
        else Tile.STATE_INACTIVE
        tile.label = "Ask Nova"
        tile.icon = Icon.createWithResource(
            this, android.R.drawable.ic_btn_speak_now
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (connected) "Live · Connected"
            else "Tap to ask"
        }
        tile.updateTile()
    }

    companion object {
        private const val REQUEST_ASK_NOVA = 4201
    }
}
