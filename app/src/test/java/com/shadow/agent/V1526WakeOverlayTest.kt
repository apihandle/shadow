package com.shadow.agent

import com.shadow.agent.invocation.EchoCooldownTracker
import com.shadow.agent.invocation.EnergyGate
import com.shadow.agent.invocation.InvocationLogic
import com.shadow.agent.invocation.SleepCommandLogic
import com.shadow.agent.invocation.SoftVoiceBoost
import com.shadow.agent.invocation.VoiceStopLogic
import com.shadow.agent.invocation.WakeDispatchLogic
import com.shadow.agent.invocation.WakePauseLogic
import com.shadow.agent.invocation.WakeWordConstants
import com.shadow.agent.overlay.MainForegroundLogic
import com.shadow.agent.overlay.OverlaySheetLogic
import com.shadow.agent.overlay.OverlayVisibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.26 wake/overlay hardening, pure logic only:
 * - external dark overlay hard-blocked while MainActivity
 *   is foreground (resumed OR started/visible, so the
 *   pause-before-overlay-launch ordering cannot slip it);
 * - wake hard-paused through Live/TTS speaking plus the
 *   1200 ms post-speech echo cooldown;
 * - silence / constant fan never feed the wake trigger;
 * - manual mic stop = voice-sleep path (stop Live/TTS,
 *   re-arm wake when enabled, never stop the service);
 *   only the Settings toggle OFF stops the service.
 */
class V1526WakeOverlayTest {

    // ---- Overlay hard guard -------------------------------

    @Test
    fun foreground_resumedOrStartedCounts() {
        assertTrue(
            MainForegroundLogic.isForeground(
                mainResumed = true, mainStarted = true
            )
        )
        // Paused by a translucent overlay launch but still
        // started/visible: still foreground, still blocked.
        assertTrue(
            MainForegroundLogic.isForeground(
                mainResumed = false, mainStarted = true
            )
        )
        assertTrue(
            MainForegroundLogic.overlayHardBlocked(
                mainResumed = false, mainStarted = true
            )
        )
        assertFalse(
            MainForegroundLogic.isForeground(
                mainResumed = false, mainStarted = false
            )
        )
    }

    @Test
    fun overlayVisibility_pauseAloneDoesNotClearForeground() {
        // MainActivity lifecycle: start -> resume, then the
        // overlay-launch pause, then stop (background).
        try {
            OverlayVisibility.setMainActivityStarted(true)
            OverlayVisibility.setMainActivityForeground(true)
            assertTrue(OverlayVisibility.isMainActivityForeground())
            // Android pauses Main before creating the
            // translucent Mini Orb activity over it.
            OverlayVisibility.setMainActivityForeground(false)
            assertTrue(
                "started/visible Main must stay foreground",
                OverlayVisibility.isMainActivityForeground()
            )
            assertTrue(
                OverlayVisibility.mainActivityForeground.value
            )
            OverlayVisibility.setMainActivityStarted(false)
            assertFalse(OverlayVisibility.isMainActivityForeground())
            assertFalse(
                OverlayVisibility.mainActivityForeground.value
            )
        } finally {
            // Balanced cleanup whatever failed above: extra
            // decrements clamp at zero.
            OverlayVisibility.setMainActivityForeground(false)
            OverlayVisibility.setMainActivityStarted(false)
        }
    }

    @Test
    fun wakeDispatch_foregroundNeverShowsExternalOverlay() {
        for (screenOn in listOf(true, false)) {
            for (locked in listOf(true, false)) {
                val d = WakeDispatchLogic.decide(
                    mainActivityForeground = true,
                    screenOn = screenOn,
                    deviceLocked = locked
                )
                assertEquals(
                    WakeDispatchLogic.Route.HOME_LIVE, d.route
                )
                assertFalse(d.showExternalOverlay)
                assertTrue(d.startLiveInHome)
                assertEquals(
                    InvocationLogic.WakeEntryRoute.HOME_LIVE,
                    InvocationLogic.wakeEntryRoute(
                        hasApiKey = true,
                        mainActivityForeground = true,
                        screenOn = screenOn,
                        deviceLocked = locked
                    )
                )
            }
        }
        // Background/other app still gets the compact orb.
        val bg = WakeDispatchLogic.decide(
            mainActivityForeground = false,
            screenOn = true, deviceLocked = false
        )
        assertEquals(
            WakeDispatchLogic.Route.COMPACT_OVERLAY, bg.route
        )
        assertTrue(bg.showExternalOverlay)
        assertEquals(
            OverlaySheetLogic.Decision.BLOCKED_MAIN_FOREGROUND,
            OverlaySheetLogic.decide(
                mainActivityForeground = true,
                sheetAlreadyVisible = false
            )
        )
    }

