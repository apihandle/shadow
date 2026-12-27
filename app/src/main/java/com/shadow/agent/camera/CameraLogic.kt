package com.shadow.agent.camera

/**
 * Pure camera-vision logic (v1.5.6): 60 s idle auto-unbind timer,
 * downscale maths, and the typed camera-request matcher. No
 * Android APIs, so all of it is JVM unit-testable. The CameraX
 * wiring lives in CameraLensSheet.
 */
object CameraLogic {

    const val IDLE_TIMEOUT_MS = 60_000L
    const val MAX_DIMENSION_PX = 720
    const val JPEG_QUALITY = 60

    /**
     * Target size with the longest side capped at [maxPx],
     * aspect preserved, never upscaled, never below 1 px.
     */
    fun downscaledSize(
        width: Int,
        height: Int,
        maxPx: Int = MAX_DIMENSION_PX
    ): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 1 to 1
        val longest = maxOf(width, height)
        if (longest <= maxPx) return width to height
        val scale = maxPx.toDouble() / longest
        return maxOf(1, (width * scale).toInt()) to
            maxOf(1, (height * scale).toInt())
    }

    /**
     * Typed-input routing: "camera se ye sawal dekho", "photo
     * kheench kar solve karo" etc. open the lens sheet instead of
     * being sent as chat text. Deliberately narrow (camera/photo
     * word + an action word) so normal study chat is untouched.
     */
    fun isCameraRequest(text: String): Boolean {
        val t = text.lowercase()
        val mentionsCamera = listOf(
            "camera", "photo", "tasveer", "tasvir"
        ).any { it in t }
        if (!mentionsCamera) return false
        return listOf(
            "dekho", "dikha", "kheench", "kheecho", "khicho",
            "scan", "solve", "padho", "open", "kholo", "chalao",
            "lens", "see_camera_frame"
        ).any { it in t }
    }
}

/**
 * Idle timer for the camera sheet: bind/activity stamps
 * [touch]; once [timeoutMs] passes with no activity the sheet
 * must unbindAll() so the sensor never overheats or drains
 * battery. Pure and deterministic for tests.
 */
class CameraIdleTimer(
    private val timeoutMs: Long = CameraLogic.IDLE_TIMEOUT_MS
) {
    @Volatile
    private var lastActivityMs: Long = -1L

    fun start(nowMs: Long) {
        lastActivityMs = nowMs
    }

    fun touch(nowMs: Long) {
        lastActivityMs = nowMs
    }

    fun shouldUnbind(nowMs: Long): Boolean {
        val last = lastActivityMs
        return last >= 0L && nowMs - last >= timeoutMs
    }

    fun remainingMs(nowMs: Long): Long {
        val last = lastActivityMs
        if (last < 0L) return timeoutMs
        return maxOf(0L, timeoutMs - (nowMs - last))
    }
}
