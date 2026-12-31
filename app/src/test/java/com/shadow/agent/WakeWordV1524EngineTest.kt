package com.shadow.agent

import com.shadow.agent.invocation.AttenuatedSourceDetector
import com.shadow.agent.invocation.EnergyGate
import com.shadow.agent.invocation.LogMelExtractor
import com.shadow.agent.invocation.RmsGate
import com.shadow.agent.invocation.SoftVoiceAgc
import com.shadow.agent.invocation.SoftVoiceBoost
import com.shadow.agent.invocation.WakeAecLogic
import com.shadow.agent.invocation.WakeAudioSourceLogic
import com.shadow.agent.invocation.WakeHitTracker
import com.shadow.agent.invocation.WakeInferenceHealthTracker
import com.shadow.agent.invocation.WakeLevel
import com.shadow.agent.invocation.WakeModelShapeLogic
import com.shadow.agent.invocation.WakeRingBuffer
import com.shadow.agent.invocation.WakeWordConstants
import com.shadow.agent.invocation.WakeWordRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v1.5.24 wake-engine fix: preset gate floor wins, soft/far
 * RMS reaches inference, phrase-RMS AGC at training parity
 * 0.06, attenuated-source fallback, AEC stacking, steady
 * bed vs soft-over-fan, blind window, single-peak trigger,
 * inference-failure budget, model shape, NaN guards,
 * heartbeat exposure. Pure logic + the live gate/AGC/mel
 * path (no Android, no TFLite JNI).
 */
class WakeWordV1524EngineTest {

    private fun sineWindow(rms: Double): FloatArray {
        val amp = rms * sqrt(2.0)
        return FloatArray(WakeWordConstants.WINDOW_SAMPLES) { i ->
            (amp * sin(2.0 * PI * 440.0 * i / 16000.0)).toFloat()
        }
    }

    // ---- 1. Preset floor wins; soft RMS reaches gate ---------

    @Test
    fun gate_presetFloorWinsFromFirstFrame() {
        for ((preset, softRms) in listOf(
            SoftVoiceBoost.SOFT to 0.002,
            SoftVoiceBoost.SOFT to 0.003,
            SoftVoiceBoost.SOFT to 0.004,
            SoftVoiceBoost.EXTRA_SOFT to 0.0013,
            SoftVoiceBoost.EXTRA_SOFT to 0.002
        )) {
            val gate = EnergyGate(minGateRms = preset.gateFloorRms)
            // Threshold is the preset floor, not floor x factor
            // (was 0.006 for every preset: soft never opened).
            assertEquals(
                preset.gateFloorRms, gate.gateThreshold(), 1e-12
            )
            assertFalse(gate.feed(softRms).open)
            assertTrue(
                "$preset at $softRms must open",
                gate.feed(softRms * 1.1).open
            )
        }
        // OFF still rejects below its own floor.
        val off = EnergyGate(
            minGateRms = SoftVoiceBoost.OFF.gateFloorRms
        )
        repeat(4) { assertFalse(off.feed(0.003).open) }
        assertFalse(off.feed(0.0036).open)
        assertTrue(off.feed(0.004).open)
    }

    @Test
    fun gate_twoFramesAndHangover() {
        assertEquals(2, WakeWordConstants.ENERGY_GATE_FRAMES)
        val gate = EnergyGate(
            minGateRms = SoftVoiceBoost.SOFT.gateFloorRms
        )
        gate.feed(0.004)
        assertTrue(gate.feed(0.003).open)
        // 800 ms hangover across the Hey/Nova pause.
        repeat(8) { assertTrue(gate.feed(0.0005).open) }
        assertFalse(gate.feed(0.0005).open)
    }

    // ---- 2/13. Floor never learns speech; bed vs soft-over-fan

    @Test
    fun gate_floorDoesNotLearnSpeechMidPhrase() {
        val gate = EnergyGate(
            minGateRms = SoftVoiceBoost.SOFT.gateFloorRms
        )
        repeat(50) { gate.feed(0.0005) } // quiet room
        val floorBefore = gate.noiseFloor
        // Varying soft phrase, inference scoring background
        // while the window fills: floor must not chase it.
        for (rms in listOf(
            0.003, 0.005, 0.0025, 0.006, 0.0035, 0.0055,
            0.0022, 0.0045, 0.003, 0.005
        )) {
            gate.feed(rms)
            gate.noteBackground(rms)
        }
        assertTrue(gate.isOpen)
        assertEquals(floorBefore, gate.noiseFloor, 1e-9)
    }

