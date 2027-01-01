package com.shadow.agent

import com.shadow.agent.live.LiveMicVadGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.27 Step 1: Live mic VAD gate ("apne aap bolna").
 * Silent/ambient frames never reach the WebSocket, speech
 * opens only after 3 consecutive above-threshold frames
 * with the 300 ms pre-roll emitted, Nova's own playback
 * hard-mutes the mic for the whole playback + 900 ms echo
 * tail, and a constant fan bed is learned as noise floor
 * instead of holding the gate open.
 */
class V1527VadGateTest {

    /** 100 ms PCM16 frame whose RMS is exactly [rms]. */
    private fun frame(rms: Float): ByteArray {
        val sample = (rms * 32768f).toInt()
            .coerceIn(-32768, 32767)
        val bytes = ByteArray(3200)
        var i = 0
        while (i + 1 < bytes.size) {
            bytes[i] = (sample and 0xFF).toByte()
            bytes[i + 1] = (sample shr 8).toByte()
            i += 2
        }
        return bytes
    }

    private fun rmsOf(frame: ByteArray): Float =
        LiveMicVadGate.pcmRms(frame)

    /** Feeds [levels] 100 ms apart from [startMs]. */
    private fun feed(
        gate: LiveMicVadGate,
        levels: List<Float>,
        startMs: Long = 0L,
        playbackEndsAtMs: Long = 0L
    ): List<LiveMicVadGate.Result> = levels.mapIndexed {
        index, level ->
        gate.process(
            frame(level),
            startMs + index * LiveMicVadGate.FRAME_MS,
            playbackEndsAtMs
        )
    }

    /** Opens the gate with varying speech; returns gate. */
    private fun openedGate(): LiveMicVadGate {
        val gate = LiveMicVadGate()
        feed(gate, listOf(0.020f, 0.030f, 0.025f))
        assertTrue(gate.isOpen)
        return gate
    }

    // ---- Silence / ambient dropped, floor learned -------

    @Test
    fun silentFramesDropped_floorIsRollingMedian() {
        val gate = LiveMicVadGate()
        val results = feed(gate, listOf(0.001f, 0.002f, 0.003f))
        results.forEach {
            assertTrue(it.framesToSend.isEmpty())
            assertFalse(it.gateOpen)
            assertFalse(it.muted)
        }
        // Median of silent RMS [0.001, 0.002, 0.003].
        assertEquals(0.002f, gate.noiseFloor(), 0.0001f)
        // max(MIN_SPEECH_RMS, floor * 2.8) = 0.0056.
        assertEquals(
            0.002f * LiveMicVadGate.NOISE_FLOOR_FACTOR,
            gate.threshold(), 0.0001f
        )
        assertTrue(
            gate.threshold() > LiveMicVadGate.MIN_SPEECH_RMS
        )
    }

    @Test
    fun ambientBelowMinSpeechRmsDropped() {
        val gate = LiveMicVadGate()
        val results = feed(
            gate,
            listOf(0.0008f, 0.0015f, 0.0020f, 0.0012f, 0.0028f)
        )
        results.forEach {
            assertTrue(it.framesToSend.isEmpty())
        }
        assertFalse(gate.isOpen)
    }

    @Test
    fun ambientAboveMinButBelowFloorFactorDropped() {
        val gate = LiveMicVadGate()
        // Learn a ~0.002 room floor (varying, not a bed).
        feed(
            gate,
            List(10) { if (it % 2 == 0) 0.0017f else 0.0023f }
        )
        assertEquals(0.002f, gate.noiseFloor(), 0.0002f)
        // 0.004+ clears MIN_SPEECH_RMS but not floor*2.8.
        val results = feed(
            gate, listOf(0.0040f, 0.0046f, 0.0041f, 0.0048f),
            startMs = 1000L
        )
        results.forEach {
            assertTrue(it.framesToSend.isEmpty())
            assertFalse(it.gateOpen)
        }
    }

    // ---- Speech opens after 3 consecutive + pre-roll ----

