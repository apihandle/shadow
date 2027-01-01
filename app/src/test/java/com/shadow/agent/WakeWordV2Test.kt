package com.shadow.agent

import com.shadow.agent.core.ShadowPreferences
import com.shadow.agent.invocation.EnergyGate
import com.shadow.agent.invocation.InvocationLogic
import com.shadow.agent.invocation.PcmRingBuffer
import com.shadow.agent.invocation.WakeHitTracker
import com.shadow.agent.invocation.WakePcm
import com.shadow.agent.invocation.WakeWordConfig
import com.shadow.agent.invocation.WakeWordConstants
import com.shadow.agent.live.WakeAudioBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wake Word v2 (v1.5.17): gate, trigger, ring, defaults. */
class WakeWordV2Test {

    // ---- Energy gate -------------------------------------------

    @Test
    fun gate_shortSpikeFlushedNeverOpens() {
        val gate = EnergyGate()
        // v1.5.24: 2-frame gate; a 1-frame spike is flushed.
        assertFalse(gate.feed(0.05).open)
        assertEquals(1, gate.framesAbove)
        val quiet = gate.feed(0.001)
        assertFalse(quiet.open)
        assertEquals(0, quiet.framesAbove)
        assertFalse(gate.feed(0.05).open)
        assertFalse(gate.isOpen)
    }

    @Test
    fun gate_opensOnSecondConsecutiveFrame() {
        val gate = EnergyGate()
        val first = gate.feed(0.05)
        assertFalse(first.open)
        assertEquals(1, first.framesAbove)
        assertEquals(2, first.requiredFrames)
        val opened = gate.feed(0.05)
        assertTrue(opened.open)
        assertEquals(2, opened.framesAbove)
    }

    @Test
    fun gate_hangoverToleratesPauseThenCloses() {
        val gate = EnergyGate()
        repeat(3) { gate.feed(0.05) }
        assertTrue(gate.isOpen)
        // 800 ms hangover: pause between "Hey" and "Nova".
        repeat(8) { assertTrue(gate.feed(0.001).open) }
        assertFalse(gate.feed(0.001).open)
        assertEquals(0, gate.framesAbove)
    }

    @Test
    fun gate_adaptiveFloorRisesInSteadyNoiseAndCloses() {
        val gate = EnergyGate()
        val initialFloor = gate.noiseFloor
        // Steady fan/TV at RMS 0.02, judged background by
        // inference each frame (engine calls noteBackground).
        var state = gate.feed(0.02)
        repeat(600) {
            gate.noteBackground(0.02)
            state = gate.feed(0.02)
        }
        assertTrue(gate.noiseFloor > initialFloor)
        // Steady-bed close holds it shut at the bed level
        // even though the bed-relative threshold sits below
        // the fan RMS (soft-over-fan opening, v1.5.24).
        assertFalse(state.open)
    }

    @Test
    fun gate_quietRoomFloorFallsToMinimumGate() {
        val gate = EnergyGate()
        repeat(100) { gate.feed(0.0005) }
        assertTrue(gate.noiseFloor < 0.002)
        // Absolute minimum gate still applies in a quiet room.
        assertEquals(
            WakeWordConstants.RMS_GATE_THRESHOLD,
            gate.gateThreshold(), 1e-9
        )
        // Below the lowered 0.0035 floor: still flushed.
        assertFalse(gate.feed(0.002).open)
        assertEquals(0, gate.framesAbove)
    }

    @Test
    fun gate_resetRestoresInitialState() {
        val gate = EnergyGate()
        repeat(3) { gate.feed(0.05) }
        assertTrue(gate.isOpen)
        gate.reset()
        assertFalse(gate.isOpen)
        assertEquals(0, gate.framesAbove)
        assertEquals(
            EnergyGate.INITIAL_NOISE_FLOOR, gate.noiseFloor, 0.0
        )
    }

    // ---- Trigger logic ------------------------------------------