    @Test
    fun gate_steadyFanClosesSoftOverFanOpens() {
        val gate = EnergyGate(
            minGateRms = SoftVoiceBoost.SOFT.gateFloorRms
        )
        var state = gate.feed(0.008)
        repeat(60) { state = gate.feed(0.008) }
        assertFalse("constant fan must not hold gate", state.open)
        assertEquals(0.008, gate.bedLevel, 0.0005)
        // Soft speech over the fan: total reads only ~1.2x bed.
        var opened = false
        for (rms in listOf(0.0095, 0.011, 0.010, 0.012, 0.0105)) {
            if (gate.feed(rms).open) opened = true
        }
        assertTrue("soft over fan must open", opened)
    }

    @Test
    fun gate_sustainedLevelAboveBedNotSteadyClosed() {
        val gate = EnergyGate(
            minGateRms = SoftVoiceBoost.SOFT.gateFloorRms
        )
        repeat(60) { gate.feed(0.008) } // fan bed established
        assertFalse(gate.isOpen)
        // Sustained soft-over-fan level: steady in itself, but
        // above the bed, so neither closed nor learned as bed.
        var state = gate.feed(0.0105)
        repeat(30) { state = gate.feed(0.0105) }
        assertTrue(state.open)
        assertEquals(0.008, gate.bedLevel, 0.0005)
    }

    // ---- 2. AGC window dilution -------------------------------

    @Test
    fun agc_phraseRmsNotDilutedByWindowSilence() {
        // 0.9 s silence + 0.6 s phrase at RMS 0.004 in the
        // 1.5 s window: whole-window RMS reads ~0.0025.
        val window = FloatArray(24000)
        for (i in 14400 until 24000) window[i] = 0.004f
        assertEquals(0.004, SoftVoiceAgc.phraseRms(window), 1e-6)
        val result = SoftVoiceAgc.normalize(
            window, noiseFloor = 0.001, SoftVoiceBoost.SOFT
        )
        // Gain from phrase level: 0.06 / 0.004 = 15x exactly,
        // not the ~24x whole-window dilution would demand.
        assertEquals(15.0, result.gain, 0.1)
        assertEquals(0.06, result.normalizedPhraseRms, 0.002)
    }

    @Test
    fun agc_softPhraseDilutedToFloorStillBoosts() {
        // Phrase RMS 0.003 over floor 0.0016, diluted window
        // RMS ~0.0019 sits at the floor: old path refused.
        val window = FloatArray(24000)
        for (i in 14400 until 24000) window[i] = 0.003f
        val result = SoftVoiceAgc.normalize(
            window, noiseFloor = 0.0016, SoftVoiceBoost.SOFT
        )
        assertTrue(result.gain > 1.0)
        assertTrue(
            result.gain * 0.0016 <=
                SoftVoiceAgc.NOISE_CEILING_RMS + 1e-9
        )
    }

    @Test
    fun agc_bedAndSilenceNeverBoostedCapsSane() {
        val bed = SoftVoiceAgc.normalize(
            sineWindow(0.004), noiseFloor = 0.004,
            SoftVoiceBoost.EXTRA_SOFT
        )
        assertEquals(1.0, bed.gain, 0.0)
        val silence = SoftVoiceAgc.normalize(
            FloatArray(24000), noiseFloor = 0.0005,
            SoftVoiceBoost.EXTRA_SOFT
        )
        assertEquals(1.0, silence.gain, 0.0)
        // Caps reach parity from each preset floor, no more:
        // SOFT floor 0.002 x30 = 0.06 inside +30 dB cap;
        // EXTRA_SOFT floor 0.0012 x50 = 0.06 inside +36 dB.
        assertTrue(SoftVoiceBoost.SOFT.maxGain >= 30.0)
        assertTrue(SoftVoiceBoost.EXTRA_SOFT.maxGain >= 50.0)
        assertEquals(
            0.02, SoftVoiceAgc.NOISE_CEILING_RMS, 0.0
        )
    }

    // ---- 3. Training parity on the live path ------------------

    @Test
    fun agc_trainingParitySoftAndLoud() {
        assertEquals(
            0.06, WakeWordConstants.NORMALIZE_TARGET_RMS, 0.0
        )
        val soft = SoftVoiceAgc.normalize(
            sineWindow(0.002), noiseFloor = 0.0005,
            SoftVoiceBoost.SOFT
        )
        assertEquals(30.0, soft.gain, 0.5)
        assertEquals(0.06, soft.normalizedPhraseRms, 0.003)
        val whisper = SoftVoiceAgc.normalize(
            sineWindow(0.0012), noiseFloor = 0.0004,
            SoftVoiceBoost.EXTRA_SOFT
        )
        assertEquals(50.0, whisper.gain, 1.0)
        assertEquals(0.06, whisper.normalizedPhraseRms, 0.003)
        val loud = SoftVoiceAgc.normalize(
            sineWindow(0.30), noiseFloor = 0.001,
            SoftVoiceBoost.SOFT
        )
        assertTrue(loud.gain < 1.0)
        assertEquals(0.06, loud.normalizedPhraseRms, 0.003)
    }

