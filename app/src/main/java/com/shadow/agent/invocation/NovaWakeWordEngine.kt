package com.shadow.agent.invocation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.audiofx.AcousticEchoCanceler
import androidx.core.content.ContextCompat
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import android.util.Log

/**
 * "Hey Nova" on-device wake-word engine.
 *
 * Signal flow (Wake Word v2, v1.5.21): AudioRecord 16 kHz mono
 * PCM16 from VOICE_RECOGNITION first (MIC fallback on init
 * failure or sustained zero-RMS frames; hardware
 * AcousticEchoCanceler attached to the record session when the
 * OEM offers it) -> 100 ms frames (1,600-sample
 * step) -> 3-frame energy gate with a smoothly adapting noise
 * floor (short spikes are flushed and never reach inference;
 * constant fan/TV is learned as floor and cannot hold the gate
 * open) -> 1.5 s sliding window (24,000 samples, RAM-only ring
 * buffer) -> 40-bin log-mel spectrogram (frame 640, hop 320,
 * FFT 1024, Hann window) -> DS-CNN .tflite classifier
 * (0 = background, 1 = hey_nova) -> 1 strong hit
 * >= threshold + 0.10 OR 2 consecutive hits >= threshold
 * (default 0.55), plus 3.5 s cooldown -> [onWake] with the
 * trailing <= 3 s of
 * RAM-only PCM (see [PcmRingBuffer]) so a one-breath command
 * ("Hey Nova, kal alarm lagao") spoken during detection lag is
 * handed to Gemini Live instead of being lost. Haptic + chime
 * + orb pulse fire in the service on detection.
 *
 * The log-mel constants and math mirror the training notebook
 * (~/workspace/wake-word/Hey_Nova_Training.ipynb, Cell 4:
 * tf.signal.stft + tf.signal.linear_to_mel_weight_matrix +
 * log(x + 1e-6)) and hey_nova_config.json in assets, so
 * training and on-device preprocessing match exactly.
 *
 * The trained model (user's own voice) is bundled in assets
 * ([InvocationLogic.MODEL_BUNDLED] is true). If
 * hey_nova_int8.tflite is absent from assets, [start] returns
 * [StartResult.ModelMissing] and the microphone is NEVER
 * started; detection is never faked. The engine also only
 * starts when listening mode is ON and the existing
 * [InvocationLogic] Zero-Harm guards return READY. It is not
 * auto-started anywhere; a future foreground-service wiring
 * must call [start] explicitly. Zero storage (RAM only), zero
 * API quota, clean idempotent release on stop/destroy.
 */
object WakeWordConstants {
    const val MODEL_ASSET = "hey_nova_int8.tflite"
    const val CONFIG_ASSET = "hey_nova_config.json"
    const val SAMPLE_RATE = 16000
    const val WINDOW_SAMPLES = 24000
    /** 100 ms step at 16 kHz (v2: 80-160 ms, was 250 ms). */
    const val STEP_SAMPLES = 1600
    const val MIN_STEP_SAMPLES = 1280 // 80 ms
    const val MAX_STEP_SAMPLES = 2560 // 160 ms
    const val FRAME_LENGTH = 640
    const val FRAME_STEP = 320
    const val FFT_LENGTH = 1024
    const val MEL_BINS = 40
    const val MEL_LOWER_HZ = 80.0
    const val MEL_UPPER_HZ = 7600.0
    const val LOG_EPSILON = 1e-6
    /** Default sensitivity (v1.5.22: 0.55; was 0.58 in v1.5.21). */
    const val THRESHOLD = 0.55f
    /** A single hit this far above threshold triggers at once. */
    const val STRONG_HIT_MARGIN = 0.10f
    /** Consecutive above-gate frames before any inference. */
    const val ENERGY_GATE_FRAMES = 3
    /** Below-gate frames tolerated before an open gate closes. */
    const val ENERGY_GATE_HANGOVER_FRAMES = 8
    /** 3 s of 16 kHz PCM16 kept in RAM for the wake handoff. */
    const val PCM_RING_SAMPLES = 3 * SAMPLE_RATE
    /** Non-strong hits needed in a row (strong hit: 1). */
    const val CONSECUTIVE_HITS = 2
    /** Post-trigger cooldown (v1.5.18: was 2.5 s). */
    const val COOLDOWN_MS = 3500L
    /**
     * Hard-pause tail after Nova stops speaking, so the echo /
     * reverb of her own voice cannot re-trigger the wake word.
     */
    const val ECHO_COOLDOWN_MS = 800L
    /** Absolute energy-gate floor (v1.5.21: was 0.008). The
     * Soft Voice presets lower it further; the adaptive noise
     * floor still applies on top. */
    const val RMS_GATE_THRESHOLD = 0.0035
    /** Settings slider range (v1.5.22: 0.30-0.90). */
    const val MIN_THRESHOLD = 0.30f
    const val MAX_THRESHOLD = 0.90f
    fun clampThreshold(v: Float): Float =
        v.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)

    /**
     * Phone-mic gain varies far more than the +/-6 dB the model
     * was augmented with, and log-mel has no level invariance:
     * a quiet mic shifts every mel bin down and scores collapse.
     * v1.5.21 peak/RMS AGC: normalize each analysis window
     * toward RMS ~0.25 before mel/TFLite, peak-capped at 0.98
     * and silence-floor clamped in [SoftVoiceAgc] (the live
     * path) so silence / room noise is not amplified into
     * speech. PARITY RISK: the previous target was the training
     * RMS 0.06; 0.25 is +12.4 dB above it, which shifts every
     * log-mel bin up by ~2.86. The mel math itself is unchanged
     * (training parity), but scores at the new level MUST be
     * re-verified on-device (Settings test meter / instrumented
     * positive) — if they collapse, this one constant is the
     * revert knob.
     */
    const val NORMALIZE_TARGET_RMS = 0.25
    const val NORMALIZE_MAX_GAIN = 31.62 // +30 dB
    /** Window RMS at/below this is silence: never boosted. */
    const val SILENCE_FLOOR_RMS = 0.0006
    /** Peak ceiling after AGC gain (no hard clipping). */
    const val PEAK_CEILING = 0.98

    fun normalizeWindow(
        window: FloatArray,
        rms: Double = RmsGate.rms(window)
    ): FloatArray {
        if (rms <= SILENCE_FLOOR_RMS) return window
        var peak = 0.0
        for (sample in window) {
            val a = kotlin.math.abs(sample.toDouble())
            if (a > peak) peak = a
        }
        val peakCap = if (peak > 0.0) PEAK_CEILING / peak
            else Double.MAX_VALUE
        val gain = minOf(
            NORMALIZE_TARGET_RMS / rms,
            NORMALIZE_MAX_GAIN, peakCap
        )
        if (gain == 1.0) return window
        return FloatArray(window.size) {
            (window[it] * gain).toFloat().coerceIn(-1f, 1f)
        }
    }

    /** STFT frames per window: 1 + (24000-640)/320 = 74. */
    const val MEL_FRAMES =
        1 + (WINDOW_SAMPLES - FRAME_LENGTH) / FRAME_STEP
}

/** Parsed hey_nova_config.json; defaults = [WakeWordConstants]. */
data class WakeWordConfig(
    val modelFile: String = WakeWordConstants.MODEL_ASSET,
    val sampleRate: Int = WakeWordConstants.SAMPLE_RATE,
    val windowSamples: Int = WakeWordConstants.WINDOW_SAMPLES,
    val stepSamples: Int = WakeWordConstants.STEP_SAMPLES,
    val frameLength: Int = WakeWordConstants.FRAME_LENGTH,
    val frameStep: Int = WakeWordConstants.FRAME_STEP,
    val fftLength: Int = WakeWordConstants.FFT_LENGTH,
    val melBins: Int = WakeWordConstants.MEL_BINS,
    val melLowerHz: Double = WakeWordConstants.MEL_LOWER_HZ,
    val melUpperHz: Double = WakeWordConstants.MEL_UPPER_HZ,
    val logEpsilon: Double = WakeWordConstants.LOG_EPSILON,
    val threshold: Float = WakeWordConstants.THRESHOLD,
    val consecutiveHits: Int = WakeWordConstants.CONSECUTIVE_HITS,
    val cooldownMs: Long = WakeWordConstants.COOLDOWN_MS,
    val rmsGateThreshold: Double =
        WakeWordConstants.RMS_GATE_THRESHOLD
) {
    val melFrames: Int
        get() = 1 + (windowSamples - frameLength) / frameStep

    companion object {
        private const val TAG = "NovaWakeWord"
        /**
         * Minimal, dependency-free parse of the flat config JSON
         * (pure Kotlin so unit tests need no Android stubs).
         * Unknown/missing keys keep the compiled defaults.
         */
        fun parse(json: String): WakeWordConfig {
            fun num(key: String): Double? =
                Regex("\"$key\"\\s*:\\s*(-?[0-9.eE+-]+)")
                    .find(json)?.groupValues?.get(1)?.toDoubleOrNull()
            fun str(key: String): String? =
                Regex("\"$key\"\\s*:\\s*\"([^\"]+)\"")
                    .find(json)?.groupValues?.get(1)
            val d = WakeWordConfig()
            return d.copy(
                modelFile = str("model_file") ?: d.modelFile,
                sampleRate = num("sample_rate")?.toInt()
                    ?: d.sampleRate,
                windowSamples = num("window_samples")?.toInt()
                    ?: d.windowSamples,
                // v2 step is 80-160 ms; a stale config value
                // outside that range (e.g. the old 4,000) falls
                // back to the compiled 100 ms step instead of
                // silently reverting the engine.
                stepSamples = num("step_samples")?.toInt()
                    ?.takeIf {
                        it in WakeWordConstants.MIN_STEP_SAMPLES..
                            WakeWordConstants.MAX_STEP_SAMPLES
                    } ?: d.stepSamples,
                frameLength = num("frame_length")?.toInt()
                    ?: d.frameLength,
                frameStep = num("frame_step")?.toInt()
                    ?: d.frameStep,
                fftLength = num("fft_length")?.toInt()
                    ?: d.fftLength,
                melBins = num("mel_bins")?.toInt() ?: d.melBins,
                melLowerHz = num("mel_lower_hz") ?: d.melLowerHz,
                melUpperHz = num("mel_upper_hz") ?: d.melUpperHz,
                logEpsilon = num("log_epsilon") ?: d.logEpsilon,
                // v1.5.21: the bundled config is a model asset
                // (threshold 0.80 / gate 0.008) and is NOT edited
                // with the wake policy. Its threshold must not
                // silently restore the old 0.80 default, so the
                // compiled default wins here and the user's
                // slider preference is applied over it by the
                // service / test meter. Hits are fixed at the
                // 1-strong / 2-consecutive policy.
                threshold = d.threshold,
                consecutiveHits =
                    WakeWordConstants.CONSECUTIVE_HITS,
                cooldownMs = num("cooldown_seconds")
                    ?.let { (it * 1000).toLong() }
                    ?.coerceAtLeast(WakeWordConstants.COOLDOWN_MS)
                    ?: d.cooldownMs,
                // A stale higher gate floor is capped at the
                // v1.5.21 floor; a lower config value is kept.
                rmsGateThreshold = minOf(
                    num("rms_gate_threshold") ?: d.rmsGateThreshold,
                    WakeWordConstants.RMS_GATE_THRESHOLD
                )
            )
        }

        /** Load from assets; any failure keeps the defaults. */
        fun load(context: Context): WakeWordConfig =
            runCatching {
                context.assets.open(WakeWordConstants.CONFIG_ASSET)
                    .bufferedReader().use { parse(it.readText()) }
            }.getOrDefault(WakeWordConfig())
    }
}

