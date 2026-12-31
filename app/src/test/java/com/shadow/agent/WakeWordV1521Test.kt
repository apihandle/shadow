package com.shadow.agent

import com.shadow.agent.core.PreferencesStore
import com.shadow.agent.invocation.InvocationLogic
import com.shadow.agent.invocation.SilentSourceDetector
import com.shadow.agent.invocation.SleepCommandLogic
import com.shadow.agent.invocation.SoftVoiceAgc
import com.shadow.agent.invocation.SoftVoiceBoost
import com.shadow.agent.invocation.WakeAudioSourceLogic
import com.shadow.agent.invocation.WakeDispatchLogic
import com.shadow.agent.invocation.WakeHitTracker
import com.shadow.agent.invocation.WakePauseLogic
import com.shadow.agent.invocation.WakeWordConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v1.5.21 wake fix: quiet-voice gain normalization toward
 * RMS ~0.25 with silence-floor clamp, 1-strong / 2-hit
 * trigger at default 0.58, foreground dispatch decision,
 * VOICE_RECOGNITION -> MIC silent fallback, screen-off FGS
 * listening, 800 ms echo cooldown. Pure logic only.
 */
class WakeWordV1521Test {

    /** Sine window with the given RMS (peak = rms * sqrt2). */
    private fun sineWindow(rms: Double): FloatArray {
        val amp = rms * sqrt(2.0)
        return FloatArray(WakeWordConstants.WINDOW_SAMPLES) { i ->
            (amp * sin(2.0 * PI * 440.0 * i / 16000.0)).toFloat()
        }
    }

    // ---- Quiet-voice gain normalization ------------------------

    @Test
    fun agc_quietVoiceNormalizedToward025() {
        // Quiet speech RMS 0.01 in a quiet room (floor 0.001):
        // desired gain 25x is inside the SOFT cap (31.62x) and
        // the noise ceiling (0.04 / 0.001 = 40x), peak cap is
        // far away, so the window lands on the 0.25 target.
        val result = SoftVoiceAgc.normalize(
            sineWindow(0.01), noiseFloor = 0.001,
            SoftVoiceBoost.SOFT
        )
        assertEquals(0.01, result.rawRms, 0.0005)
        assertEquals(25.0, result.gain, 0.5)
        assertEquals(0.25, result.normalizedRms, 0.01)
        assertFalse(result.noiseFloorClamped)
    }

    @Test
    fun agc_veryQuietVoiceGainCappedNotExploding() {
        // Whisper RMS 0.002, floor 0.0005, EXTRA_SOFT: desired
        // 125x, preset caps at 63.10x -> RMS ~0.126, no clip.
        val result = SoftVoiceAgc.normalize(
            sineWindow(0.002), noiseFloor = 0.0005,
            SoftVoiceBoost.EXTRA_SOFT
        )
        assertEquals(63.10, result.gain, 0.01)
        assertEquals(0.126, result.normalizedRms, 0.005)
        assertTrue(result.samples.all { it in -1f..1f })
    }

    @Test
    fun agc_silenceFloorClampNeverBoostsSilenceOrBed() {
        // Digital silence and sub-floor room tone: no gain.
        val silence = SoftVoiceAgc.normalize(
            FloatArray(24000), noiseFloor = 0.001,
            SoftVoiceBoost.EXTRA_SOFT
        )
        assertEquals(1.0, silence.gain, 0.0)
        val roomTone = SoftVoiceAgc.normalize(
            sineWindow(0.0004), noiseFloor = 0.0003,
            SoftVoiceBoost.EXTRA_SOFT
        )
        assertEquals(1.0, roomTone.gain, 0.0)
        // Window that IS the noise bed: no gain either.
        val bed = SoftVoiceAgc.normalize(
            sineWindow(0.004), noiseFloor = 0.004,
            SoftVoiceBoost.SOFT
        )
        assertEquals(1.0, bed.gain, 0.0)
    }

    @Test
    fun agc_noiseFloorClampsGainOverFan() {
        // Speech RMS 0.02 over fan floor 0.01: desired 12.5x
        // would raise the bed to 0.125; ceiling 0.04 caps
        // gain at 4x.
        val (gain, clamped) = SoftVoiceAgc.gainFor(
            rawRms = 0.02, peak = 0.06, noiseFloor = 0.01,
            preset = SoftVoiceBoost.SOFT
        )
        assertTrue(clamped)
        assertEquals(4.0, gain, 1e-9)
        assertTrue(gain * 0.01 <= SoftVoiceAgc.NOISE_CEILING_RMS)
    }

    @Test
    fun agc_peakCapPreventsClipping() {
        // Spiky quiet window: RMS 0.01 but peak 0.50. Peak
        // ceiling 0.98 caps gain at 1.96x, far below the
        // 25x RMS desire — transients never hard-clip.
        val (gain, _) = SoftVoiceAgc.gainFor(
            rawRms = 0.01, peak = 0.50, noiseFloor = 0.001,
            preset = SoftVoiceBoost.SOFT
        )
        assertEquals(1.96, gain, 1e-9)
        assertTrue(gain * 0.50 <= SoftVoiceAgc.PEAK_CEILING + 1e-9)
    }

