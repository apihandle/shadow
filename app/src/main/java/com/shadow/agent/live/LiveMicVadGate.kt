package com.shadow.agent.live

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Client-side voice-activity / energy gate for the Gemini
 * Live mic stream (v1.5.27, "apne aap bolna" fix).
 *
 * Before this gate every 100 ms mic frame was streamed to
 * the Live WebSocket, so fan/room noise and Nova's own
 * speaker echo reached the server VAD and Nova started
 * speaking by herself. Now a frame is sent only when it is
 * very likely the user:
 *
 * - The ambient noise floor is the rolling median RMS over
 *   recent silent frames ([NOISE_FLOOR_WINDOW_FRAMES]).
 * - The gate opens only after [REQUIRED_CONSECUTIVE_FRAMES]
 *   consecutive frames above
 *   `max(MIN_SPEECH_RMS, noiseFloor * NOISE_FLOOR_FACTOR)`.
 *   Candidate speech frames are never learned as floor.
 * - On open, the [PRE_ROLL_MS] ring buffer (the frames just
 *   before the trigger run) plus the trigger frames are
 *   emitted first, so the first syllable is not clipped.
 * - While open, frames pass with a lower close threshold
 *   (hysteresis for soft trailing syllables) and a
 *   [HANGOVER_FRAMES] hangover of trailing silence is sent
 *   so the server VAD can endpoint the turn; after that,
 *   silence is dropped, not streamed.
 * - Hard mute: while Nova is playing Live/TTS audio and
 *   for [PLAYBACK_ECHO_TAIL_MS] after playback ends, every
 *   mic frame is dropped, the pre-roll ring and candidate
 *   run are cleared, and nothing is learned as noise
 *   floor — speaker echo can never feed back into the
 *   session or poison the floor. (Trade-off, per spec:
 *   no voice barge-in during playback.)
 * - A constant-level bed (fan/TV hum: RMS within
 *   [STEADY_TOLERANCE] frame-to-frame for [STEADY_FRAMES],
 *   mirroring the wake EnergyGate) is force-closed and
 *   learned as the noise floor even when its level is
 *   above [MIN_SPEECH_RMS], so a loud fan can neither open
 *   the gate for good nor hold it open after speech ends.
 *   Varying speech resets the steady run and is exempt.
 *
 * Pure Kotlin, no Android dependencies; [process] is
 * synchronized because the capture thread feeds frames
 * while lifecycle threads may [reset] the gate.
 */
class LiveMicVadGate {

    /**
     * One frame's verdict. [framesToSend] is empty when the
     * frame is dropped (silence, ambient noise, candidate
     * run not yet confirmed, or playback hard-mute); on
     * gate open it carries pre-roll + trigger frames in
     * capture order, otherwise the single passing frame.
     */
    data class Result(
        val framesToSend: List<ByteArray>,
        val gateOpen: Boolean,
        val muted: Boolean,
        val rms: Float,
        val noiseFloor: Float,
        val threshold: Float
    )

    /** Recent silent-frame RMS values for the median floor. */
    private val silentWindow = ArrayDeque<Float>()

    /** Last closed-state frames, oldest first. */
    private val preRoll = ArrayDeque<ByteArray>()

    private var open = false
    private var candidateRun = 0
    private var hangoverRun = 0
    private var steadyRun = 0
    private var prevRms = -1f

    val isOpen: Boolean
        @Synchronized get() = open