/** RMS energy gate: inference runs only above the threshold. */
object RmsGate {
    fun rms(samples: FloatArray): Double {
        if (samples.isEmpty()) return 0.0
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s
        return sqrt(sum / samples.size)
    }

    fun isAboveGate(
        samples: FloatArray,
        threshold: Double = WakeWordConstants.RMS_GATE_THRESHOLD
    ): Boolean = rms(samples) >= threshold
}

/**
 * 3-frame energy gate with an adaptive noise floor (v2).
 *
 * Inference runs only while the gate is OPEN, and the gate
 * opens only after [requiredFrames] CONSECUTIVE frames whose
 * RMS clears max([minGateRms], noiseFloor x [floorFactor]).
 * A shorter spike (door slam, tap, cough) is flushed: the
 * count resets on the first below-gate frame and no inference
 * ever runs for it. Once open, [hangoverFrames] below-gate
 * frames are tolerated before closing, so the natural pause
 * between "Hey" and "Nova" does not close the gate mid-phrase.
 *
 * The noise floor adapts asymmetrically and smoothly (EMA, no
 * jumps): it falls quickly toward quieter frames, rises toward
 * steady room noise (fan/TV), and barely moves during varying
 * loud speech, so it tracks the room without learning the
 * user's voice as noise. Constant-level sound is the tell: a
 * frame RMS within [STEADY_TOLERANCE] of the previous frame for
 * [STEADY_FRAMES] frames in a row (1.5 s) is a fan/TV/music
 * bed, not a wake phrase, so the floor then rises toward it
 * fast enough that the gate closes and stays closed — constant
 * noise never holds the gate (and inference) open. It is
 * capped so the gate threshold can never rise above
 * [MAX_NOISE_FLOOR] x [floorFactor]. [noteBackground] lets the
 * engine speed adaptation up when inference itself says the
 * open-gate audio is background (confidence near zero).
 * Pure and unit-tested; no Android dependencies.
 */
class EnergyGate(
    val requiredFrames: Int =
        WakeWordConstants.ENERGY_GATE_FRAMES,
    minGateRms: Double =
        WakeWordConstants.RMS_GATE_THRESHOLD,
    private val hangoverFrames: Int =
        WakeWordConstants.ENERGY_GATE_HANGOVER_FRAMES,
    private val floorFactor: Double = 3.0
) {
    data class State(
        val open: Boolean,
        val framesAbove: Int,
        val requiredFrames: Int,
        val rms: Double,
        val noiseFloor: Double,
        val gateThreshold: Double
    )

    /**
     * Absolute gate floor; the Soft Voice Boost preset lowers
     * it (v1.5.19) so soft speech in a quiet room can open
     * the gate. The adaptive noise floor still applies on top.
     */
    @Volatile var minGateRms: Double = minGateRms

    var noiseFloor: Double = INITIAL_NOISE_FLOOR
        private set
    var isOpen: Boolean = false
        private set
    var framesAbove: Int = 0
        private set
    private var belowRun = 0
    /** Consecutive near-identical-RMS frames (constant noise). */
    private var steadyRun = 0
    private var prevRms = -1.0

    fun gateThreshold(): Double =
        max(minGateRms, noiseFloor * floorFactor)

    /** Feed one frame RMS; returns the gate state after it. */
    fun feed(rms: Double): State {
        // Constant-level detector: speech RMS jumps around
        // frame to frame; a fan/TV bed barely moves.
        steadyRun = if (prevRms > 0.0 && rms > 0.0 &&
            kotlin.math.abs(rms - prevRms) <=
            STEADY_TOLERANCE * max(rms, prevRms)
        ) {
            steadyRun + 1
        } else {
            0
        }
        prevRms = rms
        val threshold = gateThreshold()
        if (steadyRun >= STEADY_FRAMES && rms >= threshold) {
            // Constant-level bed (fan/TV/music) for 1.5 s+:
            // force the gate closed even when the level is
            // above the capped floor threshold, so constant
            // noise never holds inference open. A real wake
            // phrase varies frame to frame and resets the
            // steady run; speech over the bed changes the
            // level and re-opens the gate normally.
            isOpen = false
            framesAbove = 0
            belowRun = 0
            adapt(rms, threshold)
            return State(
                isOpen, framesAbove, requiredFrames,
                rms, noiseFloor, gateThreshold()
            )
        }
        if (rms >= threshold) {
            framesAbove = min(requiredFrames, framesAbove + 1)
            belowRun = 0
            if (framesAbove >= requiredFrames) isOpen = true
        } else {
            belowRun++
            if (isOpen) {
                if (belowRun > hangoverFrames) {
                    isOpen = false
                    framesAbove = 0
                    belowRun = 0
                }
            } else {
                // Spike flushed: never reached inference.
                framesAbove = 0
            }
        }
        adapt(rms, threshold)
        return State(
            isOpen, framesAbove, requiredFrames,
            rms, noiseFloor, gateThreshold()
        )
    }

    /**
     * Inference judged the open-gate audio background: let the
     * floor rise toward it faster than speech adaptation, so
     * steady room noise closes the gate instead of holding it
     * open. Only call on near-zero confidence.
     */
    fun noteBackground(rms: Double) {
        if (rms > noiseFloor) {
            // v1.5.18: 0.97/0.03 (was 0.99/0.01) — inference
            // already judged this background, so steady TV /
            // fan closes the gate in seconds, not a minute.
            // The MAX cap still protects a following quiet
            // wake phrase, and the floor decays fast in quiet.
            noiseFloor = (0.97 * noiseFloor + 0.03 * rms)
                .coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
        }
    }

    private fun adapt(rms: Double, threshold: Double) {
        noiseFloor = when {
            rms < noiseFloor -> 0.80 * noiseFloor + 0.20 * rms
            // Constant-level bed at/above the gate for 1.5 s+:
            // learn it as floor so the gate closes and constant
            // fan/TV never holds inference open.
            steadyRun >= STEADY_FRAMES && rms >= threshold ->
                0.95 * noiseFloor + 0.05 * rms
            rms < threshold -> 0.95 * noiseFloor + 0.05 * rms
            // Loud, varying frame (speech or spike): barely move.
            else -> 0.998 * noiseFloor + 0.002 * rms
        }.coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
    }

    /**
     * Close the gate without forgetting the learned room floor
     * (hard-pause: live session / Nova speaking / overlay).
     */
    fun closeGate() {
        isOpen = false
        framesAbove = 0
        belowRun = 0
        steadyRun = 0
        prevRms = -1.0
    }

    fun reset() {
        noiseFloor = INITIAL_NOISE_FLOOR
        closeGate()
    }

    companion object {
        const val INITIAL_NOISE_FLOOR = 0.002
        const val MIN_NOISE_FLOOR = 0.0003
        const val MAX_NOISE_FLOOR = 0.010
        /** RMS within 12% of previous frame counts as steady. */
        const val STEADY_TOLERANCE = 0.12
        /** 15 x 100 ms = 1.5 s of constant level = noise bed. */
        const val STEADY_FRAMES = 15
    }
}