    // ---- Speaking pause + 1200 ms echo cooldown -----------

    @Test
    fun echo_speakingPlus1200msThenRearm() {
        assertEquals(1_200L, WakeWordConstants.ECHO_COOLDOWN_MS)
        val ended = 90_000L
        // Entire speaking period: hard-paused.
        assertEquals(
            WakePauseLogic.Reason.SPEAKING,
            WakePauseLogic.reason(
                sessionActive = false, speaking = true,
                overlayVisible = false, nowMs = ended,
                speechEndedAtMs = null
            )
        )
        // Echo tail: still paused at +1199, free at +1200.
        assertEquals(
            WakePauseLogic.Reason.ECHO_COOLDOWN,
            WakePauseLogic.reason(
                sessionActive = false, speaking = false,
                overlayVisible = false,
                nowMs = ended + 1_199L,
                speechEndedAtMs = ended
            )
        )
        assertEquals(
            WakePauseLogic.Reason.NONE,
            WakePauseLogic.reason(
                sessionActive = false, speaking = false,
                overlayVisible = false,
                nowMs = ended + 1_200L,
                speechEndedAtMs = ended
            )
        )
    }

    @Test
    fun echoTracker_defaultCooldownIs1200FromLastSource() {
        val tracker = EchoCooldownTracker()
        val t0 = 7_000_000L
        tracker.onSpeakingChanged(
            EchoCooldownTracker.Source.LIVE, true, t0
        )
        tracker.onSpeakingChanged(
            EchoCooldownTracker.Source.TTS, true, t0 + 100L
        )
        // Live stops, TTS still speaks: no cooldown stamp.
        val mid = tracker.onSpeakingChanged(
            EchoCooldownTracker.Source.LIVE, false, t0 + 200L
        )
        assertTrue(mid.speaking)
        assertFalse(tracker.inEchoCooldown(t0 + 300L))
        val end = tracker.onSpeakingChanged(
            EchoCooldownTracker.Source.TTS, false, t0 + 400L
        )
        assertFalse(end.speaking)
        assertEquals(t0 + 400L + 1_250L, end.resumeAtMs)
        assertTrue(tracker.inEchoCooldown(t0 + 400L + 1_199L))
        assertFalse(tracker.inEchoCooldown(t0 + 400L + 1_200L))
    }

    // ---- Silence / fan never trigger ----------------------

    @Test
    fun gate_silenceNeverOpens() {
        val gate = EnergyGate(
            minGateRms = SoftVoiceBoost.EXTRA_SOFT.gateFloorRms
        )
        repeat(100) { assertFalse(gate.feed(0.0).open) }
        repeat(100) { assertFalse(gate.feed(0.0004).open) }
    }

    @Test
    fun gate_constantFanClosesAndHitsSuppressed() {
        val gate = EnergyGate(
            minGateRms = SoftVoiceBoost.SOFT.gateFloorRms
        )
        var state = gate.feed(0.008)
        repeat(60) { state = gate.feed(0.008) }
        assertFalse("constant fan must not hold gate", state.open)
        assertTrue(
            "constant bed must suppress trigger hits",
            gate.isConstantLevelAtBed(0.008)
        )
        // Varying speech over the fan: gate opens and hits
        // are not suppressed.
        var opened = false
        for (rms in listOf(0.0095, 0.013, 0.010, 0.016, 0.011)) {
            if (gate.feed(rms).open) opened = true
        }
        assertTrue("speech over fan must open", opened)
        assertFalse(gate.isConstantLevelAtBed(0.016))
    }

