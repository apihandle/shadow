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
    fun agc_quietVoiceNormalizedToward006() {
        // Quiet speech RMS 0.01 in a quiet room (floor 0.001):
        // v1.5.24 training parity: gain 6x lands the phrase
        // on the 0.06 target (was 0.25, +12 dB off parity).
        val result = SoftVoiceAgc.normalize(
            sineWindow(0.01), noiseFloor = 0.001,
            SoftVoiceBoost.SOFT
        )
        assertEquals(0.01, result.rawRms, 0.0005)
        assertEquals(6.0, result.gain, 0.1)
        assertEquals(0.06, result.normalizedRms, 0.005)
        assertFalse(result.noiseFloorClamped)
    }

    @Test
    fun agc_veryQuietVoiceGainCappedNotExploding() {
        // Whisper RMS 0.002, floor 0.0005, EXTRA_SOFT:
        // desired 30x to parity, inside the 63.10x cap.
        val result = SoftVoiceAgc.normalize(
            sineWindow(0.002), noiseFloor = 0.0005,
            SoftVoiceBoost.EXTRA_SOFT
        )
        assertEquals(30.0, result.gain, 0.5)
        assertEquals(0.06, result.normalizedRms, 0.005)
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
        // Speech RMS 0.02 over fan floor 0.01: desired 3x
        // would raise the bed to 0.03; ceiling 0.02 caps
        // gain at 2x.
        val (gain, clamped) = SoftVoiceAgc.gainFor(
            rawRms = 0.02, peak = 0.06, noiseFloor = 0.01,
            preset = SoftVoiceBoost.SOFT
        )
        assertTrue(clamped)
        assertEquals(2.0, gain, 1e-9)
        assertTrue(gain * 0.01 <= SoftVoiceAgc.NOISE_CEILING_RMS)
    }

    @Test
    fun agc_peakCapPreventsClipping() {
        // Spiky quiet window: RMS 0.01 but peak 0.50. Peak
        // ceiling 0.98 caps gain at 1.96x, below the 6x RMS
        // desire — transients never hard-clip.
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
        assertEquals(0.06, result.normalizedRms, 0.005)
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
            0.06, WakeWordConstants.NORMALIZE_TARGET_RMS, 0.0
        )
    }

    // ---- 1-strong / 2-hit trigger ------------------------------

    @Test
    fun trigger_oneStrongHitAtThresholdPlus020() {
        val tracker = WakeHitTracker()
        assertEquals(0.55f, tracker.threshold)
        // v1.5.24: single-peak margin 0.20 (was 0.10).
        assertEquals(0.75f, tracker.strongThreshold, 0.001f)
        // A lone 0.65 peak is hit 1 only, never a wake.
        assertFalse(tracker.feed(0.65f, 0L))
        assertEquals(1, tracker.consecutiveRun)
        assertFalse(tracker.feed(0.54f, 50L)) // reset
        // Strong hit triggers immediately.
        assertTrue(tracker.feed(0.75f, 100L))
        // After cooldown, a lone strong hit triggers alone.
        assertTrue(tracker.feed(0.75f, 3600L))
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
        // Slider extremes: strong = threshold + 0.20, capped 1.
        val low = WakeHitTracker(threshold = 0.35f)
        assertEquals(0.55f, low.strongThreshold, 0.001f)
        assertTrue(low.feed(0.55f, 0L))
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
        // Hard guard (v1.5.26): foreground Nova NEVER gets
        // the external overlay, whatever the screen/lock
        // reading; the wake lock only lights the display.
        val stale = WakeDispatchLogic.decide(
            mainActivityForeground = true,
            screenOn = false, deviceLocked = false
        )
        assertEquals(
            WakeDispatchLogic.Route.HOME_LIVE, stale.route
        )
        assertFalse(stale.showExternalOverlay)
        assertTrue(stale.acquireWakeLock)
        val locked = WakeDispatchLogic.decide(
            mainActivityForeground = true,
            screenOn = true, deviceLocked = true
        )
        assertEquals(
            WakeDispatchLogic.Route.HOME_LIVE, locked.route
        )
        assertFalse(locked.showExternalOverlay)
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
    fun echo_pauseWhileSpeakingPlus1200msThenRearm() {
        assertEquals(1_200L, WakeWordConstants.ECHO_COOLDOWN_MS)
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
                overlayVisible = false, nowMs = ended + 1_199L,
                speechEndedAtMs = ended
            )
        )
        // Re-armed once the echo tail passes (session end /
        // sleep re-arm both funnel through this decision).
        assertEquals(
            WakePauseLogic.Reason.NONE,
            WakePauseLogic.reason(
                sessionActive = false, speaking = false,
                overlayVisible = false, nowMs = ended + 1_200L,
                speechEndedAtMs = ended
            )
        )
        assertEquals(1_000L, SleepCommandLogic.REARM_COOLDOWN_MS)
    }
}