    @Test
    fun trigger_singleStrongHitTriggers() {
        // v1.5.21: >= threshold + 0.10 triggers on one hit.
        val tracker = WakeHitTracker()
        assertTrue(tracker.feed(0.99f, 0L))
        assertEquals(0, tracker.consecutiveRun)
    }

    @Test
    fun trigger_twoConsecutiveAtDefault055() {
        val tracker = WakeHitTracker()
        assertFalse(tracker.feed(0.54f, 0L)) // below threshold
        assertFalse(tracker.feed(0.55f, 100L)) // hit 1
        assertEquals(1, tracker.consecutiveRun)
        assertTrue(tracker.feed(0.55f, 200L)) // hit 2
        assertEquals(0, tracker.consecutiveRun)
    }

    @Test
    fun trigger_subThresholdResetsAndCooldownBlocks() {
        val tracker = WakeHitTracker()
        assertFalse(tracker.feed(0.60f, 0L))
        assertFalse(tracker.feed(0.54f, 100L)) // resets run
        assertFalse(tracker.feed(0.60f, 200L))
        assertTrue(tracker.feed(0.60f, 300L))
        // 3.5 s cooldown: even strong hits inside it are
        // ignored; the first strong hit after it triggers.
        assertFalse(tracker.feed(0.99f, 1000L))
        assertFalse(tracker.feed(0.99f, 3799L))
        assertTrue(tracker.feed(0.99f, 3800L))
    }

    @Test
    fun trigger_customThresholdRespected() {
        val tracker = WakeHitTracker(threshold = 0.60f)
        assertFalse(tracker.feed(0.61f, 0L))
        assertTrue(tracker.feed(0.61f, 100L))
    }

    // ---- PCM ring buffer + conversion ---------------------------

    @Test
    fun pcmRing_wrapsAndSnapshotsTrailing() {
        val ring = PcmRingBuffer(capacitySamples = 8)
        ring.write(shortArrayOf(1, 2, 3, 4, 5, 6))
        assertEquals(6, ring.size)
        assertArrayEquals(
            shortArrayOf(1, 2, 3, 4, 5, 6), ring.snapshot()
        )
        ring.write(shortArrayOf(7, 8, 9, 10))
        assertEquals(8, ring.size)
        assertArrayEquals(
            shortArrayOf(3, 4, 5, 6, 7, 8, 9, 10),
            ring.snapshot()
        )
        assertArrayEquals(
            shortArrayOf(8, 9, 10), ring.snapshot(maxSamples = 3)
        )
        ring.clear()
        assertEquals(0, ring.size)
        assertEquals(0, ring.snapshot().size)
    }

    @Test
    fun pcmRing_defaultCapacityIsThreeSeconds() {
        assertEquals(48_000, WakeWordConstants.PCM_RING_SAMPLES)
        val ring = PcmRingBuffer()
        ring.write(ShortArray(60_000) { 1 })
        assertEquals(48_000, ring.size)
        assertEquals(48_000, ring.snapshot().size)
    }

    @Test
    fun wakePcm_littleEndianCapAndChunks() {
        val bytes = WakePcm.toLittleEndianBytes(
            shortArrayOf(0x0102, -1, 0)
        )
        assertArrayEquals(
            byteArrayOf(0x02, 0x01, -1, -1, 0, 0), bytes
        )
        val big = WakePcm.toLittleEndianBytes(
            ShortArray(60_000) { 7 }
        )
        assertEquals(WakePcm.MAX_BYTES, big.size)
        val chunks = WakePcm.chunks(ByteArray(7_000))
        assertEquals(listOf(3200, 3200, 600), chunks.map { it.size })
        assertTrue(WakePcm.chunks(ByteArray(0)).isEmpty())
    }

    // ---- Gemini wake-audio buffer --------------------------------