/** One capture-step level report for Settings/Home meters. */
data class WakeLevel(
    /** Raw frame RMS before AGC (test meter). */
    val rms: Float,
    /** Window RMS after soft-voice AGC; 0 when gate closed. */
    val normalizedEnergy: Float = 0f,
    /** AGC gain applied to the window; 1 = untouched. */
    val agcGain: Float = 1f,
    /** Wake score (confidence) — same value, meter naming. */
    val score: Float = 0f,
    /** 0 while the energy gate is closed (no inference ran). */
    val confidence: Float,
    val gateOpen: Boolean,
    val gateFrames: Int,
    val gateRequiredFrames: Int,
    val noiseFloor: Float,
    val gateThreshold: Float,
    /** True only on the exact triggering frame. */
    val triggered: Boolean = false,
    /** AudioRecord source in use (6=VOICE_RECOGNITION, 1=MIC). */
    val audioSource: Int = 0
)

/**
 * Fixed-size RAM-only PCM16 ring buffer (3 s at 16 kHz).
 * Holds the most recent audio so the wake handoff can stream
 * the trailing command audio into Gemini Live. Never written
 * to disk; cleared with the engine. Pure and unit-tested.
 */
class PcmRingBuffer(
    private val capacitySamples: Int =
        WakeWordConstants.PCM_RING_SAMPLES
) {
    private val buffer = ShortArray(capacitySamples)
    private var writePos = 0
    private var totalWritten = 0L

    val size: Int
        get() = min(totalWritten, capacitySamples.toLong()).toInt()

    fun write(chunk: ShortArray, length: Int = chunk.size) {
        val n = min(length, chunk.size)
        for (i in 0 until n) {
            buffer[writePos] = chunk[i]
            writePos = (writePos + 1) % capacitySamples
            totalWritten++
        }
    }

    /** Most recent [maxSamples], oldest-to-newest. */
    fun snapshot(
        maxSamples: Int = capacitySamples
    ): ShortArray {
        val count = min(size, maxSamples)
        val out = ShortArray(count)
        if (count == 0) return out
        var start = writePos - count
        if (start < 0) start += capacitySamples
        val firstPart = min(count, capacitySamples - start)
        buffer.copyInto(out, 0, start, start + firstPart)
        if (firstPart < count) {
            buffer.copyInto(out, firstPart, 0, count - firstPart)
        }
        return out
    }

    fun clear() {
        buffer.fill(0)
        writePos = 0
        totalWritten = 0
    }
}

/** PCM16 conversion/chunking for the Gemini Live handoff. */
object WakePcm {
    /** Hard cap: 3 s of 16 kHz PCM16 mono. */
    const val MAX_BYTES = WakeWordConstants.PCM_RING_SAMPLES * 2
    /** 100 ms chunks, matching the live mic frame size. */
    const val CHUNK_BYTES = 3200