    @Test
    fun speechOpensAfter3Consecutive_preRollEmitted() {
        val gate = LiveMicVadGate()
        val ambient = listOf(0.0010f, 0.0012f, 0.0008f)
        feed(gate, ambient).forEach {
            assertTrue(it.framesToSend.isEmpty())
        }
        val speech = listOf(0.020f, 0.030f, 0.025f)
        val first = gate.process(frame(speech[0]), 300L)
        val second = gate.process(frame(speech[1]), 400L)
        assertTrue(first.framesToSend.isEmpty())
        assertTrue(second.framesToSend.isEmpty())
        assertFalse(gate.isOpen)

        val third = gate.process(frame(speech[2]), 500L)
        assertTrue(third.gateOpen)
        // 300 ms pre-roll + 3 trigger frames, in order, so
        // the first syllable is not clipped.
        assertEquals(
            LiveMicVadGate.PRE_ROLL_FRAMES +
                LiveMicVadGate.REQUIRED_CONSECUTIVE_FRAMES,
            third.framesToSend.size
        )
        (ambient + speech).forEachIndexed { index, level ->
            assertEquals(
                level, rmsOf(third.framesToSend[index]),
                0.0005f
            )
        }
        // Once open, speech frames pass one by one.
        val next = gate.process(frame(0.035f), 600L)
        assertEquals(1, next.framesToSend.size)
        assertTrue(next.gateOpen)
    }

    @Test
    fun candidateRunResetBySilentFrame() {
        val gate = LiveMicVadGate()
        val results = feed(
            gate,
            listOf(0.020f, 0.030f, 0.001f, 0.025f, 0.035f)
        )
        results.forEach {
            assertTrue(it.framesToSend.isEmpty())
        }
        assertFalse(gate.isOpen)
        val third = gate.process(frame(0.028f), 500L)
        assertTrue(third.gateOpen)
        assertTrue(third.framesToSend.isNotEmpty())
    }

    @Test
    fun constantFanBedForceClosedAndLearned() {
        val gate = LiveMicVadGate()
        // Fan at RMS 0.008: above MIN_SPEECH_RMS, constant.
        val results = feed(gate, List(25) { 0.008f })
        // Whatever leaked while the bed was being proven,
        // the gate ends closed and stays closed on the fan.
        results.takeLast(10).forEach {
            assertTrue(it.framesToSend.isEmpty())
            assertFalse(it.gateOpen)
        }
        assertFalse(gate.isOpen)
        assertEquals(0.008f, gate.noiseFloor(), 0.0005f)
        assertEquals(
            0.008f * LiveMicVadGate.NOISE_FLOOR_FACTOR,
            gate.threshold(), 0.001f
        )
        // Real (varying, louder) speech over the fan opens.
        val speech = feed(
            gate, listOf(0.030f, 0.042f, 0.035f),
            startMs = 2500L
        )
        assertTrue(speech[0].framesToSend.isEmpty())
        assertTrue(speech[1].framesToSend.isEmpty())
        assertTrue(speech[2].gateOpen)
        assertTrue(speech[2].framesToSend.isNotEmpty())
    }

    // ---- Hard mute: playback + 900 ms echo tail ---------

    @Test
    fun hardMuteDuringPlaybackAndTail_thenResumes() {
        val gate = openedGate()
        val floorBefore = gate.noiseFloor()
        // Nova plays until t=5000; loud echo at the mic.
        val echo = listOf(0.050f, 0.065f, 0.045f, 0.060f)
        echo.forEachIndexed { index, level ->
            val result = gate.process(
                frame(level), 4600L + index * 100L,
                playbackEndsAtMs = 5000L
            )
            assertTrue(result.muted)
            assertTrue(result.framesToSend.isEmpty())
            assertFalse(result.gateOpen)
        }
        // 900 ms echo tail: t=5100..5800 still muted.
        for (t in 5100L..5800L step 100L) {
            val result = gate.process(
                frame(0.040f), t, playbackEndsAtMs = 5000L
            )
            assertTrue("t=$t must stay muted", result.muted)
            assertTrue(result.framesToSend.isEmpty())
        }
        // Echo never poisoned the noise floor.
        assertEquals(floorBefore, gate.noiseFloor(), 0.0001f)

        // t=5900 = end + 900: mute lifted, but speech must
        // still prove itself with 3 consecutive frames.
        val resume = listOf(0.020f, 0.030f, 0.025f)
        val r1 = gate.process(frame(resume[0]), 5900L, 5000L)
        val r2 = gate.process(frame(resume[1]), 6000L, 5000L)
        assertFalse(r1.muted)
        assertTrue(r1.framesToSend.isEmpty())
        assertTrue(r2.framesToSend.isEmpty())
        val r3 = gate.process(frame(resume[2]), 6100L, 5000L)
        assertTrue(r3.gateOpen)
        // Only post-tail frames are emitted: no echo frame
        // survived in the pre-roll ring.
        assertEquals(3, r3.framesToSend.size)
        resume.forEachIndexed { index, level ->
            assertEquals(
                level, rmsOf(r3.framesToSend[index]), 0.0005f
            )
        }
    }