    @Test
    fun parity_liveGateAgcMelPathAndNormalizeWindow() {
        // The exact live chain: preset gate -> phrase AGC ->
        // log-mel. Soft frames open the gate, AGC lands the
        // phrase at parity, mel is finite and model-shaped.
        val gate = EnergyGate(
            minGateRms = SoftVoiceBoost.SOFT.gateFloorRms
        )
        repeat(20) { gate.feed(0.0005) }
        assertFalse(gate.feed(0.0025).open)
        assertTrue(gate.feed(0.0035).open)
        val window = sineWindow(0.003)
        val agc = SoftVoiceAgc.normalize(
            window, gate.noiseFloor, SoftVoiceBoost.SOFT
        )
        assertEquals(0.06, agc.normalizedPhraseRms, 0.003)
        val mel = LogMelExtractor().extract(agc.samples)
        assertEquals(74 * 40, mel.size)
        assertTrue(mel.all { it.isFinite() })
        // normalizeWindow is the same live code, not a second
        // divergent normalization only tests exercised.
        val viaHelper = WakeWordConstants.normalizeWindow(
            window, RmsGate.rms(window),
            noiseFloor = gate.noiseFloor,
            preset = SoftVoiceBoost.SOFT
        )
        assertTrue(viaHelper.contentEquals(agc.samples))
    }

    // ---- 12. Attenuated source + AEC stacking -----------------

    @Test
    fun attenuated_softAttemptsTriggerMicFallback() {
        val detector = AttenuatedSourceDetector()
        val vr = WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
        val floor = SoftVoiceBoost.SOFT.gateFloorRms
        repeat(12) {
            assertFalse(detector.feed(0.00015, floor, vr, false))
        }
        var triggered = false
        for (rms in listOf(0.0006, 0.0009, 0.0005, 0.0011)) {
            if (detector.feed(rms, floor, vr, false)) {
                triggered = true
            }
        }
        assertTrue(triggered)
    }

    @Test
    fun attenuated_steadyNoiseAndWorkingSourceDoNotTrigger() {
        val vr = WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
        val floor = SoftVoiceBoost.SOFT.gateFloorRms
        val steady = AttenuatedSourceDetector()
        repeat(60) {
            assertFalse(steady.feed(0.001, floor, vr, false))
        }
        // A gate-level frame proves the source works: reset.
        val working = AttenuatedSourceDetector()
        repeat(12) { working.feed(0.00015, floor, vr, false) }
        working.feed(0.0008, floor, vr, false)
        assertFalse(working.feed(0.004, floor, vr, false))
        assertEquals(0, working.attemptFrames)
        // Never from MIC / after fallback.
        val mic = AttenuatedSourceDetector()
        repeat(12) {
            mic.feed(
                0.00015, floor,
                WakeAudioSourceLogic.SOURCE_MIC, true
            )
        }
        assertFalse(
            mic.feed(
                0.001, floor,
                WakeAudioSourceLogic.SOURCE_MIC, true
            )
        )
    }

    @Test
    fun aec_neverStackedOnVoiceRecognition() {
        assertFalse(
            WakeAecLogic.shouldAttach(
                userEnabled = true,
                echoCancelerAvailable = true,
                audioSessionId = 42,
                audioSource =
                    WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
            )
        )
        assertTrue(
            WakeAecLogic.shouldAttach(
                userEnabled = true,
                echoCancelerAvailable = true,
                audioSessionId = 42,
                audioSource = WakeAudioSourceLogic.SOURCE_MIC
            )
        )
        assertFalse(
            WakeAecLogic.shouldAttach(
                userEnabled = false,
                echoCancelerAvailable = true,
                audioSessionId = 42,
                audioSource = WakeAudioSourceLogic.SOURCE_MIC
            )
        )
    }

    // ---- 13. Blind window --------------------------------------

