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
import kotlin.math.sqrt

/**
 * "Hey Nova" on-device wake-word engine.
 *
 * Signal flow: AudioRecord 16 kHz mono PCM16 -> RMS silence gate
 * (inference skipped in silence) -> 1.5 s sliding window
 * (24,000 samples, 0.25 s / 4,000-sample step, RAM-only ring
 * buffer) -> 40-bin log-mel spectrogram (frame 640, hop 320,
 * FFT 1024, Hann window) -> DS-CNN .tflite classifier
 * (0 = background, 1 = hey_nova) -> 2 consecutive hits at
 * confidence >= 0.85 + 2.5 s cooldown -> [onWake].
 *
 * The log-mel constants and math mirror the training notebook
 * (~/workspace/wake-word/Hey_Nova_Training.ipynb, Cell 4:
 * tf.signal.stft + tf.signal.linear_to_mel_weight_matrix +
 * log(x + 1e-6)) and hey_nova_config.json in assets, so
 * training and on-device preprocessing match exactly.
 *
 * Honesty rule: no trained model is bundled yet
 * ([InvocationLogic.MODEL_BUNDLED] stays false). If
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
    const val STEP_SAMPLES = 4000
    const val FRAME_LENGTH = 640
    const val FRAME_STEP = 320
    const val FFT_LENGTH = 1024
    const val MEL_BINS = 40
    const val MEL_LOWER_HZ = 80.0
    const val MEL_UPPER_HZ = 7600.0
    const val LOG_EPSILON = 1e-6
    const val THRESHOLD = 0.85f
    const val CONSECUTIVE_HITS = 2
    const val COOLDOWN_MS = 2500L
    const val RMS_GATE_THRESHOLD = 0.012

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
                stepSamples = num("step_samples")?.toInt()
                    ?: d.stepSamples,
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
    private val threshold: Float = WakeWordConstants.THRESHOLD,
    private val requiredHits: Int =
        WakeWordConstants.CONSECUTIVE_HITS,
    private val cooldownMs: Long = WakeWordConstants.COOLDOWN_MS
) {
    private var run = 0
    private var cooldownUntilMs = Long.MIN_VALUE

    /** Returns true exactly on the triggering hit. */
    fun feed(confidence: Float, nowMs: Long): Boolean {
        if (nowMs < cooldownUntilMs) {
            run = 0
            return false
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

class NovaWakeWordEngine(
    private val context: Context,
    private val config: WakeWordConfig = WakeWordConfig.load(context),
    private val onWake: () -> Unit
) {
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
        if (decision != InvocationLogic.WakeDecision.READY) {
            return StartResult.NOT_READY
        }
        if (ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return StartResult.NO_PERMISSION
        }
        val model = loadModel() ?: return StartResult.MODEL_INVALID
        val record = createRecord()
        if (record == null) {
            runCatching { model.close() }
            return StartResult.MIC_FAILED
        }
        interpreter = model
        audioRecord = record
        hitTracker.reset()
        isRunning = true
        runCatching { record.startRecording() }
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
        val step = ShortArray(config.stepSamples)
        val stepFloat = FloatArray(config.stepSamples)
        try {
            while (isRunning) {
                var filled = 0
                while (filled < step.size && isRunning) {
                    val read = record.read(
                        step, filled, step.size - filled
                    )
                    if (read <= 0) break
                    filled += read
                }
                if (!isRunning || filled == 0) break
                for (i in 0 until filled) {
                    stepFloat[i] = step[i] / 32768f
                }
                ring.write(
                    if (filled == step.size) stepFloat
                    else stepFloat.copyOf(filled)
                )
                if (!ring.isFull) continue
                val window = ring.snapshot()
                // Silence gate: zero inference cost in silence.
                if (!RmsGate.isAboveGate(
                        window, config.rmsGateThreshold
                    )
                ) {
                    hitTracker.feed(0f, System.currentTimeMillis())
                    continue
                }
                val confidence = runInference(model, window)
                    ?: continue
                if (hitTracker.feed(
                        confidence, System.currentTimeMillis()
                    )
                ) {
                    // Hand the mic to Gemini Live: stop first so
                    // the two never contend for AudioRecord.
                    stop()
                    onWake()
                    return
                }
            }
        } catch (_: Exception) {
            // Mic/route failure: stop cleanly, never spin.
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
                val q = (it / inQuant.scale + inQuant.zeroPoint)
                    .toInt().coerceIn(-128, 127)
                input.put(q.toByte())
            }
            org.tensorflow.lite.DataType.UINT8 -> mel.forEach {
                val q = (it / inQuant.scale + inQuant.zeroPoint)
                    .toInt().coerceIn(0, 255)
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
    }.getOrNull()

    private fun loadModel(): Interpreter? = runCatching {
        val fd = context.assets.openFd(config.modelFile)
        val buffer: MappedByteBuffer = FileInputStream(
            fd.fileDescriptor
        ).channel.map(
            FileChannel.MapMode.READ_ONLY,
            fd.startOffset, fd.declaredLength
        )
        Interpreter(
            buffer,
            Interpreter.Options().setNumThreads(2)
        )
    }.getOrNull()

    @SuppressLint("MissingPermission")
    private fun createRecord(): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            config.sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return null
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                config.sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, config.stepSamples * 2 * 4)
            )
        }.getOrNull() ?: return null
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            return null
        }
        return record
    }

    companion object {
        /**
         * Future-proof asset check: true only when a real trained
         * model file actually ships in assets. Until then this is
         * false, [InvocationLogic.MODEL_BUNDLED] stays false, and
         * the engine never starts the mic.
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