    /** Little-endian PCM16 bytes, trailing [MAX_BYTES] at most. */
    fun toLittleEndianBytes(samples: ShortArray): ByteArray {
        val capped = if (samples.size * 2 > MAX_BYTES) {
            samples.copyOfRange(
                samples.size - MAX_BYTES / 2, samples.size
            )
        } else {
            samples
        }
        val out = ByteArray(capped.size * 2)
        for (i in capped.indices) {
            val v = capped[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    fun chunks(
        bytes: ByteArray,
        chunkBytes: Int = CHUNK_BYTES
    ): List<ByteArray> {
        if (bytes.isEmpty()) return emptyList()
        val out = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            val end = min(offset + chunkBytes, bytes.size)
            out += bytes.copyOfRange(offset, end)
            offset = end
        }
        return out
    }
}

/**
 * Fixed-size RAM ring buffer holding exactly one analysis
 * window. [write] appends a step chunk; once full, [snapshot]
 * returns the window oldest-to-newest.
 */
class WakeRingBuffer(private val capacity: Int) {
    private val buffer = FloatArray(capacity)
    private var writePos = 0
    private var totalWritten = 0L

    val isFull: Boolean get() = totalWritten >= capacity

    fun write(chunk: FloatArray) {
        for (sample in chunk) {
            buffer[writePos] = sample
            writePos = (writePos + 1) % capacity
            totalWritten++
        }
    }

    fun snapshot(): FloatArray {
        val out = FloatArray(capacity)
        if (!isFull) {
            buffer.copyInto(out, 0, 0, writePos)
            return out
        }
        val tail = capacity - writePos
        buffer.copyInto(out, 0, writePos, capacity)
        buffer.copyInto(out, tail, 0, writePos)
        return out
    }

    fun reset() {
        buffer.fill(0f)
        writePos = 0
        totalWritten = 0
    }
}

/**
 * Trigger decision, pure and testable (v1.5.21): ONE strong
 * hit >= threshold + [WakeWordConstants.STRONG_HIT_MARGIN]
 * triggers immediately, otherwise TWO consecutive hits
 * >= [threshold] (default 0.55) are needed. A sub-threshold
 * score resets the run; after a trigger, hits are ignored
 * for the 3.5 s cooldown.
 */
class WakeHitTracker(
    threshold: Float = WakeWordConstants.THRESHOLD,
    requiredHits: Int = WakeWordConstants.CONSECUTIVE_HITS,
    private val cooldownMs: Long = WakeWordConstants.COOLDOWN_MS
) {
    @Volatile var threshold: Float =
        WakeWordConstants.clampThreshold(threshold)
        set(value) {
            field = WakeWordConstants.clampThreshold(value)
        }
    /** Fixed policy: 2 consecutive non-strong hits. A stale
     * config asking for 1 or 3+ hits does not change it; the
     * only single-hit path is the strong-hit margin. */
    @Suppress("UNUSED_PARAMETER")
    private val requiredHits: Int =
        WakeWordConstants.CONSECUTIVE_HITS

    /**
     * Single-hit trigger level for the current threshold.
     * Epsilon: 0.55f + 0.10f = 0.65000004f in float, which
     * would reject an exact nominal strong hit of 0.65f.
     */
    val strongThreshold: Float
        get() = minOf(
            1f,
            threshold + WakeWordConstants.STRONG_HIT_MARGIN -
                1e-6f
        )
    private var run = 0
    private var cooldownUntilMs = Long.MIN_VALUE

    /** Current consecutive-hit run (trigger badge/diagnostics). */
    val consecutiveRun: Int get() = run

    /** True on a strong hit, or on the 2nd consecutive hit. */
    fun feed(confidence: Float, nowMs: Long): Boolean {
        if (nowMs < cooldownUntilMs) {
            run = 0
            return false
        }
        if (confidence >= strongThreshold) {
            run = 0
            cooldownUntilMs = nowMs + cooldownMs
            return true
        }
        if (confidence >= threshold) {
            run++
            if (run >= requiredHits) {
                run = 0
                cooldownUntilMs = nowMs + cooldownMs
                return true
            }
        } else {
            run = 0
        }
        return false
    }

    /** Break the run (gate closed / hard-pause), keep cooldown. */
    fun resetRun() {
        run = 0
    }

    fun reset() {
        run = 0
        cooldownUntilMs = Long.MIN_VALUE
    }
}

/**
 * Hard-pause decision (v1.5.18), pure and unit-tested. The
 * wake engine must not listen — and must never trigger — while
 * a Gemini Live session is active, while Nova herself is
 * speaking (Live playback or offline TTS), during the 800 ms
 * echo tail after she stops, or while an external overlay
 * (confirmation sheet / cursor / Stop pill) is visible. The
 * service hard-stops the engine (mic released) on any reason
 * other than [Reason.NONE]; the engine also checks this per
 * frame as a race guard before inference/trigger.
 */
object WakePauseLogic {
    enum class Reason {
        NONE, LIVE_SESSION, SPEAKING, ECHO_COOLDOWN,
        OVERLAY_VISIBLE
    }

    fun reason(
        sessionActive: Boolean,
        speaking: Boolean,
        overlayVisible: Boolean,
        nowMs: Long,
        speechEndedAtMs: Long?
    ): Reason = when {
        speaking -> Reason.SPEAKING
        speechEndedAtMs != null &&
            nowMs - speechEndedAtMs in
            0 until WakeWordConstants.ECHO_COOLDOWN_MS ->
            Reason.ECHO_COOLDOWN
        sessionActive -> Reason.LIVE_SESSION
        overlayVisible -> Reason.OVERLAY_VISIBLE
        else -> Reason.NONE
    }

    fun isPaused(
        sessionActive: Boolean,
        speaking: Boolean,
        overlayVisible: Boolean,
        nowMs: Long,
        speechEndedAtMs: Long?
    ): Boolean = reason(
        sessionActive, speaking, overlayVisible,
        nowMs, speechEndedAtMs
    ) != Reason.NONE

    /** Honest Settings/Home status line for a pause reason. */
    fun statusText(reason: Reason): String = when (reason) {
        Reason.NONE -> "Listening"
        Reason.LIVE_SESSION ->
            "Live session chal raha hai — wake word pause hai"
        Reason.SPEAKING ->
            "Nova bol rahi hai — wake word pause hai"
        Reason.ECHO_COOLDOWN ->
            "Nova ki awaaz ke baad echo cooldown — wake word pause hai"
        Reason.OVERLAY_VISIBLE ->
            "Overlay dikh raha hai — wake word pause hai"
    }
}

/** Pure AEC attach decision for the wake mic session. */
object WakeAecLogic {
    fun shouldAttach(
        userEnabled: Boolean,
        echoCancelerAvailable: Boolean,
        audioSessionId: Int
    ): Boolean = userEnabled && echoCancelerAvailable &&
        audioSessionId > 0
}

/**
 * AudioRecord source policy (v1.5.21), pure and unit-tested.
 * VOICE_RECOGNITION first (OEM tuning for speech pickup at
 * 16 kHz mono PCM16), MIC as fallback when VOICE_RECOGNITION
 * fails to initialise OR delivers sustained zero-RMS frames
 * (a known OEM failure: record starts, reads return silence).
 * Literal zero only: a merely quiet room (non-zero RMS) never
 * forces a switch, so the primary source is not abandoned
 * just because nobody is speaking.
 */
object WakeAudioSourceLogic {
    /** MediaRecorder.AudioSource.VOICE_RECOGNITION. */
    const val SOURCE_VOICE_RECOGNITION = 6
    /** MediaRecorder.AudioSource.MIC. */
    const val SOURCE_MIC = 1
    /** Try order for init-failure fallback. */
    val ORDERED_SOURCES: List<Int> =
        listOf(SOURCE_VOICE_RECOGNITION, SOURCE_MIC)
    /** 10 x 100 ms of exact silence / read errors = dead source
     * (v1.5.22; was 15 zero-RMS-only frames in v1.5.21). */
    const val ZERO_RMS_FRAMES_TO_FALLBACK = 10
    /** Consecutive zero/error reads before fallback or ERROR. */
    const val BAD_READS_TO_FALLBACK = ZERO_RMS_FRAMES_TO_FALLBACK

    /** AudioRecord buffer: max(minBuffer * 2, 4096) bytes. */
    fun bufferSizeBytes(minBufferBytes: Int): Int =
        maxOf(minBufferBytes * 2, 4096)
    /** At/below this frame RMS the frame counts as zero. */
    const val ZERO_RMS_EPSILON = 1e-6

    fun sourceName(source: Int): String = when (source) {
        SOURCE_VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        SOURCE_MIC -> "MIC"
        else -> "source-$source"
    }
}

/** Stateful zero-RMS detector for the source fallback. */
class SilentSourceDetector(
    private val requiredZeroFrames: Int =
        WakeAudioSourceLogic.ZERO_RMS_FRAMES_TO_FALLBACK
) {
    private var zeroRun = 0
    val consecutiveZeroFrames: Int get() = zeroRun

    /**
     * Feed one frame RMS. True exactly once the primary
     * source has been exactly silent for [requiredZeroFrames]
     * consecutive frames and no fallback has happened yet.
     */
    fun feed(
        frameRms: Double,
        currentSource: Int,
        alreadyFellBack: Boolean
    ): Boolean {
        if (alreadyFellBack ||
            currentSource !=
                WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
        ) {
            zeroRun = 0
            return false
        }
        zeroRun = if (
            frameRms <= WakeAudioSourceLogic.ZERO_RMS_EPSILON
        ) zeroRun + 1 else 0
        return zeroRun >= requiredZeroFrames
    }

    fun reset() { zeroRun = 0 }
}


/**
 * Capture read-health (v1.5.22, bug #15), pure and unit-tested.
 * A "bad read" is AudioRecord.read returning <= 0 (error code
 * or zero) OR a full frame of exact-zero RMS. Ten bad reads in
 * a row on VOICE_RECOGNITION switch to MIC; ten more on MIC is
 * a hard ERROR — the engine must stop and say so, never keep
 * claiming Listening with a dead capture loop. Any good frame
 * resets the run, so a quiet room (non-zero mic noise) and a
 * single transient error never force a switch.
 */
class WakeReadHealthTracker(
    private val requiredBadReads: Int =
        WakeAudioSourceLogic.BAD_READS_TO_FALLBACK
) {
    enum class Action { CONTINUE, FALLBACK_TO_MIC, ERROR }

    private var badRun = 0
    val consecutiveBadReads: Int get() = badRun

    /** Feed one read outcome; [frameRms] only for read > 0. */
    fun feed(
        read: Int,
        frameRms: Double,
        currentSource: Int,
        alreadyFellBack: Boolean
    ): Action {
        val bad = read <= 0 ||
            frameRms <= WakeAudioSourceLogic.ZERO_RMS_EPSILON
        if (!bad) {
            badRun = 0
            return Action.CONTINUE
        }
        badRun++
        if (badRun < requiredBadReads) return Action.CONTINUE
        badRun = 0
        return if (!alreadyFellBack &&
            currentSource ==
                WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
        ) {
            Action.FALLBACK_TO_MIC
        } else {
            Action.ERROR
        }
    }

    fun reset() { badRun = 0 }
}

/**
 * Auto-start decision (v1.5.22), pure and unit-tested. Wake
 * listening re-arms from MainActivity.onResume / app open —
 * NOT from any Home card (the v1.5.21 Home cleanup removed
 * the Voice card; this path must not depend on it). Legal
 * microphone-FGS start needs the app foreground, the user
 * opted in, and RECORD_AUDIO granted; a notification-Stop
 * opt-out latch blocks re-arm until the user opts in again.
 */
object WakeAutoStartLogic {
    enum class Decision {
        START, OPTED_OUT, NO_MIC_PERMISSION, STOP_LATCHED
    }

    fun decide(
        wakeWordEnabled: Boolean,
        recordAudioGranted: Boolean,
        stopOptOutLatched: Boolean = false
    ): Decision = when {
        stopOptOutLatched -> Decision.STOP_LATCHED
        !wakeWordEnabled -> Decision.OPTED_OUT
        !recordAudioGranted -> Decision.NO_MIC_PERMISSION
        else -> Decision.START
    }

    fun shouldStart(
        wakeWordEnabled: Boolean,
        recordAudioGranted: Boolean,
        stopOptOutLatched: Boolean = false
    ): Boolean = decide(
        wakeWordEnabled, recordAudioGranted, stopOptOutLatched
    ) == Decision.START
}

/**
 * Stuck pause-flag recovery (v1.5.22), pure and unit-tested.
 * The service mirrors Live session / speaking / overlay into
 * pause flags; a Live error, a restart, or sleep must never
 * leave one stuck true and pause wake forever (the v1.5.21
 * no-green-mic regression class). Reconcile raw flags against
 * the authoritative session state on every refresh:
 * ERROR/DISCONNECTED clears session + Live-speaking (echo
 * cooldown still applies from [speechEndedAtMs]); a CONNECTING
 * session older than [CONNECTING_STALE_MS] is stale, not a
 * reason to stay paused; an overlay flag with no token held
 * is a leak and clears.
 */
object WakePauseRecoveryLogic {
    const val CONNECTING_STALE_MS = 30_000L

    data class Flags(
        val sessionActive: Boolean,
        val liveSpeaking: Boolean,
        val overlayVisible: Boolean
    )

    fun reconcile(
        sessionStateName: String,
        connectingSinceMs: Long?,
        liveSpeaking: Boolean,
        overlayVisible: Boolean,
        overlayTokenHeld: Boolean,
        nowMs: Long
    ): Flags {
        val sessionActive = when (sessionStateName) {
            "CONNECTED" -> true
            "CONNECTING" -> connectingSinceMs == null ||
                nowMs - connectingSinceMs < CONNECTING_STALE_MS
            else -> false // ERROR / DISCONNECTED / unknown
        }
        return Flags(
            sessionActive = sessionActive,
            // Playback speaking cannot outlive its session.
            liveSpeaking = liveSpeaking && sessionActive,
            overlayVisible = overlayVisible && overlayTokenHeld
        )
    }
}

/** Wake diagnostics states (v1.5.22): live, zero mock. */
enum class WakeServiceState { RUNNING, STOPPED }
enum class WakeEngineState { LISTENING, PAUSED, ERROR, STOPPED }
enum class WakeModelState { LOADED, LOAD_ERROR, NOT_LOADED }

/**
 * Wake dispatch decision (v1.5.21), pure and unit-tested.
 * MainActivity foreground (screen on, unlocked): start the
 * Live session in Home, NO external overlay. Background /
 * other app: compact Mini Orb overlay. Screen off or locked:
 * compact overlay plus a brief ACQUIRE_CAUSES_WAKEUP lock
 * (service side, 2 s on match only) so the sheet can show.
 */
object WakeDispatchLogic {
    enum class Route { HOME_LIVE, COMPACT_OVERLAY }

    data class Decision(
        val route: Route,
        val showExternalOverlay: Boolean,
        val startLiveInHome: Boolean,
        /** Screen off/locked: wake the display on match. */
        val acquireWakeLock: Boolean
    )

    fun decide(
        mainActivityForeground: Boolean,
        screenOn: Boolean,
        deviceLocked: Boolean
    ): Decision =
        if (mainActivityForeground && screenOn && !deviceLocked) {
            Decision(
                route = Route.HOME_LIVE,
                showExternalOverlay = false,
                startLiveInHome = true,
                acquireWakeLock = false
            )
        } else {
            Decision(
                route = Route.COMPACT_OVERLAY,
                showExternalOverlay = true,
                startLiveInHome = false,
                acquireWakeLock = !screenOn || deviceLocked
            )
        }
}

/**
 * Process-wide "wake heard while Nova is foreground" signal:
 * MainActivity collects it and routes to Home (the service
 * starts the Live session itself). No replay: a stale wake
 * must never yank the user Home on a later recomposition.
 */
object WakeDispatch {
    private val _homeLiveRequests =
        kotlinx.coroutines.flow.MutableSharedFlow<Long>(
            replay = 0, extraBufferCapacity = 1
        )
    val homeLiveRequests:
        kotlinx.coroutines.flow.SharedFlow<Long> =
        _homeLiveRequests
    fun requestHomeLive(nowMs: Long = System.currentTimeMillis()) {
        _homeLiveRequests.tryEmit(nowMs)
    }
}

/**
 * 40-bin log-mel extractor matching the notebook's TensorFlow
 * pipeline: periodic Hann window, STFT (frame 640, hop 320,
 * FFT 1024, no end padding), power spectrogram, HTK-mel
 * triangular filterbank (80-7600 Hz, no area normalization,
 * as tf.signal.linear_to_mel_weight_matrix), log(x + 1e-6).
 * Output is row-major [frames][melBins] (74 x 40).
 */
class LogMelExtractor(
    private val config: WakeWordConfig = WakeWordConfig()
) {
    private val hann = FloatArray(config.frameLength) { n ->
        (0.5 - 0.5 * cos(2.0 * PI * n / config.frameLength))
            .toFloat()
    }
    private val melWeights: Array<FloatArray> = buildMelWeights()

    fun extract(window: FloatArray): FloatArray {
        val frames = config.melFrames
        val out = FloatArray(frames * config.melBins)
        val re = DoubleArray(config.fftLength)
        val im = DoubleArray(config.fftLength)
        val power = DoubleArray(config.fftLength / 2 + 1)
        for (f in 0 until frames) {
            re.fill(0.0); im.fill(0.0)
            val start = f * config.frameStep
            for (n in 0 until config.frameLength) {
                val idx = start + n
                val sample =
                    if (idx < window.size) window[idx] else 0f
                re[n] = (sample * hann[n]).toDouble()
            }
            fft(re, im)
            for (k in power.indices) {
                power[k] = re[k] * re[k] + im[k] * im[k]
            }
            for (m in 0 until config.melBins) {
                val weights = melWeights[m]
                var sum = 0.0
                for (k in power.indices) {
                    if (weights[k] != 0f) sum += power[k] * weights[k]
                }
                out[f * config.melBins + m] =
                    ln(sum + config.logEpsilon).toFloat()
            }
        }
        return out
    }

    private fun buildMelWeights(): Array<FloatArray> {
        val numBins = config.fftLength / 2 + 1
        fun hzToMel(hz: Double) = 1127.0 * ln(1.0 + hz / 700.0)
        fun melToHz(mel: Double) = 700.0 * (exp(mel / 1127.0) - 1.0)
        val melMin = hzToMel(config.melLowerHz)
        val melMax = hzToMel(config.melUpperHz)
        // melBins + 2 edge points, as in TF's implementation.
        val edges = DoubleArray(config.melBins + 2) { i ->
            melToHz(
                melMin + (melMax - melMin) * i /
                    (config.melBins + 1)
            )
        }
        val binHz = DoubleArray(numBins) { k ->
            config.sampleRate.toDouble() * k / config.fftLength
        }
        return Array(config.melBins) { m ->
            val lower = edges[m]
            val center = edges[m + 1]
            val upper = edges[m + 2]
            FloatArray(numBins) { k ->
                val hz = binHz[k]
                val rising = (hz - lower) / (center - lower)
                val falling = (upper - hz) / (upper - center)
                max(0.0, min(rising, falling)).toFloat()
            }
        }
    }

    /** Iterative radix-2 FFT (fftLength must be a power of 2). */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wr = cos(ang)
            val wi = kotlin.math.sin(ang)
            var i = 0
            while (i < n) {
                var cwr = 1.0
                var cwi = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cwr -
                        im[i + k + len / 2] * cwi
                    val vi = re[i + k + len / 2] * cwi +
                        im[i + k + len / 2] * cwr
                    re[i + k] = ur + vr
                    im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr
                    im[i + k + len / 2] = ui - vi
                    val nextWr = cwr * wr - cwi * wi
                    cwi = cwr * wi + cwi * wr
                    cwr = nextWr
                }
                i += len
            }
            len = len shl 1
        }
    }
}