    @Test
    fun agc_loudVoiceScaledDownToTarget() {
        val result = SoftVoiceAgc.normalize(
            sineWindow(0.50), noiseFloor = 0.001,
            SoftVoiceBoost.SOFT
        )
        assertTrue(result.gain < 1.0)
        assertEquals(0.25, result.normalizedRms, 0.01)
    }

    @Test
    fun gateFloors_loweredPerPreset() {
        assertEquals(0.0035, WakeWordConstants.RMS_GATE_THRESHOLD, 0.0)
        assertEquals(0.0035, SoftVoiceBoost.OFF.gateFloorRms, 0.0)
        assertEquals(0.0020, SoftVoiceBoost.SOFT.gateFloorRms, 0.0)
        assertEquals(
            0.0012, SoftVoiceBoost.EXTRA_SOFT.gateFloorRms, 0.0
        )
        assertEquals(
            0.25, WakeWordConstants.NORMALIZE_TARGET_RMS, 0.0
        )
    }

    // ---- 1-strong / 2-hit trigger ------------------------------

    @Test
    fun trigger_oneStrongHitAtThresholdPlus010() {
        val tracker = WakeHitTracker()
        assertEquals(0.55f, tracker.threshold)
        assertEquals(0.65f, tracker.strongThreshold, 0.001f)
        // Just below strong: counts as hit 1 only.
        assertFalse(tracker.feed(0.64f, 0L))
        assertEquals(1, tracker.consecutiveRun)
        // Strong hit triggers immediately (also as hit 2).
        assertTrue(tracker.feed(0.65f, 100L))
        // After cooldown, a lone strong hit triggers alone.
        assertTrue(tracker.feed(0.65f, 3600L))
    }

    @Test
    fun trigger_twoConsecutiveNonStrongHits() {
        val tracker = WakeHitTracker()
        assertFalse(tracker.feed(0.58f, 0L))
        assertFalse(tracker.feed(0.54f, 100L)) // break the run
        assertFalse(tracker.feed(0.58f, 200L))
        assertTrue(tracker.feed(0.62f, 300L))
    }

    @Test
    fun trigger_cooldownBlocksEvenStrongHits() {
        val tracker = WakeHitTracker()
        assertTrue(tracker.feed(0.90f, 0L))
        assertFalse(tracker.feed(0.99f, 1000L))
        assertFalse(tracker.feed(0.99f, 3499L))
        assertTrue(tracker.feed(0.99f, 3500L))
    }

    @Test
    fun trigger_customThresholdStrongMargin() {
        // Slider extremes: strong = threshold + 0.10, capped 1.
        val low = WakeHitTracker(threshold = 0.35f)
        assertEquals(0.45f, low.strongThreshold, 0.001f)
        assertTrue(low.feed(0.45f, 0L))
        val high = WakeHitTracker(threshold = 0.90f)
        assertEquals(1.0f, high.strongThreshold, 0.001f)
        assertFalse(high.feed(0.99f, 0L)) // non-strong hit 1
        assertTrue(high.feed(0.90f, 100L)) // hit 2
    }

    @Test
    fun prefs_migrationAndExplicitPreserved() {
        assertEquals(
            0.55f, PreferencesStore.sanitizeWakeThreshold(null)
        )
        assertEquals(
            0.55f, PreferencesStore.sanitizeWakeThreshold(0.80f)
        )
        assertEquals(
            0.80f,
            PreferencesStore.sanitizeWakeThreshold(
                0.80f, userSet = true
            )
        )
        assertEquals(0.30f, PreferencesStore.MIN_WAKE_THRESHOLD)
        assertEquals(0.90f, PreferencesStore.MAX_WAKE_THRESHOLD)
        assertEquals(0.55f, PreferencesStore.DEFAULT_WAKE_THRESHOLD)
    }

    // ---- Foreground dispatch decision --------------------------

    @Test
    fun dispatch_foregroundStartsLiveInHomeNoOverlay() {
        val d = WakeDispatchLogic.decide(
            mainActivityForeground = true,
            screenOn = true, deviceLocked = false
        )
        assertEquals(WakeDispatchLogic.Route.HOME_LIVE, d.route)
        assertTrue(d.startLiveInHome)
        assertFalse(d.showExternalOverlay)
        assertFalse(d.acquireWakeLock)
    }

    @Test
    fun dispatch_backgroundUsesCompactOverlay() {
        val d = WakeDispatchLogic.decide(
            mainActivityForeground = false,
            screenOn = true, deviceLocked = false
        )
        assertEquals(
            WakeDispatchLogic.Route.COMPACT_OVERLAY, d.route
        )
        assertTrue(d.showExternalOverlay)
        assertFalse(d.startLiveInHome)
        assertFalse(d.acquireWakeLock)
    }

