package com.shadow.agent

import com.shadow.agent.core.PreferencesStore
import com.shadow.agent.invocation.WakeAudioSourceLogic
import com.shadow.agent.invocation.WakeAutoStartLogic
import com.shadow.agent.invocation.WakeEngineState
import com.shadow.agent.invocation.WakeModelState
import com.shadow.agent.invocation.WakePauseLogic
import com.shadow.agent.invocation.WakePauseRecoveryLogic
import com.shadow.agent.invocation.WakeReadHealthTracker
import com.shadow.agent.invocation.WakeServiceState
import com.shadow.agent.invocation.WakeWordConstants
import com.shadow.agent.invocation.WakeWordRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.22 wake-word regression fix: auto-start independent of
 * the removed Home Voice card, VOICE_RECOGNITION -> MIC
 * fallback on init failure / 10 zero-or-error reads (then
 * ERROR, never fake Listening), stuck pause-flag recovery,
 * diagnostic state transitions, threshold 0.55 / 0.30-0.90.
 */
class WakeWordV1522Test {

    // ---- Auto-start without Home card -----------------------

    @Test
    fun autostart_enabledAndMicGrantedStarts() {
        assertTrue(
            WakeAutoStartLogic.shouldStart(
                wakeWordEnabled = true,
                recordAudioGranted = true
            )
        )
        assertEquals(
            WakeAutoStartLogic.Decision.START,
            WakeAutoStartLogic.decide(true, true)
        )
    }

    @Test
    fun autostart_optedOutNeverStarts() {
        assertFalse(WakeAutoStartLogic.shouldStart(false, true))
        assertEquals(
            WakeAutoStartLogic.Decision.OPTED_OUT,
            WakeAutoStartLogic.decide(false, true)
        )
    }

    @Test
    fun autostart_noMicPermissionIsDiagnosticNotSilent() {
        assertFalse(WakeAutoStartLogic.shouldStart(true, false))
        assertEquals(
            WakeAutoStartLogic.Decision.NO_MIC_PERMISSION,
            WakeAutoStartLogic.decide(true, false)
        )
    }

    @Test
    fun autostart_stopLatchBlocksRearm() {
        // Bug #16: notification Stop must not re-arm on the
        // next MainActivity.onResume before/without persist.
        assertFalse(
            WakeAutoStartLogic.shouldStart(
                wakeWordEnabled = true,
                recordAudioGranted = true,
                stopOptOutLatched = true
            )
        )
        assertEquals(
            WakeAutoStartLogic.Decision.STOP_LATCHED,
            WakeAutoStartLogic.decide(true, true, true)
        )
    }

    // ---- Source fallback: init / zero / error reads ---------

    @Test
    fun fallback_voiceRecognitionFirstThenMic() {
        assertEquals(
            listOf(
                WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION,
                WakeAudioSourceLogic.SOURCE_MIC
            ),
            WakeAudioSourceLogic.ORDERED_SOURCES
        )
        assertEquals(
            "VOICE_RECOGNITION",
            WakeAudioSourceLogic.sourceName(6)
        )
        assertEquals("MIC", WakeAudioSourceLogic.sourceName(1))
    }

    @Test
    fun fallback_bufferHoldsEightSteps() {
        // v1.5.24: at least 8 capture steps (25,600 B) so a
        // slow inference cannot overrun the HAL buffer.
        assertEquals(
            25600, WakeAudioSourceLogic.bufferSizeBytes(1024)
        )
        assertEquals(
            25600, WakeAudioSourceLogic.bufferSizeBytes(6400)
        )
        assertEquals(
            40000, WakeAudioSourceLogic.bufferSizeBytes(20000)
        )
    }

    @Test
    fun fallback_tenZeroReadsSwitchToMic() {
        val health = WakeReadHealthTracker()
        val vr = WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
        repeat(9) {
            assertEquals(
                WakeReadHealthTracker.Action.CONTINUE,
                health.feed(1600, 0.0, vr, false)
            )
        }
        assertEquals(
            WakeReadHealthTracker.Action.FALLBACK_TO_MIC,
            health.feed(1600, 0.0, vr, false)
        )
    }

    @Test
    fun fallback_tenErrorReadsSwitchToMic() {
        val health = WakeReadHealthTracker()
        val vr = WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
        repeat(9) {
            assertEquals(
                WakeReadHealthTracker.Action.CONTINUE,
                health.feed(-3, 0.0, vr, false)
            )
        }
        assertEquals(
            WakeReadHealthTracker.Action.FALLBACK_TO_MIC,
            health.feed(0, 0.0, vr, false)
        )
    }

    @Test
    fun fallback_mixedZeroAndErrorReadsCountTogether() {
        val health = WakeReadHealthTracker()
        val vr = WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
        repeat(5) { health.feed(-1, 0.0, vr, false) }
        repeat(4) { health.feed(1600, 0.0, vr, false) }
        assertEquals(
            WakeReadHealthTracker.Action.FALLBACK_TO_MIC,
            health.feed(1600, 0.0, vr, false)
        )
    }

