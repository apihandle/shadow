package com.shadow.agent.superassistant

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.view.KeyEvent

/**
 * Controls whatever media is playing: play, pause, next, previous and
 * seek +30s.
 *
 * Primary path is [MediaSessionManager.getActiveSessions], which
 * requires the notification-listener component
 * ([NovaNotificationService]) to be enabled by the user. When no
 * session is reachable (listener not granted, no active session, or
 * a [SecurityException]), it falls back to
 * [AudioManager.dispatchMediaKeyEvent], which routes to the current
 * media session without any special access.
 */
class MediaControllerHelper(context: Context) {

    private val appContext = context.applicationContext

    /** Dispatches a validated [SuperAssistantLogic.MediaAction]. */
    fun dispatch(action: SuperAssistantLogic.MediaAction): Boolean {
        val controller = activeController()
        if (controller != null && dispatchViaController(controller, action)) {
            return true
        }
        return dispatchViaKeyEvent(action)
    }

    /**
     * Dispatches a raw action string (`"play"`, `"next"`,
     * `"seek_forward_30"`, ...). Returns false for unknown actions;
     * use [SuperAssistantLogic.validateMediaAction] for the error text.
     */
    fun dispatch(rawAction: String?): Boolean {
        val action = SuperAssistantLogic.parseMediaAction(rawAction)
            ?: return false
        return dispatch(action)
    }

    /**
     * "Title - Artist (package)" for the current session, redacted,
     * or null when no session/metadata is reachable.
     */
    fun nowPlayingSummary(): String? {
        val controller = activeController() ?: return null
        val metadata = runCatching { controller.metadata }.getOrNull()
            ?: return null
        val title = metadata.getString(
            android.media.MediaMetadata.METADATA_KEY_TITLE
        )?.trim().orEmpty()
        val artist = metadata.getString(
            android.media.MediaMetadata.METADATA_KEY_ARTIST
        )?.trim().orEmpty()
        if (title.isEmpty() && artist.isEmpty()) return null
        val label = listOf(title, artist)
            .filter { it.isNotEmpty() }.joinToString(" - ")
        return SuperAssistantLogic.redactNotificationText(
            "$label (${controller.packageName})"
        )
    }

    private fun activeController(): MediaController? {
        val manager = appContext.getSystemService(
            Context.MEDIA_SESSION_SERVICE
        ) as? MediaSessionManager ?: return null
        val component = ComponentName(
            appContext, NovaNotificationService::class.java
        )
        val sessions = runCatching {
            manager.getActiveSessions(component)
        }.getOrNull().orEmpty()
        if (sessions.isEmpty()) return null
        // Prefer a session that is actually playing.
        return sessions.firstOrNull { controller ->
            runCatching { controller.playbackState?.state }
                .getOrNull() == PlaybackState.STATE_PLAYING
        } ?: sessions.first()
    }

    private fun dispatchViaController(
        controller: MediaController,
        action: SuperAssistantLogic.MediaAction
    ): Boolean = runCatching {
        val controls = controller.transportControls
        when (action) {
            SuperAssistantLogic.MediaAction.PLAY -> controls.play()
            SuperAssistantLogic.MediaAction.PAUSE -> controls.pause()
            SuperAssistantLogic.MediaAction.NEXT -> controls.skipToNext()
            SuperAssistantLogic.MediaAction.PREVIOUS ->
                controls.skipToPrevious()
            SuperAssistantLogic.MediaAction.SEEK_FORWARD_30 -> {
                val position = controller.playbackState?.position
                    ?: return@runCatching false
                controls.seekTo(position + SEEK_FORWARD_MS)
            }
        }
        true
    }.getOrDefault(false)

    private fun dispatchViaKeyEvent(
        action: SuperAssistantLogic.MediaAction
    ): Boolean {
        val audio = appContext.getSystemService(
            Context.AUDIO_SERVICE
        ) as? AudioManager ?: return false
        val keyCode = when (action) {
            SuperAssistantLogic.MediaAction.PLAY ->
                KeyEvent.KEYCODE_MEDIA_PLAY
            SuperAssistantLogic.MediaAction.PAUSE ->
                KeyEvent.KEYCODE_MEDIA_PAUSE
            SuperAssistantLogic.MediaAction.NEXT ->
                KeyEvent.KEYCODE_MEDIA_NEXT
            SuperAssistantLogic.MediaAction.PREVIOUS ->
                KeyEvent.KEYCODE_MEDIA_PREVIOUS
            SuperAssistantLogic.MediaAction.SEEK_FORWARD_30 ->
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        }
        return runCatching {
            audio.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            )
            audio.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_UP, keyCode)
            )
            true
        }.getOrDefault(false)
    }

    companion object {
        const val SEEK_FORWARD_MS = 30_000L
    }
}
