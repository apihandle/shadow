package com.shadow.agent.camera

/**
 * Pure frame-streaming config for the Camera tab (v1.5.19):
 * RAM-only JPEG, longest side <= 720 px, ~60% quality, streamed
 * to the existing Gemini Live session at a configurable
 * 0.5-1.0 FPS. No Android APIs; JVM unit-testable.
 */
object CameraFrameLogic {
    const val MAX_DIMENSION_PX = 720
    const val JPEG_QUALITY = 60
    const val MIN_FPS = 0.5f
    const val MAX_FPS = 1.0f
    val FPS_OPTIONS: List<Float> = listOf(0.5f, 0.75f, 1.0f)

    fun clampFps(fps: Float): Float =
        if (fps.isNaN()) MIN_FPS else fps.coerceIn(MIN_FPS, MAX_FPS)

    /** Milliseconds between streamed frames at [fps] (clamped). */
    fun intervalMs(fps: Float): Long =
        (1000f / clampFps(fps)).toLong().coerceAtLeast(1L)

    /**
     * A frame may be sent only while streaming, not frozen, the
     * Live session accepted the previous frame path (caller
     * checks connection), and the FPS interval has elapsed.
     * [lastSentMs] < 0 means nothing sent yet.
     */
    fun shouldSendFrame(
        nowMs: Long,
        lastSentMs: Long,
        fps: Float,
        streaming: Boolean,
        frozen: Boolean
    ): Boolean {
        if (!streaming || frozen) return false
        if (lastSentMs < 0L) return true
        return nowMs - lastSentMs >= intervalMs(fps)
    }

    enum class Lens { BACK, FRONT }

    fun toggled(lens: Lens): Lens =
        if (lens == Lens.BACK) Lens.FRONT else Lens.BACK

    /**
     * Torch is only effective when the bound camera actually has
     * a flash unit (front cameras usually do not). The UI must
     * say so honestly instead of showing a fake "on" state.
     */
    fun flashEffective(requested: Boolean, hasFlashUnit: Boolean): Boolean =
        requested && hasFlashUnit

    /**
     * Async-bind guard (v1.5.22): a CameraX provider future that
     * completes after the tab/sheet was left (or after ON_STOP /
     * a newer bind attempt) must NOT bind — that was the sensor
     * staying on after leaving Camera. Bind only while the
     * screen is still active, this attempt is still the current
     * generation, and the lifecycle is at least STARTED.
     */
    fun bindAllowed(
        screenActive: Boolean,
        attemptGeneration: Int,
        currentGeneration: Int,
        lifecycleStarted: Boolean
    ): Boolean = screenActive && lifecycleStarted &&
        attemptGeneration == currentGeneration

    /**
     * True only when frames are really reaching the Live
     * session: streaming intent alone (or a bound preview with
     * a dead connection) is NOT "Live Vision".
     */
    fun isActuallyLive(
        streaming: Boolean,
        bound: Boolean,
        connected: Boolean,
        framesSent: Long
    ): Boolean = streaming && bound && connected &&
        framesSent > 0L

    /**
     * The one tiny viewfinder badge, honest about state
     * (v1.5.22): "Live Vision" only via [isActuallyLive];
     * connecting / disconnected / dropped frames are said out
     * loud instead of silently dropping frames behind a Live
     * badge. Frozen wins over streaming (frames are paused);
     * a plain [status] shows only when not streaming.
     */
    fun liveBadge(
        streaming: Boolean,
        bound: Boolean,
        connected: Boolean,
        framesSent: Long,
        framesDropped: Long,
        frozen: Boolean,
        status: String?
    ): String? = when {
        frozen -> "Frozen"
        !streaming -> status
        !bound -> "Camera khul raha hai..."
        !connected -> if (framesDropped > 0L) {
            "Live connect nahi hua — $framesDropped frame drop"
        } else {
            "Live connect ho raha hai..."
        }
        framesSent <= 0L -> "Live shuru ho raha hai..."
        framesDropped > 0L ->
            "Live Vision · $framesDropped frame drop"
        else -> "Live Vision"
    }
}