    @Test
    fun fallback_goodFrameResetsBadRun() {
        val health = WakeReadHealthTracker()
        val vr = WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION
        repeat(9) { health.feed(1600, 0.0, vr, false) }
        // Quiet room: non-zero mic noise is a good frame.
        assertEquals(
            WakeReadHealthTracker.Action.CONTINUE,
            health.feed(1600, 0.001, vr, false)
        )
        assertEquals(0, health.consecutiveBadReads)
        repeat(9) {
            assertEquals(
                WakeReadHealthTracker.Action.CONTINUE,
                health.feed(-2, 0.0, vr, false)
            )
        }
    }

    @Test
    fun error_tenBadReadsOnMicIsErrorNotListening() {
        // Bug #15: dead capture on MIC -> ERROR state.
        val health = WakeReadHealthTracker()
        val mic = WakeAudioSourceLogic.SOURCE_MIC
        repeat(9) {
            assertEquals(
                WakeReadHealthTracker.Action.CONTINUE,
                health.feed(-3, 0.0, mic, true)
            )
        }
        assertEquals(
            WakeReadHealthTracker.Action.ERROR,
            health.feed(-3, 0.0, mic, true)
        )
    }

    // ---- Stuck pause-flag recovery --------------------------

    @Test
    fun recovery_liveErrorClearsSessionAndSpeaking() {
        val flags = WakePauseRecoveryLogic.reconcile(
            sessionStateName = "ERROR",
            connectingSinceMs = null,
            liveSpeaking = true,
            overlayVisible = false,
            overlayTokenHeld = false,
            nowMs = 100_000L
        )
        assertFalse(flags.sessionActive)
        assertFalse(flags.liveSpeaking)
        // Still inside the echo tail (v1.5.26: 1200 ms) the
        // pause decision is ECHO_COOLDOWN, not NONE.
        assertEquals(
            WakePauseLogic.Reason.ECHO_COOLDOWN,
            WakePauseLogic.reason(
                sessionActive = flags.sessionActive,
                speaking = flags.liveSpeaking,
                overlayVisible = flags.overlayVisible,
                nowMs = 100_000L,
                speechEndedAtMs = 99_000L
            )
        )
        // And the pause decision is NONE once echo tail ends.
        assertEquals(
            WakePauseLogic.Reason.NONE,
            WakePauseLogic.reason(
                sessionActive = flags.sessionActive,
                speaking = flags.liveSpeaking,
                overlayVisible = flags.overlayVisible,
                nowMs = 100_000L,
                speechEndedAtMs = 100_000L -
                    WakeWordConstants.ECHO_COOLDOWN_MS - 1L
            )
        )
    }

    @Test
    fun recovery_disconnectedClearsStuckSession() {
        val flags = WakePauseRecoveryLogic.reconcile(
            "DISCONNECTED", null, true, false, false, 50_000L
        )
        assertFalse(flags.sessionActive)
        assertFalse(flags.liveSpeaking)
    }

    @Test
    fun recovery_staleConnectingDoesNotPauseForever() {
        val fresh = WakePauseRecoveryLogic.reconcile(
            "CONNECTING", 90_000L, false, false, false, 100_000L
        )
        assertTrue(fresh.sessionActive)
        val stale = WakePauseRecoveryLogic.reconcile(
            "CONNECTING", 60_000L, true, false, false, 100_000L
        )
        assertFalse(stale.sessionActive)
        assertFalse(stale.liveSpeaking)
    }

    @Test
    fun recovery_leakedOverlayFlagClears() {
        // Bug #12 companion: visible=true with no token held
        // is a leak, not a reason to pause forever.
        val flags = WakePauseRecoveryLogic.reconcile(
            "DISCONNECTED", null, false,
            overlayVisible = true,
            overlayTokenHeld = false,
            nowMs = 10_000L
        )
        assertFalse(flags.overlayVisible)
        val held = WakePauseRecoveryLogic.reconcile(
            "DISCONNECTED", null, false,
            overlayVisible = true,
            overlayTokenHeld = true,
            nowMs = 10_000L
        )
        assertTrue(held.overlayVisible)
    }

    @Test
    fun recovery_connectedSessionStillPauses() {
        val flags = WakePauseRecoveryLogic.reconcile(
            "CONNECTED", null, true, false, false, 10_000L
        )
        assertTrue(flags.sessionActive)
        assertTrue(flags.liveSpeaking)
    }

    @Test
    fun echoPause_speakingPlus1200msThenRearm() {
        assertEquals(
            WakePauseLogic.Reason.SPEAKING,
            WakePauseLogic.reason(
                false, true, false, 10_000L, null
            )
        )
        assertEquals(
            WakePauseLogic.Reason.ECHO_COOLDOWN,
            WakePauseLogic.reason(
                false, false, false, 11_199L, 10_000L
            )
        )
        assertEquals(
            WakePauseLogic.Reason.NONE,
            WakePauseLogic.reason(
                false, false, false, 11_200L, 10_000L
            )
        )
    }

