package com.shadow.agent.invocation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
 * Signal flow (Wake Word v2, v1.5.17): AudioRecord 16 kHz mono
 * PCM16 -> 100 ms frames (1,600-sample step) -> 4-frame energy
 * gate with an adaptive noise floor (short spikes are flushed
 * and never reach inference) -> 1.5 s sliding window (24,000
 * samples, RAM-only ring buffer) -> 40-bin log-mel spectrogram
 * (frame 640, hop 320, FFT 1024, Hann window) -> DS-CNN .tflite
 * classifier (0 = background, 1 = hey_nova) -> one strong hit
 * >= 0.88 OR 2 consecutive hits >= threshold (default 0.72),
 * plus 2.5 s cooldown -> [onWake] with the trailing <= 3 s of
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
    const val THRESHOLD = 0.72f
    /** One hit at/above this triggers immediately. */
    const val STRONG_HIT_THRESHOLD = 0.88f
    /** Consecutive above-gate frames before any inference. */
    const val ENERGY_GATE_FRAMES = 4
    /** Below-gate frames tolerated before an open gate closes. */
    const val ENERGY_GATE_HANGOVER_FRAMES = 8
    /** 3 s of 16 kHz PCM16 kept in RAM for the wake handoff. */
    const val PCM_RING_SAMPLES = 3 * SAMPLE_RATE
    const val CONSECUTIVE_HITS = 2
    const val COOLDOWN_MS = 2500L
    const val RMS_GATE_THRESHOLD = 0.008
    const val MIN_THRESHOLD = 0.50f
    const val MAX_THRESHOLD = 0.95f
    fun clampThreshold(v: Float): Float =
        v.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)

    /**
     * Phone-mic gain varies far more than the +/-6 dB the model
     * was augmented with, and log-mel has no level invariance:
     * a quiet mic shifts every mel bin down and scores collapse
     * (parity sweep: -18 dB raw max 0.97 but only 4 windows
     * >= 0.85; normalized: 83 windows >= 0.85, negative max
     * 0.41). Normalize each window toward the training RMS
     * before inference, capping boost at +18 dB so silence /
     * room noise is not amplified into speech.
     */
    const val NORMALIZE_TARGET_RMS = 0.06
    const val NORMALIZE_MAX_GAIN = 7.94 // +18 dB

    fun normalizeWindow(
        window: FloatArray,
        rms: Double = RmsGate.rms(window)
    ): FloatArray {
        if (rms <= 0.0) return window
        val gain = minOf(
            NORMALIZE_TARGET_RMS / rms, NORMALIZE_MAX_GAIN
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
                threshold = num("threshold")?.toFloat()
                    ?.let { WakeWordConstants.clampThreshold(it) }
                    ?: d.threshold,
                consecutiveHits = num("consecutive_hits")?.toInt()
                    ?: d.consecutiveHits,
                cooldownMs = num("cooldown_seconds")
                    ?.let { (it * 1000).toLong() } ?: d.cooldownMs,
                rmsGateThreshold = num("rms_gate_threshold")
                    ?: d.rmsGateThreshold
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
 * 4-frame energy gate with an adaptive noise floor (v2).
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
 * The noise floor adapts asymmetrically: it falls quickly
 * toward quieter frames, rises slowly toward steady room
 * noise (fan/TV), and barely moves during loud speech, so it
 * tracks the room without learning the user's voice as noise.
 * It is capped so the gate threshold can never rise above
 * [MAX_NOISE_FLOOR] x [floorFactor]. [noteBackground] lets the
 * engine speed adaptation up when inference itself says the
 * open-gate audio is background (confidence near zero).
 * Pure and unit-tested; no Android dependencies.
 */
class EnergyGate(
    val requiredFrames: Int =
        WakeWordConstants.ENERGY_GATE_FRAMES,
    private val minGateRms: Double =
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

    var noiseFloor: Double = INITIAL_NOISE_FLOOR
        private set
    var isOpen: Boolean = false
        private set
    var framesAbove: Int = 0
        private set
    private var belowRun = 0

    fun gateThreshold(): Double =
        max(minGateRms, noiseFloor * floorFactor)

    /** Feed one frame RMS; returns the gate state after it. */
    fun feed(rms: Double): State {
        val threshold = gateThreshold()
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
            noiseFloor = (0.99 * noiseFloor + 0.01 * rms)
                .coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
        }
    }

    private fun adapt(rms: Double, threshold: Double) {
        noiseFloor = when {
            rms < noiseFloor -> 0.80 * noiseFloor + 0.20 * rms
            rms < threshold -> 0.95 * noiseFloor + 0.05 * rms
            // Loud frame (speech or spike): barely move.
            else -> 0.998 * noiseFloor + 0.002 * rms
        }.coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
    }

    fun reset() {
        noiseFloor = INITIAL_NOISE_FLOOR
        isOpen = false
        framesAbove = 0
        belowRun = 0
    }

    companion object {
        const val INITIAL_NOISE_FLOOR = 0.002
        const val MIN_NOISE_FLOOR = 0.0003
        const val MAX_NOISE_FLOOR = 0.010
    }
}

/** One capture-step level report for Settings/Home meters. */
data class WakeLevel(
    val rms: Float,
    /** 0 while the energy gate is closed (no inference ran). */
    val confidence: Float,
    val gateOpen: Boolean,
    val gateFrames: Int,
    val gateRequiredFrames: Int,
    val noiseFloor: Float,
    val gateThreshold: Float,
    /** True only on the exact triggering frame. */
    val triggered: Boolean = false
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
 * 2-consecutive-hits + cooldown decision, pure and testable.
 * A sub-threshold score resets the run; after a trigger, hits
 * are ignored until the cooldown expires.
 */
class WakeHitTracker(
    @Volatile var threshold: Float = WakeWordConstants.THRESHOLD,
    private val requiredHits: Int =
        WakeWordConstants.CONSECUTIVE_HITS,
    private val cooldownMs: Long = WakeWordConstants.COOLDOWN_MS
) {
    private var run = 0
    private var cooldownUntilMs = Long.MIN_VALUE

    /** Current consecutive-hit run (trigger badge/diagnostics). */
    val consecutiveRun: Int get() = run

    /** Returns true exactly on the triggering hit. */
    fun feed(confidence: Float, nowMs: Long): Boolean {
        if (nowMs < cooldownUntilMs) {
            run = 0
            return false
        }
        if (confidence >=
            WakeWordConstants.STRONG_HIT_THRESHOLD
        ) {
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

    fun reset() {
        run = 0
        cooldownUntilMs = Long.MIN_VALUE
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
        /** System.currentTimeMillis of last wake (orb pulse). */
        val wakePulseAtMs: Long = 0L
    )
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()
    fun publish(status: Status) { _status.value = status }
    fun update(transform: (Status) -> Status) {
        _status.value = transform(_status.value)
    }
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
    private var worker: Thread? = null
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
    @Synchronized
    fun start(
        listeningModeOn: Boolean,
        environment: InvocationLogic.WakeEnvironment
    ): StartResult {
        if (isRunning) return StartResult.ALREADY_RUNNING
        if (!isModelAssetPresent(context, config.modelFile)) {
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
            return StartResult.NO_PERMISSION
        }
        val model = loadModel() ?: run {
            Log.e(TAG, "model load failed: $lastFailureDetail")
            return StartResult.MODEL_INVALID
        }
        val record = createRecord()
        if (record == null) {
            runCatching { model.close() }
            return StartResult.MIC_FAILED
        }
        interpreter = model
        audioRecord = record
        hitTracker.reset()
        val started = runCatching {
            record.startRecording()
            record.recordingState ==
                AudioRecord.RECORDSTATE_RECORDING
        }.onFailure {
            lastFailureDetail = it.message ?: it.javaClass.simpleName
        }.getOrDefault(false)
        if (!started) {
            Log.e(TAG, "startRecording failed: $lastFailureDetail")
            runCatching { record.release() }
            runCatching { model.close() }
            interpreter = null; audioRecord = null
            if (lastFailureDetail == null) {
                lastFailureDetail = "recordingState != RECORDING"
            }
            return StartResult.MIC_FAILED
        }
        isRunning = true
        worker = Thread({ captureLoop(record, model) },
            "nova-wake-word").apply {
            isDaemon = true
            start()
        }
        return StartResult.STARTED
    }

    /** Idempotent: safe to call repeatedly / when never started. */
    @Synchronized
    fun stop() {
        isRunning = false
        val record = audioRecord
        audioRecord = null
        runCatching { record?.stop() }
        runCatching { record?.release() }
        val thread = worker
        worker = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(500) }
        }
        runCatching { interpreter?.close() }
        interpreter = null
        hitTracker.reset()
    }

    /** Same as [stop]; call from the owner's teardown. */
    fun destroy() = stop()

    private fun captureLoop(record: AudioRecord, model: Interpreter) {
        val ring = WakeRingBuffer(config.windowSamples)
        val pcmRing = PcmRingBuffer()
        val gate = EnergyGate(minGateRms = config.rmsGateThreshold)
        val step = ShortArray(config.stepSamples)
        val stepFloat = FloatArray(config.stepSamples)
        fun report(
            frameRms: Float,
            confidence: Float,
            state: EnergyGate.State,
            triggered: Boolean = false
        ) {
            onLevel?.invoke(
                WakeLevel(
                    rms = frameRms,
                    confidence = confidence,
                    gateOpen = state.open,
                    gateFrames = state.framesAbove,
                    gateRequiredFrames = state.requiredFrames,
                    noiseFloor = state.noiseFloor.toFloat(),
                    gateThreshold = state.gateThreshold.toFloat(),
                    triggered = triggered
                )
            )
        }
        try {
            while (isRunning) {
                var filled = 0
                while (filled < step.size && isRunning) {
                    val read = record.read(
                        step, filled, step.size - filled
                    )
                    if (read < 0) {
                        lastFailureDetail =
                            "AudioRecord.read error $read"
                        Log.e(TAG, lastFailureDetail!!)
                        break
                    }
                    if (read == 0) break
                    filled += read
                }
                if (!isRunning || filled == 0) break
                // RAM-only trailing audio for the wake handoff;
                // written for every frame, gate open or not, so
                // a one-breath command is never clipped.
                pcmRing.write(step, filled)
                for (i in 0 until filled) {
                    stepFloat[i] = step[i] / 32768f
                }
                val frame = if (filled == step.size) stepFloat
                    else stepFloat.copyOf(filled)
                ring.write(frame)
                val frameRms = RmsGate.rms(frame)
                val gateState = gate.feed(frameRms)
                if (!ring.isFull || !gateState.open) {
                    // Gate closed: zero inference. Short spikes
                    // are flushed inside the gate; a closed gate
                    // also breaks any consecutive-hit run.
                    if (!gateState.open) {
                        hitTracker.feed(
                            0f, System.currentTimeMillis()
                        )
                    }
                    report(frameRms.toFloat(), 0f, gateState)
                    continue
                }
                val window = ring.snapshot()
                val windowRms = RmsGate.rms(window)
                val confidence = runInference(
                    model,
                    WakeWordConstants.normalizeWindow(
                        window, windowRms
                    )
                )
                if (confidence == null) {
                    report(frameRms.toFloat(), 0f, gateState)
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
                    triggered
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
            // Mic/route failure: surface, stop cleanly, never spin.
            lastFailureDetail = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "capture loop failed", e)
            WakeWordRuntime.update {
                it.copy(running = false, rms = 0f, confidence = 0f,
                    gateOpen = false, gateFrames = 0,
                    reason = "Mic band ho gaya: $lastFailureDetail")
            }
            stop()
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
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun createRecord(): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            config.sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return null
        // MIC first: VOICE_RECOGNITION DSP (AGC / noise
        // suppression / echo cancelling on many OEMs) alters
        // level and spectrum vs the raw training recording.
        // VOICE_RECOGNITION stays as the init-failure fallback.
        for (source in intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        )) {
            val record = runCatching {
                AudioRecord(
                    source,
                    config.sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, config.stepSamples * 2 * 4)
                )
            }.onFailure {
                lastFailureDetail =
                    it.message ?: it.javaClass.simpleName
                Log.w(TAG, "AudioRecord source $source failed", it)
            }.getOrNull() ?: continue
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                return record
            }
            lastFailureDetail =
                "AudioRecord state=${record.state} source=$source"
            Log.w(TAG, lastFailureDetail!!)
            runCatching { record.release() }
        }
        return null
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
