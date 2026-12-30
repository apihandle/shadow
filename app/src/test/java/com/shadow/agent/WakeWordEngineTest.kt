package com.shadow.agent

import com.shadow.agent.invocation.InvocationLogic
import com.shadow.agent.invocation.LogMelExtractor
import com.shadow.agent.invocation.NovaWakeWordEngine
import com.shadow.agent.invocation.RmsGate
import com.shadow.agent.invocation.WakeHitTracker
import com.shadow.agent.invocation.WakeRingBuffer
import com.shadow.agent.invocation.WakeWordConfig
import com.shadow.agent.invocation.WakeWordConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class WakeWordEngineTest {

    @Test
    fun rmsGate_silenceBelow_speechAbove() {
        assertEquals(0.0, RmsGate.rms(FloatArray(0)), 0.0)
        assertFalse(RmsGate.isAboveGate(FloatArray(4000)))
        val quiet = FloatArray(4000) { 0.001f }
        assertFalse(RmsGate.isAboveGate(quiet))
        val speech = FloatArray(4000) { i ->
            (0.2 * sin(2.0 * PI * 440 * i / 16000)).toFloat()
        }
        assertTrue(RmsGate.isAboveGate(speech))
        assertTrue(RmsGate.rms(speech) > 0.1)
    }

    @Test
    fun ringBuffer_windowAndStep() {
        val ring = WakeRingBuffer(WakeWordConstants.WINDOW_SAMPLES)
        // Fifteen 100 ms steps fill the 1.5 s window exactly.
        repeat(14) { step ->
            ring.write(FloatArray(WakeWordConstants.STEP_SAMPLES) {
                step.toFloat()
            })
            assertFalse(ring.isFull)
        }
        ring.write(FloatArray(WakeWordConstants.STEP_SAMPLES) { 14f })
        assertTrue(ring.isFull)
        val first = ring.snapshot()
        assertEquals(24000, first.size)
        assertEquals(0f, first[0])
        assertEquals(14f, first[23999])
        // One more step slides the window by 100 ms.
        ring.write(FloatArray(WakeWordConstants.STEP_SAMPLES) { 15f })
        val slid = ring.snapshot()
        assertEquals(1f, slid[0])
        assertEquals(15f, slid[23999])
        ring.reset()
        assertFalse(ring.isFull)
    }

    @Test
    fun hitTracker_twoConsecutiveThenCooldown() {
        val tracker = WakeHitTracker()
        // v1.5.18: NO single-hit trigger, even at 0.99.
        assertFalse(tracker.feed(0.99f, 0L))
        assertTrue(tracker.feed(0.99f, 100L))
        // Cooldown 3.5 s: hits inside it never trigger.
        assertFalse(tracker.feed(0.99f, 500L))
        assertFalse(tracker.feed(0.99f, 3599L))
        // After cooldown, two hits >= 0.80 trigger.
        assertFalse(tracker.feed(0.85f, 3600L))
        assertTrue(tracker.feed(0.80f, 3700L))
    }

    @Test
    fun hitTracker_subThresholdResetsRun() {
        val tracker = WakeHitTracker()
        assertFalse(tracker.feed(0.85f, 0L))
        assertFalse(tracker.feed(0.79f, 250L))
        assertFalse(tracker.feed(0.85f, 500L))
        assertTrue(tracker.feed(0.80f, 750L))
    }

    @Test
    fun melShape_framesFromWindowConstants() {
        // 1 + (24000 - 640) / 320 = 74 frames x 40 bins.
        assertEquals(74, WakeWordConstants.MEL_FRAMES)
        val mel = LogMelExtractor().extract(FloatArray(24000))
        assertEquals(74 * 40, mel.size)
        // Silence -> log(0 + 1e-6) everywhere.
        val expected = kotlin.math.ln(1e-6).toFloat()
        assertEquals(expected, mel[0], 0.001f)
        assertEquals(expected, mel[mel.size - 1], 0.001f)
    }

    @Test
    fun mel_toneHasMoreEnergyThanSilence() {
        val tone = FloatArray(24000) { i ->
            (0.5 * sin(2.0 * PI * 1000 * i / 16000)).toFloat()
        }
        val mel = LogMelExtractor().extract(tone)
        assertTrue(mel.max() > kotlin.math.ln(1e-6).toFloat() + 5f)
        assertTrue(mel.all { it.isFinite() })
    }

    @Test
    fun configDefaults_matchSpecConstants() {
        val config = WakeWordConfig()
        assertEquals(16000, config.sampleRate)
        assertEquals(24000, config.windowSamples)
        assertEquals(1600, config.stepSamples)
        assertEquals(640, config.frameLength)
        assertEquals(320, config.frameStep)
        assertEquals(1024, config.fftLength)
        assertEquals(40, config.melBins)
        assertEquals(0.80f, config.threshold)
        assertEquals(2, config.consecutiveHits)
        assertEquals(3500L, config.cooldownMs)
        assertEquals(74, config.melFrames)
    }

    @Test
    fun configParse_readsBundledJsonShape() {
        val json = """{"model_file": "hey_nova_int8.tflite",
            "sample_rate": 16000, "window_samples": 24000,
            "step_samples": 1600, "frame_length": 640,
            "frame_step": 320, "fft_length": 1024,
            "mel_bins": 40, "mel_lower_hz": 80.0,
            "mel_upper_hz": 7600.0, "log_epsilon": 1e-06,
            "threshold": 0.80, "consecutive_hits": 2,
            "cooldown_seconds": 3.5,
            "rms_gate_threshold": 0.008,
            "labels": ["background", "hey_nova"]}"""
        val config = WakeWordConfig.parse(json)
        assertEquals(WakeWordConfig(), config)
        // Garbage keeps defaults, never crashes.
        assertEquals(WakeWordConfig(), WakeWordConfig.parse("{}"))
        assertEquals(WakeWordConfig(), WakeWordConfig.parse(""))
        // Stale pre-v1.5.18 config (0.72 / 2.5 s / 1 hit) is
        // floored to the v1.5.18 policy, never weaker.
        val stale = WakeWordConfig.parse(
            "{\"threshold\": 0.72, \"consecutive_hits\": 1," +
                " \"cooldown_seconds\": 2.5}"
        )
        assertEquals(0.80f, stale.threshold)
        assertEquals(2, stale.consecutiveHits)
        assertEquals(3500L, stale.cooldownMs)
    }

    @Test
    fun modelAssetPresence_realModelBundled() {
        assertTrue(InvocationLogic.MODEL_BUNDLED)
        assertFalse(
            NovaWakeWordEngine.isModelAssetPresent(
                listOf("hey_nova_config.json")
            )
        )
        assertTrue(
            NovaWakeWordEngine.isModelAssetPresent(
                listOf("hey_nova_config.json", "hey_nova_int8.tflite")
            )
        )
    }
}