    // ---- Diagnostic state transitions -----------------------

    @Test
    fun diagnostics_listeningTransition() {
        val s = WakeWordRuntime.listening(
            WakeWordRuntime.Status(),
            WakeAudioSourceLogic.SOURCE_VOICE_RECOGNITION,
            0.55f
        )
        assertEquals(WakeServiceState.RUNNING, s.serviceState)
        assertTrue(s.micCaptureActive)
        assertEquals(
            "ACTIVE(VOICE_RECOGNITION)", s.micCaptureText
        )
        assertEquals(WakeEngineState.LISTENING, s.engineState)
        assertEquals("LISTENING", s.engineStateText)
        assertEquals(WakeModelState.LOADED, s.modelState)
        assertTrue(s.running)
    }

    @Test
    fun diagnostics_pausedTransitionCarriesReason() {
        val s = WakeWordRuntime.paused(
            WakeWordRuntime.Status(),
            "Live session chal raha hai — wake word pause hai",
            0.55f
        )
        assertEquals(WakeServiceState.RUNNING, s.serviceState)
        assertFalse(s.micCaptureActive)
        assertEquals("INACTIVE", s.micCaptureText)
        assertEquals(WakeEngineState.PAUSED, s.engineState)
        assertTrue(
            s.engineStateText.startsWith("PAUSED(Live session")
        )
        assertFalse(s.running)
    }

    @Test
    fun diagnostics_errorTransitionKeepsExactError() {
        val s = WakeWordRuntime.error(
            WakeWordRuntime.Status(),
            "Mic band ho gaya: AudioRecord.read error -3",
            0.55f
        )
        assertEquals(WakeEngineState.ERROR, s.engineState)
        assertEquals("ERROR", s.engineStateText)
        assertEquals(
            "Mic band ho gaya: AudioRecord.read error -3",
            s.lastError
        )
        assertFalse(s.running)
        assertFalse(s.micCaptureActive)
    }

    @Test
    fun diagnostics_modelErrorIsLoadError() {
        val s = WakeWordRuntime.error(
            WakeWordRuntime.Status(),
            "Model load fail: interpreter create failed",
            0.55f,
            modelError = true
        )
        assertEquals(WakeModelState.LOAD_ERROR, s.modelState)
        assertEquals(
            "Model load fail: interpreter create failed",
            s.lastError
        )
    }

    @Test
    fun diagnostics_stoppedTransition() {
        val listening = WakeWordRuntime.listening(
            WakeWordRuntime.Status(), 1, 0.55f
        )
        val s = WakeWordRuntime.stopped(
            listening, "Wake word band hai", 0.55f
        )
        assertEquals(WakeServiceState.STOPPED, s.serviceState)
        assertEquals(WakeEngineState.STOPPED, s.engineState)
        assertFalse(s.micCaptureActive)
        assertNull(s.pauseReason)
        assertEquals(0f, s.liveRms)
        assertEquals(0f, s.liveScore)
    }

    @Test
    fun diagnostics_liveRmsAndScoreMirrorStatus() {
        val s = WakeWordRuntime.Status(
            rms = 0.123f, confidence = 0.42f, threshold = 0.55f
        )
        assertEquals(0.123f, s.liveRms)
        assertEquals(0.42f, s.liveScore)
        assertEquals(0.55f, s.threshold)
    }

    // ---- Threshold default / slider -------------------------

    @Test
    fun threshold_default055Slider030To090() {
        assertEquals(0.55f, WakeWordConstants.THRESHOLD)
        assertEquals(0.30f, WakeWordConstants.MIN_THRESHOLD)
        assertEquals(0.90f, WakeWordConstants.MAX_THRESHOLD)
        assertEquals(
            0.30f, WakeWordConstants.clampThreshold(0.10f), 0f
        )
        assertEquals(
            0.90f, WakeWordConstants.clampThreshold(1.20f), 0f
        )
        assertEquals(0.55f, WakeWordRuntime.Status().threshold)
    }

    @Test
    fun threshold_prefsDefaultAndLegacyMigration() {
        assertEquals(0.55f, PreferencesStore.DEFAULT_WAKE_THRESHOLD)
        assertEquals(0.30f, PreferencesStore.MIN_WAKE_THRESHOLD)
        assertEquals(0.90f, PreferencesStore.MAX_WAKE_THRESHOLD)
        assertEquals(
            0.55f, PreferencesStore.sanitizeWakeThreshold(null)
        )
        // v1.5.21 default migrates; explicit choice sticks.
        assertEquals(
            0.55f, PreferencesStore.sanitizeWakeThreshold(0.58f)
        )
        assertEquals(
            0.58f,
            PreferencesStore.sanitizeWakeThreshold(
                0.58f, userSet = true
            )
        )
        assertEquals(
            0.30f, PreferencesStore.sanitizeWakeThreshold(0.20f)
        )
    }
}