    @Test
    fun wakeAudioBuffer_capsTrailingAndChunks() {
        val buffer = WakeAudioBuffer()
        val offered = buffer.offer(ByteArray(200_000) { 1 }, 0L)
        assertEquals(WakeAudioBuffer.MAX_BYTES, offered)
        val drained = buffer.drain(1_000L)
        assertEquals(WakeAudioBuffer.MAX_BYTES,
            drained.sumOf { it.size })
        assertTrue(drained.all {
            it.size <= WakeAudioBuffer.CHUNK_BYTES
        })
        assertEquals(0, buffer.pendingBytes)
        assertTrue(buffer.drain(1_000L).isEmpty())
    }

    @Test
    fun wakeAudioBuffer_expiresAndNewWakeReplaces() {
        val buffer = WakeAudioBuffer()
        buffer.offer(ByteArray(3_200) { 1 }, 0L)
        // Stale audio is never replayed into a later session.
        assertTrue(
            buffer.drain(WakeAudioBuffer.TTL_MS + 1).isEmpty()
        )
        buffer.offer(ByteArray(3_200) { 1 }, 0L)
        buffer.offer(ByteArray(6_400) { 2 }, 100L)
        val drained = buffer.drain(200L)
        assertEquals(6_400, drained.sumOf { it.size })
        assertTrue(drained.all { chunk ->
            chunk.all { it == 2.toByte() }
        })
        buffer.offer(ByteArray(3_200), 0L)
        buffer.clear()
        assertEquals(0, buffer.pendingBytes)
    }

    // ---- Defaults / config / battery -----------------------------

    @Test
    fun defaults_threshold058Step100ms() {
        assertEquals(0.55f, WakeWordConstants.THRESHOLD)
        assertEquals(0.30f, WakeWordConstants.MIN_THRESHOLD)
        assertEquals(0.90f, WakeWordConstants.MAX_THRESHOLD)
        assertEquals(3500L, WakeWordConstants.COOLDOWN_MS)
        assertEquals(1_200L, WakeWordConstants.ECHO_COOLDOWN_MS)
        assertEquals(2, WakeWordConstants.CONSECUTIVE_HITS)
        assertEquals(2, WakeWordConstants.ENERGY_GATE_FRAMES)
        val stepMs = WakeWordConstants.STEP_SAMPLES * 1000 /
            WakeWordConstants.SAMPLE_RATE
        assertTrue(stepMs in 80..160)
        assertEquals(0.55f, WakeWordConfig().threshold)
        assertEquals(1600, WakeWordConfig().stepSamples)
        val prefs = ShadowPreferences(
            cursorTheme = "MINIMAL_WHITE",
            safetyStrictMode = true,
            onboardingCompleted = false,
            voicePreset = "Kore",
            liveModel = "gemini-live-1"
        )
        assertEquals(0.55f, prefs.wakeThreshold)
    }

    @Test
    fun config_staleStepFallsBackThresholdPolicy() {
        val stale = WakeWordConfig.parse(
            """{"step_samples": 4000, "threshold": 0.72}"""
        )
        assertEquals(1600, stale.stepSamples)
        // v1.5.21: config threshold never overrides 0.58.
        assertEquals(0.55f, stale.threshold)
        val inRange = WakeWordConfig.parse(
            """{"step_samples": 2560, "threshold": 0.30}"""
        )
        assertEquals(2560, inRange.stepSamples)
        assertEquals(0.55f, inRange.threshold)
        // Even a stricter bundled config (0.80/0.90) does not
        // restore the old default; the user slider governs.
        val stricter = WakeWordConfig.parse(
            """{"threshold": 0.90}"""
        )
        assertEquals(0.55f, stricter.threshold)
    }

    @Test
    fun batteryGuard_atOrBelow15Pauses() {
        assertEquals(15, InvocationLogic.batteryPercent(15, 100))
        assertEquals(50, InvocationLogic.batteryPercent(1, 2))
        assertEquals(-1, InvocationLogic.batteryPercent(-1, -1))
        assertTrue(InvocationLogic.isLowBattery(15))
        assertTrue(InvocationLogic.isLowBattery(0))
        assertFalse(InvocationLogic.isLowBattery(16))
        assertFalse(InvocationLogic.isLowBattery(-1))
    }
}