    @Test
    fun dispatch_screenOffOrLockedOverlayPlusWakeLock() {
        val off = WakeDispatchLogic.decide(
            mainActivityForeground = false,
            screenOn = false, deviceLocked = true
        )
        assertEquals(
            WakeDispatchLogic.Route.COMPACT_OVERLAY, off.route
        )
        assertTrue(off.acquireWakeLock)
        // Foreground flag alone never wins over a locked /
        // dark screen (stale foreground state).
        val stale = WakeDispatchLogic.decide(
            mainActivityForeground = true,
            screenOn = false, deviceLocked = false
        )
        assertEquals(
            WakeDispatchLogic.Route.COMPACT_OVERLAY, stale.route
        )
        assertTrue(stale.acquireWakeLock)
        val locked = WakeDispatchLogic.decide(
            mainActivityForeground = true,
            screenOn = true, deviceLocked = true
        )
        assertEquals(
            WakeDispatchLogic.Route.COMPACT_OVERLAY, locked.route
        )
        assertTrue(locked.acquireWakeLock)
    }

    // ---- Source fallback / screen-off FGS / echo ---------------

    @Test
    fun source_voiceRecognitionFirstMicFallbackOnZeroRms() {
        assertEquals(
            listOf(
                WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION,
                WakeAudioSourceLogic.SOURCE_MIC
            ),
            WakeAudioSourceLogic.ORDERED_SOURCES
        )
        val detector = SilentSourceDetector()
        val vr = WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
        // 9 zero frames: not yet. 10th: fall back (v1.5.22).
        repeat(9) {
            assertFalse(detector.feed(0.0, vr, false))
        }
        assertTrue(detector.feed(0.0, vr, false))
        // A non-zero frame resets the run (quiet room != dead).
        val detector2 = SilentSourceDetector()
        repeat(9) { detector2.feed(0.0, vr, false) }
        assertFalse(detector2.feed(0.001, vr, false))
        repeat(9) {
            assertFalse(detector2.feed(0.0, vr, false))
        }
        assertTrue(detector2.feed(0.0, vr, false))
        // Never falls back from MIC, or twice.
        val detector3 = SilentSourceDetector()
        repeat(20) {
            assertFalse(
                detector3.feed(
                    0.0, WakeAudioSourceLogic.SOURCE_MIC, false
                )
            )
            assertFalse(detector3.feed(0.0, vr, true))
        }
    }

    @Test
    fun screenOff_fgsKeepsListeningGuardsStillApply() {
        fun env(
            screen: Boolean, fgs: Boolean, battery: Int = 80,
            saver: Boolean = false, call: Boolean = false
        ) = InvocationLogic.WakeEnvironment(
            userOptIn = true, batteryPercent = battery,
            charging = false, batterySaverOn = saver,
            inCall = call, screenOn = screen,
            foregroundServiceEnabled = fgs
        )
        assertEquals(
            InvocationLogic.WakeDecision.READY,
            InvocationLogic.wakeDecision(env(false, fgs = true))
        )
        assertEquals(
            InvocationLogic.WakeDecision
                .SCREEN_OFF_NOT_CHARGING,
            InvocationLogic.wakeDecision(env(false, fgs = false))
        )
        assertEquals(
            InvocationLogic.WakeDecision.LOW_BATTERY,
            InvocationLogic.wakeDecision(
                env(false, fgs = true, battery = 15)
            )
        )
        assertEquals(
            InvocationLogic.WakeDecision.BATTERY_SAVER,
            InvocationLogic.wakeDecision(
                env(false, fgs = true, saver = true)
            )
        )
        assertEquals(
            InvocationLogic.WakeDecision.IN_CALL,
            InvocationLogic.wakeDecision(
                env(false, fgs = true, call = true)
            )
        )
    }

    @Test
    fun echo_pauseWhileSpeakingPlus800msThenRearm() {
        assertEquals(800L, WakeWordConstants.ECHO_COOLDOWN_MS)
        val ended = 50_000L
        assertEquals(
            WakePauseLogic.Reason.SPEAKING,
            WakePauseLogic.reason(
                sessionActive = false, speaking = true,
                overlayVisible = false, nowMs = ended,
                speechEndedAtMs = null
            )
        )
        assertEquals(
            WakePauseLogic.Reason.ECHO_COOLDOWN,
            WakePauseLogic.reason(
                sessionActive = false, speaking = false,
                overlayVisible = false, nowMs = ended + 799L,
                speechEndedAtMs = ended
            )
        )
        // Re-armed once the echo tail passes (session end /
        // sleep re-arm both funnel through this decision).
        assertEquals(
            WakePauseLogic.Reason.NONE,
            WakePauseLogic.reason(
                sessionActive = false, speaking = false,
                overlayVisible = false, nowMs = ended + 800L,
                speechEndedAtMs = ended
            )
        )
        assertEquals(1_000L, SleepCommandLogic.REARM_COOLDOWN_MS)
    }
}