/** Live, honest wake-word status for Home/Settings (v1.5.14). */
object WakeWordRuntime {
    data class Status(
        val running: Boolean = false,
        val reason: String = "Wake word band hai (Settings se ON karo)",
        val rms: Float = 0f,
        val confidence: Float = 0f,
        val threshold: Float = WakeWordConstants.THRESHOLD,
        val testMode: Boolean = false,
        val inferenceErrors: Int = 0,
        val lastInferenceError: String? = null,
        /** Energy-gate state for the Settings meter (v2). */
        val gateOpen: Boolean = false,
        val gateFrames: Int = 0,
        val gateRequiredFrames: Int =
            WakeWordConstants.ENERGY_GATE_FRAMES,
        val noiseFloor: Float = 0f,
        val gateThreshold: Float = 0f,
        /** Highest confidence since listening (re)started. */
        val peakConfidence: Float = 0f,
        /** Normalized window energy after AGC (v1.5.19 meter). */
        val normalizedEnergy: Float = 0f,
        /** Soft Voice Boost preset in effect (v1.5.19). */
        val softVoiceBoost: SoftVoiceBoost = SoftVoiceBoost.DEFAULT,
        /** AudioRecord source in use (v1.5.21 meter/status). */
        val audioSource: Int = 0,
        /** System.currentTimeMillis of last wake (orb pulse). */
        val wakePulseAtMs: Long = 0L,
        // ---- Diagnostics (v1.5.22, Settings -> Wake Word &
        // Audio): every field is written from the real
        // service/engine state, never mocked. ----
        val serviceState: WakeServiceState =
            WakeServiceState.STOPPED,
        /** True only while AudioRecord is actually recording. */
        val micCaptureActive: Boolean = false,
        val engineState: WakeEngineState =
            WakeEngineState.STOPPED,
        /** Exact pause reason when engineState == PAUSED. */
        val pauseReason: String? = null,
        val modelState: WakeModelState =
            WakeModelState.NOT_LOADED,
        /** Exact last error (model/mic/read), never swallowed. */
        val lastError: String? = null
    ) {
        /** Live RMS for diagnostics (same value as [rms]). */
        val liveRms: Float get() = rms
        /** Live wake score for diagnostics (= [confidence]). */
        val liveScore: Float get() = confidence
        /** "ACTIVE(VOICE_RECOGNITION)" / "INACTIVE". */
        val micCaptureText: String
            get() = if (micCaptureActive) {
                "ACTIVE(" +
                    WakeAudioSourceLogic.sourceName(audioSource) +
                    ")"
            } else {
                "INACTIVE"
            }
        /** "LISTENING" / "PAUSED(reason)" / "ERROR" / "STOPPED". */
        val engineStateText: String
            get() = when (engineState) {
                WakeEngineState.PAUSED ->
                    "PAUSED(" + (pauseReason ?: reason) + ")"
                else -> engineState.name
            }
    }
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()
    fun publish(status: Status) { _status.value = status }
    fun update(transform: (Status) -> Status) {
        _status.value = transform(_status.value)
    }
    // ---- Diagnostic state transitions (v1.5.22), pure ----
    fun listening(
        current: Status, source: Int, threshold: Float
    ): Status = current.copy(
        running = true, reason = "Listening",
        serviceState = WakeServiceState.RUNNING,
        micCaptureActive = true, audioSource = source,
        engineState = WakeEngineState.LISTENING,
        pauseReason = null,
        modelState = WakeModelState.LOADED,
        threshold = threshold
    )

    fun paused(
        current: Status, pauseReason: String,
        threshold: Float
    ): Status = current.copy(
        running = false, rms = 0f, confidence = 0f,
        gateOpen = false, gateFrames = 0,
        reason = pauseReason,
        serviceState = WakeServiceState.RUNNING,
        micCaptureActive = false,
        engineState = WakeEngineState.PAUSED,
        pauseReason = pauseReason, threshold = threshold
    )

    fun error(
        current: Status, error: String,
        threshold: Float = current.threshold,
        modelError: Boolean = false
    ): Status = current.copy(
        running = false, rms = 0f, confidence = 0f,
        gateOpen = false, gateFrames = 0,
        reason = error, micCaptureActive = false,
        engineState = WakeEngineState.ERROR,
        pauseReason = null, lastError = error,
        modelState = if (modelError) {
            WakeModelState.LOAD_ERROR
        } else {
            current.modelState
        },
        threshold = threshold
    )

    fun stopped(
        current: Status, reason: String,
        threshold: Float = current.threshold
    ): Status = current.copy(
        running = false, rms = 0f, confidence = 0f,
        gateOpen = false, gateFrames = 0,
        reason = reason,
        serviceState = WakeServiceState.STOPPED,
        micCaptureActive = false,
        engineState = WakeEngineState.STOPPED,
        pauseReason = null, threshold = threshold
    )