    /** Rolling median RMS of silent frames (or the seed). */
    @Synchronized
    fun noiseFloor(): Float {
        if (silentWindow.isEmpty()) return INITIAL_NOISE_FLOOR
        val sorted = silentWindow.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2f
        }
    }

    /** Opening threshold: `max(MIN, floor * 2.8)`. */
    @Synchronized
    fun threshold(): Float = max(
        MIN_SPEECH_RMS, noiseFloor() * NOISE_FLOOR_FACTOR
    )

    /**
     * Clears run/ring/open state for a new mic session.
     * The learned room floor is kept: the room does not
     * change between mic taps, and re-learning it from
     * scratch would reopen the fan-noise hole at every
     * session start.
     */
    @Synchronized
    fun reset() {
        open = false
        candidateRun = 0
        hangoverRun = 0
        steadyRun = 0
        prevRms = -1f
        preRoll.clear()
    }

    /**
     * Feeds one captured PCM16 frame.
     *
     * @param playbackEndsAtMs scheduled end of Nova's own
     * playback (Live audio or offline TTS), 0 if none.
     * The frame is hard-muted while
     * `nowMs < playbackEndsAtMs + PLAYBACK_ECHO_TAIL_MS`.
     */
    @Synchronized
    fun process(
        frame: ByteArray,
        nowMs: Long,
        playbackEndsAtMs: Long = 0L
    ): Result {
        val rms = pcmRms(frame)
        val floor = noiseFloor()
        val threshold = max(
            MIN_SPEECH_RMS, floor * NOISE_FLOOR_FACTOR
        )

        // Hard mute: entire playback + echo tail. Echo
        // frames never enter the pre-roll ring, never count
        // toward a candidate run and never teach the floor.
        if (playbackEndsAtMs > 0L &&
            nowMs < playbackEndsAtMs + PLAYBACK_ECHO_TAIL_MS
        ) {
            open = false
            candidateRun = 0
            hangoverRun = 0
            steadyRun = 0
            prevRms = -1f
            preRoll.clear()
            return Result(
                emptyList(), gateOpen = false, muted = true,
                rms, floor, threshold
            )
        }

        // Constant-level bed tracking (fan/TV hum).
        steadyRun = if (prevRms > 0f && rms > 0f &&
            abs(rms - prevRms) <=
            STEADY_TOLERANCE * max(rms, prevRms)
        ) {
            steadyRun + 1
        } else {
            0
        }
        prevRms = rms
        if (steadyRun >= STEADY_FRAMES) {
            // Force closed and learn the bed as ambient,
            // even above MIN_SPEECH_RMS: a loud fan must
            // not open the gate or hold it open. The frame
            // still joins the pre-roll ring so a speech
            // onset right after it keeps its lead-in.
            open = false
            candidateRun = 0
            hangoverRun = 0
            learnSilent(rms)
            pushPreRoll(frame)
            return Result(
                emptyList(), gateOpen = false, muted = false,
                rms, noiseFloor(), threshold()
            )
        }

        if (open) {
            val closeThreshold = max(
                MIN_SPEECH_RMS * CLOSE_MIN_FACTOR,
                floor * CLOSE_FLOOR_FACTOR
            )
            if (rms > closeThreshold) {
                hangoverRun = 0
                return Result(
                    listOf(frame), gateOpen = true,
                    muted = false, rms, floor, threshold
                )
            }
            hangoverRun++
            if (hangoverRun <= HANGOVER_FRAMES) {
                // Trailing silence: sent so the server VAD
                // endpoints the turn instead of hanging.
                return Result(
                    listOf(frame), gateOpen = true,
                    muted = false, rms, floor, threshold
                )
            }
            // Utterance over: close and drop from here on.
            open = false
            candidateRun = 0
            hangoverRun = 0
            pushPreRoll(frame)
            return Result(
                emptyList(), gateOpen = false, muted = false,
                rms, floor, threshold
            )
        }

        // Closed: buffer for pre-roll, then judge the frame.
        pushPreRoll(frame)
        if (rms > threshold) {
            candidateRun++
            if (candidateRun >= REQUIRED_CONSECUTIVE_FRAMES) {
                open = true
                candidateRun = 0
                hangoverRun = 0
                val emit = preRoll.toList()
                preRoll.clear()
                return Result(
                    emit, gateOpen = true, muted = false,
                    rms, floor, threshold
                )
            }
            return Result(
                emptyList(), gateOpen = false, muted = false,
                rms, floor, threshold
            )
        }
        // Silent/ambient frame: dropped, learned as floor.
        candidateRun = 0
        learnSilent(rms)
        return Result(
            emptyList(), gateOpen = false, muted = false,
            rms, noiseFloor(), threshold()
        )
    }

    private fun pushPreRoll(frame: ByteArray) {
        // Copy: the capture buffer may be reused upstream.
        preRoll.addLast(frame.copyOf())
        while (preRoll.size >
            PRE_ROLL_FRAMES + REQUIRED_CONSECUTIVE_FRAMES
        ) {
            preRoll.removeFirst()
        }
    }

    private fun learnSilent(rms: Float) {
        silentWindow.addLast(rms)
        while (silentWindow.size > NOISE_FLOOR_WINDOW_FRAMES) {
            silentWindow.removeFirst()
        }
    }

    companion object {
        /**
         * Absolute speech floor (normalized RMS). Matches
         * the wake gate's compiled floor: normal and soft
         * Live speech clears it, quiet room tone does not.
         * A louder constant bed above it is handled by the
         * steady-bed force-close + median floor, not by
         * raising this and deafening soft speech.
         */
        const val MIN_SPEECH_RMS = 0.0035f

        /** Opening threshold = max(MIN, floor x this). */
        const val NOISE_FLOOR_FACTOR = 2.8f

        /** Consecutive above-threshold frames to open. */
        const val REQUIRED_CONSECUTIVE_FRAMES = 3

        /** Mic frame duration (3200 bytes at 16 kHz PCM16). */
        const val FRAME_MS = 100L

        /** Lead-in kept before the trigger run. */
        const val PRE_ROLL_MS = 300L
        /** PRE_ROLL_MS / FRAME_MS. */
        const val PRE_ROLL_FRAMES = 3

        /** Hard-mute tail after Nova's playback ends. */
        const val PLAYBACK_ECHO_TAIL_MS = 900L

        /** Silent frames in the rolling median (3 s). */
        const val NOISE_FLOOR_WINDOW_FRAMES = 30

        /** Floor seed before any silent frame is learned. */
        const val INITIAL_NOISE_FLOOR = 0.0006f

        /**
         * Trailing below-threshold frames still sent while
         * open (700 ms) for server endpointing and natural
         * intra-sentence pauses.
         */
        const val HANGOVER_FRAMES = 7

        /** Close threshold hysteresis vs the open threshold. */
        const val CLOSE_MIN_FACTOR = 0.6f
        const val CLOSE_FLOOR_FACTOR = 1.6f

        /** RMS within 12% of the previous frame = steady. */
        const val STEADY_TOLERANCE = 0.12f

        /** 10 steady transitions (~1 s) = constant bed. */
        const val STEADY_FRAMES = 10

        /** Normalized RMS of 16-bit little-endian PCM. */
        fun pcmRms(frame: ByteArray): Float {
            val samples = frame.size / 2
            if (samples <= 0) return 0f
            var sum = 0.0
            var i = 0
            while (i + 1 < frame.size) {
                val raw = (frame[i].toInt() and 0xFF) or
                    (frame[i + 1].toInt() shl 8)
                val signed =
                    if (raw > 32767) raw - 65536 else raw
                val normalized = signed / 32768.0
                sum += normalized * normalized
                i += 2
            }
            val rms = sqrt(sum / samples).toFloat()
            return if (rms.isFinite()) rms else 0f
        }
    }
}