    @Test
    fun ring_partialWindowRightAlignedForEarlyInference() {
        val ring = WakeRingBuffer(WakeWordConstants.WINDOW_SAMPLES)
        // 0.4 s of audio: inference may already run.
        ring.write(
            FloatArray(WakeWordConstants.MIN_INFERENCE_SAMPLES) {
                0.01f
            }
        )
        assertEquals(
            WakeWordConstants.MIN_INFERENCE_SAMPLES,
            ring.filledSamples
        )
        assertFalse(ring.isFull)
        val snapshot = ring.snapshot()
        assertEquals(24000, snapshot.size)
        // Leading silence, phrase at the tail.
        assertEquals(0f, snapshot[0])
        assertEquals(0.01f, snapshot[23999])
        assertEquals(
            0f,
            snapshot[
                24000 - WakeWordConstants.MIN_INFERENCE_SAMPLES - 1
            ]
        )
    }

    // ---- Medium: single peak / failures / shape / NaN ---------

    @Test
    fun trigger_singleMarginalPeakDoesNotFire() {
        val tracker = WakeHitTracker()
        assertEquals(0.75f, tracker.strongThreshold, 0.001f)
        assertFalse(tracker.feed(0.65f, 0L)) // lone peak
        assertFalse(tracker.feed(0.54f, 100L)) // reset
        assertFalse(tracker.feed(0.74f, 200L)) // still hit 1
        assertFalse(tracker.feed(0.54f, 300L))
        assertTrue(tracker.feed(0.75f, 400L)) // true strong
    }

    @Test
    fun inferenceHealth_budgetExhaustionAndReset() {
        val health = WakeInferenceHealthTracker()
        repeat(4) { assertFalse(health.onFailure()) }
        assertTrue(health.onFailure()) // 5th: ERROR state
        health.onSuccess()
        assertEquals(0, health.consecutiveFailures)
        repeat(4) { assertFalse(health.onFailure()) }
    }

    @Test
    fun modelShape_validAndInvalidShapes() {
        assertNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 74, 40), intArrayOf(1, 2)
            )
        )
        assertNull(
            WakeModelShapeLogic.validate(
                intArrayOf(-1, 74, 40), intArrayOf(2)
            )
        )
        // Transposed mel: same element count, still invalid.
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 40, 74), intArrayOf(1, 2)
            )
        )
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 74, 40), intArrayOf(1, 3)
            )
        )
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(0, 74, 40), intArrayOf(1, 2)
            )
        )
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(), intArrayOf(1, 2)
            )
        )
    }

    @Test
    fun nanGuards_thresholdTrackerGateAgc() {
        assertEquals(
            WakeWordConstants.THRESHOLD,
            WakeWordConstants.clampThreshold(Float.NaN)
        )
        assertEquals(
            WakeWordConstants.THRESHOLD,
            WakeWordConstants.clampThreshold(
                Float.POSITIVE_INFINITY
            )
        )
        val tracker = WakeHitTracker(threshold = Float.NaN)
        assertEquals(WakeWordConstants.THRESHOLD, tracker.threshold)
        assertFalse(tracker.feed(Float.NaN, 0L))
        assertEquals(0, tracker.consecutiveRun)
        val gate = EnergyGate(minGateRms = Double.NaN)
        assertEquals(
            WakeWordConstants.RMS_GATE_THRESHOLD,
            gate.minGateRms, 0.0
        )
        val floorBefore = gate.noiseFloor
        assertFalse(gate.feed(Double.NaN).open)
        assertTrue(gate.noiseFloor.isFinite())
        assertTrue(gate.noiseFloor <= floorBefore)
        val (gain, _) = SoftVoiceAgc.gainFor(
            rawRms = Double.NaN, peak = Double.NaN,
            noiseFloor = Double.NaN,
            preset = SoftVoiceBoost.SOFT
        )
        assertEquals(1.0, gain, 0.0)
    }

    @Test
    fun heartbeatAndGateConstantExposed() {
        val level = WakeLevel(
            rms = 0.003f, confidence = 0f, gateOpen = true,
            gateFrames = 2,
            gateRequiredFrames =
                WakeWordConstants.ENERGY_GATE_FRAMES,
            noiseFloor = 0.0005f, gateThreshold = 0.002f,
            lastFrameAtMs = 123456L,
            lastInferenceAtMs = 123400L
        )
        assertEquals(123456L, level.lastFrameAtMs)
        assertEquals(2, level.gateRequiredFrames)
        val status = WakeWordRuntime.Status().copy(
            lastFrameAtMs = level.lastFrameAtMs,
            lastInferenceAtMs = level.lastInferenceAtMs
        )
        assertEquals(123456L, status.lastFrameAtMs)
        assertEquals(
            WakeWordConstants.ENERGY_GATE_FRAMES,
            status.gateRequiredFrames
        )
    }
}