    @Test
    fun muteClearsCandidateRunAndPreRoll() {
        val gate = LiveMicVadGate()
        feed(gate, listOf(0.020f, 0.030f)) // candidate run 2
        val muted = gate.process(
            frame(0.060f), 200L, playbackEndsAtMs = 1000L
        )
        assertTrue(muted.muted)
        // After the tail the run restarts from zero.
        val after = feed(
            gate, listOf(0.025f, 0.035f), startMs = 1900L,
            playbackEndsAtMs = 1000L
        )
        after.forEach { assertTrue(it.framesToSend.isEmpty()) }
        val third = gate.process(frame(0.028f), 2100L, 1000L)
        assertTrue(third.gateOpen)
        assertEquals(3, third.framesToSend.size)
    }

    // ---- Hangover / endpointing --------------------------

    @Test
    fun hangoverSendsTrailingSilenceThenCloses() {
        val gate = openedGate()
        var t = 300L
        repeat(LiveMicVadGate.HANGOVER_FRAMES) {
            val result = gate.process(frame(0.0005f), t)
            t += 100L
            assertEquals(1, result.framesToSend.size)
            assertTrue(result.gateOpen)
        }
        val closed = gate.process(frame(0.0005f), t)
        assertTrue(closed.framesToSend.isEmpty())
        assertFalse(closed.gateOpen)
        // Silence after close is dropped, not streamed.
        val after = gate.process(frame(0.0005f), t + 100L)
        assertTrue(after.framesToSend.isEmpty())
    }

    @Test
    fun softTrailingFrameResetsHangover() {
        val gate = openedGate()
        var t = 300L
        repeat(5) {
            gate.process(frame(0.0005f), t); t += 100L
        }
        // Soft syllable above the close threshold passes
        // and resets the hangover.
        val soft = gate.process(frame(0.0025f), t); t += 100L
        assertEquals(1, soft.framesToSend.size)
        assertTrue(soft.gateOpen)
        repeat(LiveMicVadGate.HANGOVER_FRAMES) {
            val result = gate.process(frame(0.0005f), t)
            t += 100L
            assertEquals(1, result.framesToSend.size)
        }
        assertFalse(gate.process(frame(0.0005f), t).gateOpen)
    }

    // ---- Reset / RMS --------------------------------------

    @Test
    fun resetClearsOpenStateKeepsNoiseFloor() {
        val gate = LiveMicVadGate()
        feed(gate, listOf(0.001f, 0.002f, 0.003f))
        feed(
            gate, listOf(0.020f, 0.030f, 0.025f),
            startMs = 300L
        )
        assertTrue(gate.isOpen)
        gate.reset()
        assertFalse(gate.isOpen)
        assertEquals(0.002f, gate.noiseFloor(), 0.0001f)
        // A lone loud frame after reset is only a candidate.
        val result = gate.process(frame(0.030f), 1000L)
        assertTrue(result.framesToSend.isEmpty())
    }

    @Test
    fun pcmRmsExact() {
        assertEquals(0f, LiveMicVadGate.pcmRms(ByteArray(0)), 0f)
        assertEquals(
            0f, LiveMicVadGate.pcmRms(ByteArray(3200)), 0f
        )
        assertEquals(0.5f, rmsOf(frame(0.5f)), 0.001f)
        assertEquals(
            LiveMicVadGate.MIN_SPEECH_RMS,
            rmsOf(frame(LiveMicVadGate.MIN_SPEECH_RMS)),
            0.0001f
        )
    }
}