    fun reasonFor(
        result: NovaWakeWordEngine.StartResult,
        decision: InvocationLogic.WakeDecision? = null,
        detail: String? = null
    ): String = when (result) {
        NovaWakeWordEngine.StartResult.STARTED,
        NovaWakeWordEngine.StartResult.ALREADY_RUNNING ->
            "Listening"
        NovaWakeWordEngine.StartResult.MODEL_MISSING ->
            "Model missing: hey_nova_int8.tflite assets me nahi mila"
        NovaWakeWordEngine.StartResult.MODEL_INVALID ->
            "Model load fail: " + (detail ?: "TFLite interpreter error")
        NovaWakeWordEngine.StartResult.NO_PERMISSION ->
            "Mic permission nahi hai — Settings me wake word dobara ON karke permission do"
        NovaWakeWordEngine.StartResult.MIC_FAILED ->
            "AudioRecord init failed / mic busy: " +
                (detail ?: "dusra app mic use kar raha hoga")
        NovaWakeWordEngine.StartResult.NOT_READY -> when (decision) {
            InvocationLogic.WakeDecision.LOW_BATTERY ->
                "Battery 15% ya usse kam hai, wake word pause hai"
            InvocationLogic.WakeDecision.BATTERY_SAVER ->
                "Battery Saver on hai, wake word pause hai"
            InvocationLogic.WakeDecision.IN_CALL ->
                "Call ke dauran wake word pause hai"
            InvocationLogic.WakeDecision.SCREEN_OFF_NOT_CHARGING ->
                "Screen off hai aur charging nahi — wake word pause hai"
            InvocationLogic.WakeDecision.DISABLED_BY_USER ->
                "Wake word band hai (Settings se ON karo)"
            InvocationLogic.WakeDecision.MODEL_NOT_BUNDLED ->
                "Model missing"
            else -> "Wake word ready nahi hai"
        }
    }
}