    @Test
    fun gate_varyingSpeechNotConstantLevel() {
        val gate = EnergyGate(
            minGateRms = SoftVoiceBoost.SOFT.gateFloorRms
        )
        repeat(20) { gate.feed(0.0005) }
        for (rms in listOf(
            0.003, 0.006, 0.0025, 0.007, 0.004, 0.008,
            0.0035, 0.0065
        )) {
            gate.feed(rms)
            assertFalse(gate.isConstantLevelAtBed(rms))
        }
        assertTrue(gate.isOpen)
    }

    // ---- Manual mic stop = voice-sleep path ---------------

    @Test
    fun manualMicStop_rearmsWakeWhenEnabled() {
        val plan = VoiceStopLogic.plan(
            source = VoiceStopLogic.Source.MANUAL_MIC,
            wakeWordEnabled = true,
            stopOptOutLatched = false,
            liveActive = true
        )
        assertTrue(plan.stopLive)
        assertTrue(plan.stopTts)
        assertTrue(plan.enterStandby)
        assertTrue("wake must re-arm (green dot)", plan.rearmWake)
        assertFalse(
            "mic stop must never stop the wake service",
            plan.stopWakeService
        )
        assertFalse(plan.clearWakeOptIn)
        // Same re-arm condition as the sleep path.
        val sleep = VoiceStopLogic.plan(
            source = VoiceStopLogic.Source.SLEEP_COMMAND,
            wakeWordEnabled = true,
            stopOptOutLatched = false,
            liveActive = true
        )
        assertEquals(sleep.rearmWake, plan.rearmWake)
        assertEquals(sleep.enterStandby, plan.enterStandby)
        assertEquals(sleep.stopWakeService, plan.stopWakeService)
        // Re-arm waits out the full echo cooldown.
        assertTrue(
            VoiceStopLogic.MANUAL_STOP_REARM_DELAY_MS >=
                WakeWordConstants.ECHO_COOLDOWN_MS
        )
        assertTrue(
            SleepCommandLogic.shouldRetryRearm(
                attempt = 1, wakeOptedIn = true,
                standby = true, serviceRunning = false,
                stopOptOutLatched = false
            )
        )
    }

    @Test
    fun manualMicStop_wakeDisabledOrLatchedNoRearm() {
        val disabled = VoiceStopLogic.plan(
            source = VoiceStopLogic.Source.MANUAL_MIC,
            wakeWordEnabled = false,
            stopOptOutLatched = false,
            liveActive = true
        )
        assertTrue(disabled.stopLive)
        assertFalse(disabled.rearmWake)
        assertFalse(disabled.enterStandby)
        assertFalse(disabled.stopWakeService)

        val latched = VoiceStopLogic.plan(
            source = VoiceStopLogic.Source.MANUAL_MIC,
            wakeWordEnabled = true,
            stopOptOutLatched = true,
            liveActive = true
        )
        assertFalse(latched.rearmWake)
        assertFalse(latched.stopWakeService)
        assertFalse(latched.clearWakeOptIn)

        // Dismissing an idle orb re-arms but is not sleep.
        val idle = VoiceStopLogic.plan(
            source = VoiceStopLogic.Source.MANUAL_MIC,
            wakeWordEnabled = true,
            stopOptOutLatched = false,
            liveActive = false
        )
        assertTrue(idle.rearmWake)
        assertFalse(idle.enterStandby)
    }

    @Test
    fun settingsToggleOff_isTheServiceStopPath() {
        val plan = VoiceStopLogic.plan(
            source = VoiceStopLogic.Source.SETTINGS_TOGGLE_OFF,
            wakeWordEnabled = false,
            stopOptOutLatched = false,
            liveActive = true
        )
        assertTrue(plan.stopWakeService)
        assertTrue(plan.clearWakeOptIn)
        assertFalse(plan.rearmWake)
    }
}
