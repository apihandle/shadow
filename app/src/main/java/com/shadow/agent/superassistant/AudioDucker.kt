package com.shadow.agent.superassistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager

/**
 * Ducks other apps' audio while Nova speaks, via transient
 * may-duck audio focus ([AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK],
 * API 26+; Nova's minSdk is 26).
 *
 * [acquire]/[release] are idempotent (backed by the pure
 * [SuperAssistantLogic.DuckingTracker]): acquiring twice requests
 * focus once, releasing when not ducked is a no-op, so [release] is
 * safe in a `finally` block. Prefer [withDucking] where possible.
 */
class AudioDucker(context: Context) {

    private val appContext = context.applicationContext
    private val tracker = SuperAssistantLogic.DuckingTracker()

    val isDucked: Boolean get() = tracker.isDucked

    private val focusChangeListener =
        AudioManager.OnAudioFocusChangeListener { change ->
            // Permanent loss: the system has taken focus away, so the
            // tracker must not claim we still hold it.
            if (change == AudioManager.AUDIOFOCUS_LOSS) {
                tracker.reset()
            }
        }

    private val focusRequest: AudioFocusRequest by lazy {
        AudioFocusRequest.Builder(
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusChangeListener)
            .setWillPauseWhenDucked(false)
            .build()
    }

    private fun audioManager(): AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager

    /**
     * Requests ducking focus. Returns true when focus is held after
     * the call (including when it was already held).
     */
    @Synchronized
    fun acquire(): Boolean {
        if (!tracker.acquire()) return true // already ducked
        val granted = runCatching {
            audioManager()?.requestAudioFocus(focusRequest) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }.getOrDefault(false)
        if (!granted) tracker.release()
        return granted
    }

    /** Abandons ducking focus. No-op when not ducked. */
    @Synchronized
    fun release() {
        if (!tracker.release()) return
        runCatching {
            audioManager()?.abandonAudioFocusRequest(focusRequest)
        }
    }

    /**
     * Runs [block] with ducking held, always releasing afterwards —
     * even when [block] throws. If focus is refused, [block] still
     * runs (speech should not be blocked by a focus refusal).
     */
    inline fun <T> withDucking(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }
}