class NovaWakeWordEngine(
    private val context: Context,
    private val config: WakeWordConfig = WakeWordConfig.load(context),
    private val onLevel: ((WakeLevel) -> Unit)? = null,
    /**
     * Race guard (v1.5.18): consulted every frame before
     * inference. The service hard-stops this engine when
     * [WakePauseLogic] says pause; this check covers the
     * window before that stop lands, so Nova's own voice /
     * a live session / an overlay can never trigger a wake.
     * Null in the Settings test meter (badge only, no action).
     */
    private val externalPauseCheck:
        (() -> WakePauseLogic.Reason)? = null,
    /**
     * Fired once on detection, after the mic is released,
     * with the trailing <= 3 s of RAM-only PCM16 (wake phrase
     * plus any one-breath command already spoken). The owner
     * streams it into Gemini Live; see NovaWakeWordService.
     */
    private val onWake: (ShortArray) -> Unit
) {
    @Volatile var lastDecision: InvocationLogic.WakeDecision? = null
        private set
    @Volatile var lastFailureDetail: String? = null
        private set
    @Volatile var inferenceErrorCount: Int = 0
        private set
    @Volatile var lastInferenceError: String? = null
        private set
    var threshold: Float
        get() = hitTracker.threshold
        set(value) {
            hitTracker.threshold =
                WakeWordConstants.clampThreshold(value)
        }
    /**
     * Hardware AEC on the wake mic session (v1.5.18), gated by
     * the user's existing audio-preprocessing preference and
     * OEM availability. Applied on the next [start].
     */
    @Volatile var echoCancelerEnabled: Boolean = true
    /**
     * Soft Voice Boost preset (v1.5.19): lowers the energy
     * gate floor and raises the pre-extractor AGC cap for
     * soft/far speech; gain stays noise-floor clamped.
     * Applied to the live gate and the next window.
     */
    @Volatile var softVoiceBoost: SoftVoiceBoost =
        SoftVoiceBoost.DEFAULT
    /** True while an AEC handle is actually attached. */
    @Volatile var echoCancelerAttached: Boolean = false
        private set
    enum class StartResult {
        STARTED,
        ALREADY_RUNNING,
        MODEL_MISSING,
        MODEL_INVALID,
        NOT_READY,
        NO_PERMISSION,
        MIC_FAILED
    }

    @Volatile
    var isRunning: Boolean = false
        private set

    private var interpreter: Interpreter? = null
    private var audioRecord: AudioRecord? = null
    /** Source of the live AudioRecord (v1.5.21 fallback). */
    @Volatile var currentAudioSource: Int =
        WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
        private set
    private var echoCanceler: AcousticEchoCanceler? = null
    private var worker: Thread? = null
    /**
     * Run generation (v1.5.22, bug #6): every start/stop bumps
     * it. A capture worker only loops while its generation is
     * current, so a restart can never revive the old worker
     * (duplicate capture) and the interpreter is closed only
     * after the worker that uses it has actually exited
     * (no use-after-close from a 500 ms join timeout).
     */
    @Volatile private var runGeneration = 0L
    private val lifecycleLock = Any()
    private val extractor = LogMelExtractor(config)
    private val hitTracker = WakeHitTracker(
        config.threshold, config.consecutiveHits, config.cooldownMs
    )

    /**
     * Start listening. Refuses (without touching the mic) when
     * the model asset is absent, listening mode is off, the
     * [InvocationLogic] guards are not READY, or RECORD_AUDIO
     * is not granted. [environment] carries battery/call/screen
     * state; its modelBundled flag is overridden by the real
     * asset-presence check.
     */
    fun start(
        listeningModeOn: Boolean,
        environment: InvocationLogic.WakeEnvironment
    ): StartResult {
        // Bug #6: a previous worker must be fully dead before
        // a new one starts — join it (outside the lock; its
        // generation is already stale so it cannot revive).
        val previous = synchronized(lifecycleLock) {
            if (isRunning) return StartResult.ALREADY_RUNNING
            worker
        }
        if (previous != null &&
            previous !== Thread.currentThread()
        ) {
            runCatching { previous.join() }
        }
        synchronized(lifecycleLock) {
            if (isRunning) return StartResult.ALREADY_RUNNING
            if (!isModelAssetPresent(context, config.modelFile)) {
                lastFailureDetail =
                    "model asset missing: ${config.modelFile}"
                publishDiagnosticError(
                    WakeWordRuntime.reasonFor(
                        StartResult.MODEL_MISSING
                    ),
                    modelError = true
                )
                return StartResult.MODEL_MISSING
            }
            val decision = InvocationLogic.wakeDecision(
                environment.copy(
                    userOptIn = listeningModeOn &&
                        environment.userOptIn,
                    modelBundled = true
                )
            )
            lastDecision = decision
            if (decision != InvocationLogic.WakeDecision.READY) {
                Log.w(TAG, "start refused: $decision")
                return StartResult.NOT_READY
            }
            if (ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                lastFailureDetail = "RECORD_AUDIO not granted"
                publishDiagnosticError(
                    WakeWordRuntime.reasonFor(
                        StartResult.NO_PERMISSION
                    )
                )
                return StartResult.NO_PERMISSION
            }
            val model = loadModel() ?: run {
                // Model load error -> diagnostic state, exact
                // detail, never swallowed (v1.5.22).
                Log.e(TAG, "model load failed: $lastFailureDetail")
                publishDiagnosticError(
                    WakeWordRuntime.reasonFor(
                        StartResult.MODEL_INVALID, null,
                        lastFailureDetail
                    ),
                    modelError = true
                )
                return StartResult.MODEL_INVALID
            }
            // VOICE_RECOGNITION first; init failure OR
            // recordingState != RECORDING releases it and
            // falls back to MIC (v1.5.22).
            val record = createAndStartRecord()
            if (record == null) {
                runCatching { model.close() }
                publishDiagnosticError(
                    WakeWordRuntime.reasonFor(
                        StartResult.MIC_FAILED, null,
                        lastFailureDetail
                    )
                )
                return StartResult.MIC_FAILED
            }
            interpreter = model
            audioRecord = record
            attachEchoCanceler(record)
            hitTracker.reset()
            val generation = ++runGeneration
            isRunning = true
            worker = Thread(
                { captureLoop(record, model, generation) },
                "nova-wake-word"
            ).apply {
                isDaemon = true
                start()
            }
            WakeWordRuntime.update {
                WakeWordRuntime.listening(
                    it, currentAudioSource, threshold
                )
            }
            return StartResult.STARTED
        }
    }

    private fun publishDiagnosticError(
        error: String, modelError: Boolean = false
    ) {
        WakeWordRuntime.update {
            WakeWordRuntime.error(
                it, error, threshold, modelError
            )
        }
    }

    /**
     * Idempotent stop (v1.5.22, bug #6): bump the generation
     * first so the old worker can never revive, release the
     * record to unblock its read, then join the worker FULLY
     * before closing the interpreter it may be inferring on.
     * Called from the worker itself (wake trigger / capture
     * error), the join is skipped and captureLoop's finally
     * closes its own model/record — exactly once, by owner.
     */
    fun stop() {
        val thread: Thread?
        val model: Interpreter?
        synchronized(lifecycleLock) {
            runGeneration++
            isRunning = false
            releaseEchoCanceler()
            val record = audioRecord
            audioRecord = null
            runCatching { record?.stop() }
            runCatching { record?.release() }
            thread = worker
            worker = null
            model = interpreter
            interpreter = null
            hitTracker.reset()
        }
        if (thread != null &&
            thread !== Thread.currentThread()
        ) {
            // No timeout: closing the interpreter under a
            // live inference is the use-after-close crash.
            // Record release above unblocks read(); inference
            // is bounded, so this join terminates.
            runCatching { thread.join() }
            runCatching { model?.close() }
        }
        // Self-stop: captureLoop finally closes model/record.
    }

    /** Same as [stop]; call from the owner's teardown. */
    fun destroy() = stop()

    /**
     * Attach hardware AEC to this AudioRecord session when the
     * user left audio preprocessing on and the OEM HAL offers
     * it, so Nova's speaker output is cancelled from the wake
     * mic path. Any failure is a graceful no-op: capture
     * continues on the plain mic, availability never faked.
     */
    private fun attachEchoCanceler(record: AudioRecord) {
        releaseEchoCanceler()
        val available = runCatching {
            AcousticEchoCanceler.isAvailable()
        }.getOrDefault(false)
        if (!WakeAecLogic.shouldAttach(
                echoCancelerEnabled, available,
                record.audioSessionId
            )
        ) {
            Log.i(TAG, "wake AEC not attached " +
                "(enabled=$echoCancelerEnabled " +
                "available=$available)")
            return
        }
        echoCanceler = runCatching {
            AcousticEchoCanceler.create(record.audioSessionId)
                ?.also { it.enabled = true }
        }.onFailure {
            Log.w(TAG, "wake AEC create failed", it)
        }.getOrNull()
        echoCancelerAttached = echoCanceler != null
        Log.i(TAG, "wake AEC attached=$echoCancelerAttached")
    }

    private fun releaseEchoCanceler() {
        val fx = echoCanceler
        echoCanceler = null
        echoCancelerAttached = false
        runCatching { fx?.enabled = false }
        runCatching { fx?.release() }
    }

    private fun captureLoop(
        record: AudioRecord, model: Interpreter,
        generation: Long
    ) {
        var currentRecord = record
        // v1.5.22: zero-RMS frames AND read errors share one
        // 10-bad-read budget (fallback, then ERROR).
        val health = WakeReadHealthTracker()
        fun alive(): Boolean =
            isRunning && generation == runGeneration
        var fellBackToMic = currentAudioSource ==
            WakeAudioSourceLogic.SOURCE_MIC
        val ring = WakeRingBuffer(config.windowSamples)
        val pcmRing = PcmRingBuffer()
        val gate = EnergyGate(
            minGateRms = minOf(
                config.rmsGateThreshold,
                softVoiceBoost.gateFloorRms
            )
        )
        val step = ShortArray(config.stepSamples)
        val stepFloat = FloatArray(config.stepSamples)
        fun report(
            frameRms: Float,
            confidence: Float,
            state: EnergyGate.State,
            triggered: Boolean = false,
            normalizedEnergy: Float = 0f,
            agcGain: Float = 1f
        ) {
            onLevel?.invoke(
                WakeLevel(
                    rms = frameRms,
                    normalizedEnergy = normalizedEnergy,
                    agcGain = agcGain,
                    score = confidence,
                    confidence = confidence,
                    gateOpen = state.open,
                    gateFrames = state.framesAbove,
                    gateRequiredFrames = state.requiredFrames,
                    noiseFloor = state.noiseFloor.toFloat(),
                    gateThreshold = state.gateThreshold.toFloat(),
                    triggered = triggered,
                    audioSource = currentAudioSource
                )
            )
        }
        try {
            while (alive()) {
                var filled = 0
                var readError: Int? = null
                while (filled < step.size && alive()) {
                    val read = currentRecord.read(
                        step, filled, step.size - filled
                    )
                    if (read <= 0) {
                        // Bug #15 (v1.5.22): a read error must
                        // not silently break the loop leaving
                        // isRunning=true / "Listening". Count
                        // it: 10 in a row -> MIC fallback, or
                        // ERROR on MIC (handled below).
                        readError = read
                        lastFailureDetail =
                            "AudioRecord.read error $read"
                        Log.e(TAG, lastFailureDetail!!)
                        break
                    }
                    filled += read
                }
                if (!alive()) break
                if (readError != null || filled == 0) {
                    when (health.feed(
                        readError ?: 0, 0.0,
                        currentAudioSource, fellBackToMic
                    )) {
                        WakeReadHealthTracker.Action.CONTINUE ->
                            continue
                        WakeReadHealthTracker.Action
                            .FALLBACK_TO_MIC -> {
                            val replacement =
                                switchToMicFallback(
                                    currentRecord, generation
                                )
                            if (replacement == null) {
                                if (!alive()) break
                                throw IllegalStateException(
                                    "VOICE_RECOGNITION read " +
                                        "errors and MIC " +
                                        "fallback failed: " +
                                        (lastFailureDetail
                                            ?: "unknown")
                                )
                            }
                            currentRecord = replacement
                            fellBackToMic = true
                            health.reset()
                            hitTracker.resetRun()
                            gate.reset(); ring.reset()
                            pcmRing.clear()
                            continue
                        }
                        WakeReadHealthTracker.Action.ERROR ->
                            throw IllegalStateException(
                                "AudioRecord.read failed " +
                                    "${WakeAudioSourceLogic.BAD_READS_TO_FALLBACK}x " +
                                    "in a row on " +
                                    WakeAudioSourceLogic
                                        .sourceName(
                                            currentAudioSource
                                        ) + ": " +
                                    (lastFailureDetail
                                        ?: "unknown")
                            )
                    }
                }
                for (i in 0 until filled) {
                    stepFloat[i] = step[i] / 32768f
                }
                val frame = if (filled == step.size) stepFloat
                    else stepFloat.copyOf(filled)
                val frameRms = RmsGate.rms(frame)
                // Hard-pause race guard (v1.5.18): live session /
                // Nova speaking / echo tail / overlay visible.
                // No inference, no trigger, and the rings are
                // flushed so her own voice never lingers in the
                // analysis window or the one-breath handoff. The
                // service also hard-stops the engine (mic off);
                // this covers the frames before that lands.
                val pauseReason = externalPauseCheck?.invoke()
                    ?: WakePauseLogic.Reason.NONE
                if (pauseReason != WakePauseLogic.Reason.NONE) {
                    hitTracker.resetRun()
                    gate.closeGate()
                    ring.reset()
                    pcmRing.clear()
                    report(
                        frameRms.toFloat(), 0f,
                        EnergyGate.State(
                            open = false, framesAbove = 0,
                            requiredFrames = gate.requiredFrames,
                            rms = frameRms,
                            noiseFloor = gate.noiseFloor,
                            gateThreshold = gate.gateThreshold()
                        )
                    )
                    continue
                }
                // VOICE_RECOGNITION dead-source fallback
                // (v1.5.21): sustained exact zero RMS means the
                // OEM source is delivering silence; switch the
                // live record to MIC once and keep listening.
                val healthAction = health.feed(
                    filled, frameRms,
                    currentAudioSource, fellBackToMic
                )
                if (healthAction ==
                    WakeReadHealthTracker.Action.ERROR
                ) {
                    throw IllegalStateException(
                        "Mic capture dead: " +
                            "${WakeAudioSourceLogic.BAD_READS_TO_FALLBACK} " +
                            "zero/error reads in a row on " +
                            WakeAudioSourceLogic.sourceName(
                                currentAudioSource
                            )
                    )
                }
                if (healthAction ==
                    WakeReadHealthTracker.Action.FALLBACK_TO_MIC
                ) {
                    Log.w(TAG, "VOICE_RECOGNITION zero/error " +
                        "reads x${WakeAudioSourceLogic.BAD_READS_TO_FALLBACK}; " +
                        "falling back to MIC")
                    val replacement = switchToMicFallback(
                        currentRecord, generation
                    )
                    if (replacement == null) {
                        if (!alive()) break
                        throw IllegalStateException(
                            "VOICE_RECOGNITION silent and MIC " +
                                "fallback failed: " +
                                (lastFailureDetail ?: "unknown")
                        )
                    }
                    currentRecord = replacement
                    fellBackToMic = true
                    health.reset()
                    WakeWordRuntime.update {
                        WakeWordRuntime.listening(
                            it, currentAudioSource, threshold
                        )
                    }
                    hitTracker.resetRun()
                    gate.reset()
                    ring.reset()
                    pcmRing.clear()
                    report(
                        0f, 0f,
                        EnergyGate.State(
                            open = false, framesAbove = 0,
                            requiredFrames = gate.requiredFrames,
                            rms = 0.0,
                            noiseFloor = gate.noiseFloor,
                            gateThreshold = gate.gateThreshold()
                        )
                    )
                    continue
                }
                // RAM-only trailing audio for the wake handoff;
                // written for every frame, gate open or not, so
                // a one-breath command is never clipped.
                pcmRing.write(step, filled)
                ring.write(frame)
                // Preset may change live from Settings.
                gate.minGateRms = minOf(
                    config.rmsGateThreshold,
                    softVoiceBoost.gateFloorRms
                )
                val gateState = gate.feed(frameRms)
                if (!ring.isFull || !gateState.open) {
                    // Gate closed: zero inference. Short spikes
                    // are flushed inside the gate; a closed gate
                    // also breaks any consecutive-hit run.
                    if (!gateState.open) {
                        hitTracker.resetRun()
                    }
                    report(frameRms.toFloat(), 0f, gateState)
                    continue
                }
                val window = ring.snapshot()
                // Peak/RMS AGC pre-extractor (v1.5.21):
                // silence-floor-clamped gain toward RMS ~0.25
                // before mel/TFLite (parity risk noted on
                // WakeWordConstants.NORMALIZE_TARGET_RMS).
                val agc = SoftVoiceAgc.normalize(
                    window, gate.noiseFloor, softVoiceBoost
                )
                val confidence = runInference(model, agc.samples)
                if (confidence == null) {
                    report(
                        frameRms.toFloat(), 0f, gateState,
                        normalizedEnergy =
                            agc.normalizedRms.toFloat(),
                        agcGain = agc.gain.toFloat()
                    )
                    continue
                }
                if (confidence < BACKGROUND_CONFIDENCE) {
                    gate.noteBackground(frameRms)
                }
                val triggered = hitTracker.feed(
                    confidence, System.currentTimeMillis()
                )
                report(
                    frameRms.toFloat(), confidence, gateState,
                    triggered,
                    normalizedEnergy = agc.normalizedRms.toFloat(),
                    agcGain = agc.gain.toFloat()
                )
                if (triggered) {
                    val trailingPcm = pcmRing.snapshot()
                    pcmRing.clear()
                    // Hand the mic to Gemini Live: stop first so
                    // the two never contend for AudioRecord. The
                    // trailing PCM goes with the wake event; the
                    // service queues it into the Live session
                    // (buffered until setupComplete if needed).
                    stop()
                    onWake(trailingPcm)
                    return
                }
            }
        } catch (e: Exception) {
            // Mic/route failure (bug #15): ERROR diagnostic,
            // isRunning cleared by stop(), never a dead loop
            // still claiming Listening.
            lastFailureDetail = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "capture loop failed", e)
            if (generation == runGeneration) {
                publishDiagnosticError(
                    "Mic band ho gaya: $lastFailureDetail"
                )
            }
            stop()
        } finally {
            // Owner-close (bug #6): this worker closes ITS
            // model/record exactly here; a stop() from another
            // thread already joined us before its own close,
            // and a newer run's fields are never touched.
            runCatching { currentRecord.stop() }
            runCatching { currentRecord.release() }
            runCatching { model.close() }
            synchronized(lifecycleLock) {
                if (generation == runGeneration) {
                    // Loop exited without stop(): never leave
                    // isRunning claiming Listening.
                    if (isRunning) {
                        isRunning = false
                        publishDiagnosticError(
                            "Wake capture loop band ho gaya: " +
                                (lastFailureDetail ?: "unknown")
                        )
                    }
                    if (worker === Thread.currentThread()) {
                        worker = null
                    }
                    if (audioRecord === currentRecord) {
                        audioRecord = null
                    }
                    if (interpreter === model) {
                        interpreter = null
                    }
                }
            }
        }
    }

    /** Returns P(hey_nova), or null on any inference failure. */
    private fun runInference(
        model: Interpreter,
        window: FloatArray
    ): Float? = runCatching {
        val mel = extractor.extract(window)
        val inputTensor = model.getInputTensor(0)
        val input = ByteBuffer.allocateDirect(
            mel.size * inputTensor.dataType().byteSize()
        ).order(ByteOrder.nativeOrder())
        val inQuant = inputTensor.quantizationParams()
        when (inputTensor.dataType()) {
            org.tensorflow.lite.DataType.FLOAT32 ->
                mel.forEach { input.putFloat(it) }
            org.tensorflow.lite.DataType.INT8 -> mel.forEach {
                // roundToInt, not toInt: training used np.round;
                // truncation biased every value down ~0.5 LSB.
                val q = (it / inQuant.scale + inQuant.zeroPoint)
                    .roundToInt().coerceIn(-128, 127)
                input.put(q.toByte())
            }
            org.tensorflow.lite.DataType.UINT8 -> mel.forEach {
                val q = (it / inQuant.scale + inQuant.zeroPoint)
                    .roundToInt().coerceIn(0, 255)
                input.put(q.toByte())
            }
            else -> return null
        }
        input.rewind()
        val outputTensor = model.getOutputTensor(0)
        val output = ByteBuffer.allocateDirect(
            2 * outputTensor.dataType().byteSize()
        ).order(ByteOrder.nativeOrder())
        model.run(input, output)
        output.rewind()
        val outQuant = outputTensor.quantizationParams()
        val scores = FloatArray(2) {
            when (outputTensor.dataType()) {
                org.tensorflow.lite.DataType.FLOAT32 ->
                    output.getFloat()
                org.tensorflow.lite.DataType.INT8 ->
                    (output.get().toInt() - outQuant.zeroPoint) *
                        outQuant.scale
                org.tensorflow.lite.DataType.UINT8 ->
                    ((output.get().toInt() and 0xFF) -
                        outQuant.zeroPoint) * outQuant.scale
                else -> 0f
            }
        }
        scores[1].coerceIn(0f, 1f)
    }.onFailure {
        inferenceErrorCount++
        lastInferenceError =
            it.message ?: it.javaClass.simpleName
        Log.e(TAG, "inference failed (#$inferenceErrorCount)", it)
        WakeWordRuntime.update { s ->
            s.copy(
                inferenceErrors = inferenceErrorCount,
                lastInferenceError = lastInferenceError
            )
        }
    }.getOrNull()

    private fun loadModel(): Interpreter? {
        lastFailureDetail = null
        // Fast path: mmap uncompressed asset (noCompress tflite).
        runCatching {
            val fd = context.assets.openFd(config.modelFile)
            val buffer: MappedByteBuffer = FileInputStream(
                fd.fileDescriptor
            ).channel.map(
                FileChannel.MapMode.READ_ONLY,
                fd.startOffset, fd.declaredLength
            )
            return Interpreter(
                buffer, Interpreter.Options().setNumThreads(2)
            )
        }.onFailure {
            // Not swallowed: kept as detail until the byte
            // fallback either succeeds or replaces it with
            // its own exact error (v1.5.22 diagnostics).
            lastFailureDetail =
                it.message ?: it.javaClass.simpleName
            Log.w(TAG, "openFd mmap failed, byte fallback", it)
        }
        // Robust fallback: works even if the asset is compressed.
        return runCatching {
            val bytes = context.assets.open(config.modelFile)
                .use { it.readBytes() }
            require(bytes.isNotEmpty()) { "model asset empty" }
            val buffer = ByteBuffer.allocateDirect(bytes.size)
                .order(ByteOrder.nativeOrder())
            buffer.put(bytes); buffer.rewind()
            Interpreter(
                buffer, Interpreter.Options().setNumThreads(2)
            )
        }.onFailure {
            lastFailureDetail =
                it.message ?: it.javaClass.simpleName
            Log.e(TAG, "model byte-load failed", it)
        }.onSuccess { lastFailureDetail = null }.getOrNull()
    }

    /**
     * Replace a dead VOICE_RECOGNITION record with MIC
     * (v1.5.22). Generation-checked under the lifecycle lock:
     * if stop()/restart won the race, nothing is touched.
     */
    private fun switchToMicFallback(
        old: AudioRecord, generation: Long
    ): AudioRecord? = synchronized(lifecycleLock) {
        if (!isRunning || generation != runGeneration) {
            return null
        }
        releaseEchoCanceler()
        runCatching { old.stop() }
        runCatching { old.release() }
        if (audioRecord === old) audioRecord = null
        val replacement = createAndStartRecordForSource(
            WakeAudioSourceLogic.SOURCE_MIC
        ) ?: return null
        audioRecord = replacement
        attachEchoCanceler(replacement)
        Log.i(TAG, "wake mic source now MIC (fallback)")
        replacement
    }

    /**
     * VOICE_RECOGNITION first, MIC fallback (v1.5.22): a
     * source is accepted only when state == INITIALIZED AND
     * startRecording leaves recordingState == RECORDING;
     * otherwise it is released and the next source tried.
     * 16 kHz mono PCM16 either way.
     */
    private fun createAndStartRecord(): AudioRecord? {
        for (source in WakeAudioSourceLogic.ORDERED_SOURCES) {
            val record = createAndStartRecordForSource(source)
            if (record != null) return record
            Log.w(TAG, "wake source " +
                WakeAudioSourceLogic.sourceName(source) +
                " failed: $lastFailureDetail")
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun createAndStartRecordForSource(
        source: Int
    ): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            config.sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            lastFailureDetail =
                "getMinBufferSize=$minBuffer source=$source"
            return null
        }
        val record = runCatching {
            AudioRecord(
                source,
                config.sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                WakeAudioSourceLogic.bufferSizeBytes(minBuffer)
            )
        }.onFailure {
            lastFailureDetail =
                it.message ?: it.javaClass.simpleName
            Log.w(TAG, "AudioRecord source $source failed", it)
        }.getOrNull() ?: return null
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            lastFailureDetail =
                "AudioRecord state=${record.state} " +
                    "source=${WakeAudioSourceLogic
                        .sourceName(source)}"
            Log.w(TAG, lastFailureDetail!!)
            runCatching { record.release() }
            return null
        }
        val started = runCatching {
            record.startRecording()
            record.recordingState ==
                AudioRecord.RECORDSTATE_RECORDING
        }.onFailure {
            lastFailureDetail =
                it.message ?: it.javaClass.simpleName
        }.getOrDefault(false)
        if (!started) {
            if (lastFailureDetail == null) {
                lastFailureDetail = "recordingState=" +
                    "${record.recordingState} != RECORDING " +
                    "source=${WakeAudioSourceLogic
                        .sourceName(source)}"
            }
            Log.w(TAG, lastFailureDetail!!)
            runCatching { record.stop() }
            runCatching { record.release() }
            return null
        }
        currentAudioSource = source
        lastFailureDetail = null
        return record
    }

    companion object {
        private const val TAG = "NovaWakeWordEngine"
        /** Below this, open-gate audio counts as background. */
        private const val BACKGROUND_CONFIDENCE = 0.25f
        /**
         * Asset check: true only when the trained model file
         * actually ships in assets; otherwise the engine never
         * starts the mic.
         */
        fun isModelAssetPresent(
            context: Context,
            modelFile: String = WakeWordConstants.MODEL_ASSET
        ): Boolean = isModelAssetPresent(
            runCatching { context.assets.list("")?.toList() }
                .getOrNull() ?: emptyList(),
            modelFile
        )

        /** Pure form for unit tests. */
        fun isModelAssetPresent(
            assetNames: List<String>,
            modelFile: String = WakeWordConstants.MODEL_ASSET
        ): Boolean = assetNames.contains(modelFile)
    }
}
