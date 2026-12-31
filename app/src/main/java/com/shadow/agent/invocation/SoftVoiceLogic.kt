package com.shadow.agent.invocation

import kotlin.math.max
import kotlin.math.min

/**
 * Soft-voice wake support (v1.5.19): a user-selectable boost
 * preset plus the AGC/RMS normalization that runs on the
 * analysis window BEFORE the log-mel extractor.
 *
 * Why: log-mel has no level invariance, so a whispered /
 * far-away "Hey Nova" scores far below the same phrase spoken
 * normally. v1.5.21 retune: peak/RMS AGC toward RMS ~0.25
 * ([WakeWordConstants.NORMALIZE_TARGET_RMS]; parity risk vs
 * the old training-RMS 0.06 target is documented there),
 * lower gate floors, and higher gain caps — the legacy +18 dB
 * cap and RMS 0.008 gate together rejected genuinely soft
 * speech in a quiet room.
 *
 * The preset lowers the energy-gate floor and raises the AGC
 * gain cap, but the gain is always clamped by the learned
 * noise floor: amplified room noise may never exceed
 * [SoftVoiceAgc.NOISE_CEILING_RMS], so a fan/TV bed cannot be
 * boosted into fake speech. Peak limiting keeps the boosted
 * window inside [-1, 1] without hard clipping transients.
 * Pure Kotlin, unit-tested; no Android dependencies.
 */
enum class SoftVoiceBoost(
    /** Absolute energy-gate floor (RMS) for this preset. */
    val gateFloorRms: Double,
    /** Maximum AGC gain (linear) for this preset. */
    val maxGain: Double,
    /** RMS the AGC normalizes speech toward. */
    val targetRms: Double = WakeWordConstants.NORMALIZE_TARGET_RMS
) {
    /** Gate 0.0035, gain capped at +24 dB. */
    OFF(
        gateFloorRms = WakeWordConstants.RMS_GATE_THRESHOLD,
        maxGain = 15.85
    ),

    /** Default: gate 0.0020, gain capped at +30 dB. */
    SOFT(gateFloorRms = 0.0020, maxGain = 31.62),

    /** Whisper / far mic: gate 0.0012, gain capped at +36 dB. */
    EXTRA_SOFT(gateFloorRms = 0.0012, maxGain = 63.10);

    companion object {
        val DEFAULT: SoftVoiceBoost = SOFT

        /** Persisted-name decode; unknown/unset keeps [DEFAULT]. */
        fun decode(stored: String?): SoftVoiceBoost =
            entries.firstOrNull {
                it.name.equals(stored?.trim(), ignoreCase = true)
            } ?: DEFAULT

        fun encode(preset: SoftVoiceBoost): String = preset.name
    }
}

/** Noise-floor-clamped AGC applied pre-extractor (v1.5.19). */
object SoftVoiceAgc {

    /**
     * Amplified noise floor may never exceed this RMS (the
     * silence-floor clamp). With a quiet room (floor ~0.001)
     * soft speech gets the full preset gain toward 0.25; with
     * a loud fan (floor ~0.008) gain is clamped to 5x so the
     * bed stays well below the speech target.
     */
    const val NOISE_CEILING_RMS = 0.040

    /** Peak ceiling after gain; avoids hard-clipping speech. */
    const val PEAK_CEILING = WakeWordConstants.PEAK_CEILING

    data class Result(
        val samples: FloatArray,
        /** RMS of the window before gain (test-meter raw). */
        val rawRms: Double,
        /** RMS after gain (test-meter normalized energy). */
        val normalizedRms: Double,
        /** Linear gain actually applied (1.0 = untouched). */
        val gain: Double,
        /** True when the noise floor, not the preset, capped gain. */
        val noiseFloorClamped: Boolean
    ) {
        // FloatArray in a data class: identity equals/hashCode
        // would be misleading, so compare the scalar fields.
        override fun equals(other: Any?): Boolean =
            other is Result && rawRms == other.rawRms &&
                normalizedRms == other.normalizedRms &&
                gain == other.gain &&
                noiseFloorClamped == other.noiseFloorClamped &&
                samples.contentEquals(other.samples)

        override fun hashCode(): Int {
            var h = rawRms.hashCode()
            h = 31 * h + normalizedRms.hashCode()
            h = 31 * h + gain.hashCode()
            h = 31 * h + samples.contentHashCode()
            return h
        }
    }

    /**
     * Gain decision, pure: desired gain toward the target RMS,
     * capped by (a) the preset max, (b) the noise-floor ceiling
     * and (c) the peak ceiling. Loud windows scale DOWN toward
     * the target exactly like the legacy normalization; silence
     * (or a window at/below the noise floor with no speech
     * energy above it) is never boosted.
     */
    fun gainFor(
        rawRms: Double,
        peak: Double,
        noiseFloor: Double,
        preset: SoftVoiceBoost
    ): Pair<Double, Boolean> {
        if (rawRms <= 0.0) return 1.0 to false
        // Silence floor: a window this quiet is room silence,
        // never speech — boosting it only amplifies the bed.
        if (rawRms <= WakeWordConstants.SILENCE_FLOOR_RMS) {
            return 1.0 to true
        }
        val desired = preset.targetRms / rawRms
        if (desired <= 1.0) {
            // Loud speech: scale down, no clamp needed.
            return desired to false
        }
        val floor = max(noiseFloor, EnergyGate.MIN_NOISE_FLOOR)
        // Speech must carry energy above the room bed; a window
        // that IS the bed gets no boost at all.
        if (rawRms <= floor * SPEECH_ABOVE_FLOOR_FACTOR) {
            return 1.0 to true
        }
        val noiseCap = NOISE_CEILING_RMS / floor
        val peakCap = if (peak > 0.0) PEAK_CEILING / peak
            else Double.MAX_VALUE
        val gain = min(desired, min(preset.maxGain, min(noiseCap, peakCap)))
        val clampedByNoise = noiseCap < min(desired, preset.maxGain) &&
            noiseCap <= peakCap
        return max(gain, 1.0) to clampedByNoise
    }

    /** Window must exceed the floor by this factor to boost. */
    const val SPEECH_ABOVE_FLOOR_FACTOR = 1.5

    /**
     * Normalize one analysis window. Returns a NEW array when
     * gain != 1 (the caller's ring snapshot is never mutated),
     * the original array untouched for silence / no-boost.
     */
    fun normalize(
        window: FloatArray,
        noiseFloor: Double,
        preset: SoftVoiceBoost
    ): Result {
        val rawRms = RmsGate.rms(window)
        if (rawRms <= 0.0 || window.isEmpty()) {
            return Result(window, rawRms, rawRms, 1.0, false)
        }
        var peak = 0.0
        for (s in window) {
            val a = kotlin.math.abs(s.toDouble())
            if (a > peak) peak = a
        }
        val (gain, clamped) = gainFor(rawRms, peak, noiseFloor, preset)
        if (gain == 1.0) {
            return Result(window, rawRms, rawRms, 1.0, clamped)
        }
        val out = FloatArray(window.size) {
            (window[it] * gain).toFloat().coerceIn(-1f, 1f)
        }
        return Result(
            samples = out,
            rawRms = rawRms,
            normalizedRms = RmsGate.rms(out),
            gain = gain,
            noiseFloorClamped = clamped
        )
    }
}
