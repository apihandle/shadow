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
 * normally. v1.5.24: the AGC target is back at the training
 * RMS 0.06 ([WakeWordConstants.NORMALIZE_TARGET_RMS]) — the
 * v1.5.21 target of 0.25 shifted every log-mel bin ~+2.86
 * above training level. Soft speech still reaches parity:
 * RMS 0.002 needs 30x (inside the SOFT +30 dB cap) and
 * RMS 0.0012 needs 50x (inside EXTRA_SOFT +36 dB).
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
     * silence-floor clamp): one third of the 0.06 training
     * target, so an amplified fan/TV bed stays background
     * level. With a quiet room (floor ~0.001) soft speech
     * gets the full preset gain toward 0.06; with a loud fan
     * (floor ~0.008) gain is clamped to 2.5x.
     */
    const val NOISE_CEILING_RMS = 0.020

    /** Phrase-RMS sub-window: 300 ms at 16 kHz (v1.5.24). */
    const val PHRASE_WINDOW_SAMPLES = 4800
    /** Phrase-RMS hop: 100 ms, matching the capture step. */
    const val PHRASE_HOP_SAMPLES = 1600

    /** Peak ceiling after gain; avoids hard-clipping speech. */
    const val PEAK_CEILING = WakeWordConstants.PEAK_CEILING

    data class Result(
        val samples: FloatArray,
        /** RMS of the whole window before gain (meter raw). */
        val rawRms: Double,
        /** RMS of the whole window after gain. */
        val normalizedRms: Double,
        /**
         * Loudest 300 ms sub-window RMS before gain — the
         * level the gain decision is based on (v1.5.24).
         * The 1.5 s window dilutes a ~0.6 s phrase with
         * surrounding silence, so whole-window RMS both
         * over-boosted clear phrases and refused soft ones
         * whose diluted RMS sat at the noise floor.
         */
        val phraseRms: Double = rawRms,
        /** [phraseRms] after gain; parity meter vs 0.06. */
        val normalizedPhraseRms: Double = normalizedRms,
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
                phraseRms == other.phraseRms &&
                normalizedPhraseRms ==
                    other.normalizedPhraseRms &&
                gain == other.gain &&
                noiseFloorClamped == other.noiseFloorClamped &&
                samples.contentEquals(other.samples)

        override fun hashCode(): Int {
            var h = rawRms.hashCode()
            h = 31 * h + normalizedRms.hashCode()
            h = 31 * h + phraseRms.hashCode()
            h = 31 * h + normalizedPhraseRms.hashCode()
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
        // NaN/infinite levels must never poison the gain.
        if (!rawRms.isFinite() || rawRms <= 0.0) {
            return 1.0 to false
        }
        val safePeak = if (peak.isFinite()) peak else 0.0
        val safeFloor = if (noiseFloor.isFinite()) {
            noiseFloor
        } else {
            EnergyGate.MIN_NOISE_FLOOR
        }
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
        val floor = max(safeFloor, EnergyGate.MIN_NOISE_FLOOR)
        // Speech must carry energy above the room bed; a window
        // that IS the bed gets no boost at all.
        if (rawRms <= floor * SPEECH_ABOVE_FLOOR_FACTOR) {
            return 1.0 to true
        }
        val noiseCap = NOISE_CEILING_RMS / floor
        val peakCap = if (safePeak > 0.0) PEAK_CEILING / safePeak
            else Double.MAX_VALUE
        val gain = min(desired, min(preset.maxGain, min(noiseCap, peakCap)))
        val clampedByNoise = noiseCap < min(desired, preset.maxGain) &&
            noiseCap <= peakCap
        return max(gain, 1.0) to clampedByNoise
    }

    /**
     * Phrase RMS must exceed the floor by this factor to
     * boost (v1.5.24: 1.20, was 1.5). Soft speech over a fan
     * adds in power: bed 0.008 + speech 0.006 reads ~0.010,
     * only 1.25x the floor — the old 1.5x refused exactly
     * the soft-over-fan case. The bed itself (1.0x) is still
     * never boosted, and [NOISE_CEILING_RMS] caps the rest.
     */
    const val SPEECH_ABOVE_FLOOR_FACTOR = 1.20

    /**
     * Loudest 300 ms sub-window RMS (hop 100 ms). A phrase
     * shorter than the 1.5 s analysis window is measured at
     * its own level, not diluted by the silence around it.
     * Windows at/below one sub-window measure whole.
     */
    fun phraseRms(window: FloatArray): Double {
        if (window.isEmpty()) return 0.0
        if (window.size <= PHRASE_WINDOW_SAMPLES) {
            return RmsGate.rms(window)
        }
        var best = 0.0
        var start = 0
        while (start + PHRASE_WINDOW_SAMPLES <= window.size) {
            var sum = 0.0
            for (i in start until
                start + PHRASE_WINDOW_SAMPLES) {
                val v = window[i].toDouble()
                if (v.isFinite()) sum += v * v
            }
            val rms = kotlin.math.sqrt(
                sum / PHRASE_WINDOW_SAMPLES
            )
            if (rms > best) best = rms
            start += PHRASE_HOP_SAMPLES
        }
        return best
    }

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
        if (window.isEmpty() || !rawRms.isFinite() ||
            rawRms <= 0.0
        ) {
            return Result(
                samples = window, rawRms = rawRms,
                normalizedRms = rawRms, gain = 1.0,
                noiseFloorClamped = false
            )
        }
        // Gain decision on the phrase level, not the diluted
        // whole-window level (v1.5.24); gain itself is still
        // applied to the whole window the model sees.
        val phrase = phraseRms(window)
        var peak = 0.0
        for (s in window) {
            val a = kotlin.math.abs(s.toDouble())
            if (a.isFinite() && a > peak) peak = a
        }
        val (gain, clamped) =
            gainFor(phrase, peak, noiseFloor, preset)
        if (gain == 1.0) {
            return Result(
                samples = window,
                rawRms = rawRms,
                normalizedRms = rawRms,
                phraseRms = phrase,
                normalizedPhraseRms = phrase,
                gain = 1.0,
                noiseFloorClamped = clamped
            )
        }
        val out = FloatArray(window.size) {
            val v = window[it] * gain
            if (v.isFinite()) {
                v.toFloat().coerceIn(-1f, 1f)
            } else {
                0f
            }
        }
        return Result(
            samples = out,
            rawRms = rawRms,
            normalizedRms = RmsGate.rms(out),
            phraseRms = phrase,
            normalizedPhraseRms = phraseRms(out),
            gain = gain,
            noiseFloorClamped = clamped
        )
    }
}
