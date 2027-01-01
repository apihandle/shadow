package com.shadow.agent

import com.shadow.agent.core.PreferencesStore
import com.shadow.agent.invocation.EnergyGate
import com.shadow.agent.invocation.WakeAecLogic
import com.shadow.agent.invocation.WakeHitTracker
import com.shadow.agent.invocation.WakePauseLogic
import com.shadow.agent.invocation.WakeWordConstants
import com.shadow.agent.overlay.OverlaySheetLogic
import com.shadow.agent.overlay.OverlayVisibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wake hard-pause / echo cooldown / trigger / 3.5 s cooldown
 * / constant-noise gate / overlay foreground block, updated
 * to v1.5.21 constants (800 ms echo, 0.58 default, 1-strong /
 * 2-hit). Pure logic only, no Android stubs.
 */
class WakeWordV1518Test {

    // ---- Hard-pause decision -----------------------------------

    @Test
    fun pause_liveSessionActive() {
        assertEquals(
            WakePauseLogic.Reason.LIVE_SESSION,
            WakePauseLogic.reason(
                sessionActive = true, speaking = false,
                overlayVisible = false, nowMs = 10_000L,
                speechEndedAtMs = null
            )
        )
    }

    @Test
    fun pause_novaSpeakingWinsOverSession() {
        assertEquals(
            WakePauseLogic.Reason.SPEAKING,
            WakePauseLogic.reason(
                sessionActive = true, speaking = true,
                overlayVisible = true, nowMs = 10_000L,
                speechEndedAtMs = null
            )
        )
    }

    @Test
    fun pause_overlayVisible() {
        assertEquals(
            WakePauseLogic.Reason.OVERLAY_VISIBLE,
            WakePauseLogic.reason(
                sessionActive = false, speaking = false,
                overlayVisible = true, nowMs = 10_000L,
                speechEndedAtMs = null
            )
        )
    }

    @Test
    fun pause_echoCooldown1200msBoundary() {
        val ended = 10_000L
        // Inside the 1200 ms echo tail: paused.
        assertEquals(
            WakePauseLogic.Reason.ECHO_COOLDOWN,
            WakePauseLogic.reason(
                sessionActive = false, speaking = false,
                overlayVisible = false, nowMs = ended,
                speechEndedAtMs = ended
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
        // At/after 1200 ms: listening resumes.
        assertEquals(
            WakePauseLogic.Reason.NONE,
            WakePauseLogic.reason(
                sessionActive = false, speaking = false,
                overlayVisible = false, nowMs = ended + 1_200L,
                speechEndedAtMs = ended
            )
        )
        assertFalse(
            WakePauseLogic.isPaused(
                sessionActive = false, speaking = false,
                overlayVisible = false, nowMs = ended + 5000L,
                speechEndedAtMs = ended
            )
        )
    }

    @Test
    fun pause_noneWhenAllClear() {
        assertEquals(
            WakePauseLogic.Reason.NONE,
            WakePauseLogic.reason(
                sessionActive = false, speaking = false,
                overlayVisible = false, nowMs = 0L,
                speechEndedAtMs = null
            )
        )
    }

    // ---- Trigger: 1 strong / 2 consecutive, 3.5 s cooldown ---

    @Test
    fun trigger_strongSingleOrTwoHitsAt058() {
        val tracker = WakeHitTracker()
        assertEquals(0.55f, tracker.threshold)
        assertFalse(tracker.feed(0.64f, 0L)) // non-strong hit 1
        assertFalse(tracker.feed(0.54f, 100L)) // resets run
        assertFalse(tracker.feed(0.58f, 200L))
        assertTrue(tracker.feed(0.58f, 300L))
        // After cooldown a strong hit (v1.5.24: >= 0.75)
        // triggers alone; a lone 0.65 peak does not.
        assertFalse(tracker.feed(0.65f, 3900L))
        assertTrue(tracker.feed(0.75f, 4000L))
    }

    @Test
    fun trigger_cooldown3500msBoundary() {
        val tracker = WakeHitTracker()
        assertTrue(tracker.feed(0.90f, 0L)) // strong, triggers
        // 3.5 s cooldown from the trigger at t=0.
        assertFalse(tracker.feed(0.99f, 3499L))
        assertTrue(tracker.feed(0.99f, 3500L)) // strong after
    }

    @Test
    fun trigger_requiredHitsConfigCannotChangePolicy() {
        // Config hits=1 does not make every hit single: a
        // non-strong hit still needs a second consecutive.
        val tracker = WakeHitTracker(
            threshold = 0.58f, requiredHits = 1
        )
        assertFalse(tracker.feed(0.60f, 0L))
        assertTrue(tracker.feed(0.60f, 100L))
    }

    @Test
    fun threshold_sliderRange035To090() {
        assertEquals(
            0.30f, WakeWordConstants.clampThreshold(0.30f), 0f
        )
        assertEquals(
            0.90f, WakeWordConstants.clampThreshold(1.20f), 0f
        )
        val tracker = WakeHitTracker(threshold = 0.20f)
        assertEquals(0.30f, tracker.threshold)
        tracker.threshold = 0.99f
        assertEquals(0.90f, tracker.threshold)
    }

    // ---- Threshold preference default / migration --------------

    @Test
    fun prefs_default058LegacyDefaultsMigrate() {
        assertEquals(
            0.55f, PreferencesStore.sanitizeWakeThreshold(null)
        )
        // Stored old defaults migrate to the new default.
        assertEquals(
            0.55f, PreferencesStore.sanitizeWakeThreshold(0.80f)
        )
        assertEquals(
            0.55f, PreferencesStore.sanitizeWakeThreshold(0.72f)
        )
        // An explicit post-v1.5.21 choice is preserved.
        assertEquals(
            0.80f,
            PreferencesStore.sanitizeWakeThreshold(
                0.80f, userSet = true
            )
        )
        // Other user choices preserved, clamped to range.
        assertEquals(
            0.65f, PreferencesStore.sanitizeWakeThreshold(0.65f)
        )
        assertEquals(
            0.40f, PreferencesStore.sanitizeWakeThreshold(0.40f)
        )
        assertEquals(
            0.30f, PreferencesStore.sanitizeWakeThreshold(0.20f)
        )
        assertEquals(
            0.90f, PreferencesStore.sanitizeWakeThreshold(0.99f)
        )
    }

    // ---- Energy gate: constant noise never holds it open -------

    @Test
    fun gate_constantFanOrTvClosesAndStaysClosed() {
        for (level in listOf(0.012, 0.02, 0.05, 0.10)) {
            val gate = EnergyGate()
            var opened = false
            var closedAt = -1
            for (frame in 1..300) {
                val state = gate.feed(level)
                if (state.open) opened = true
                if (opened && !state.open && closedAt < 0) {
                    closedAt = frame
                }
                if (closedAt > 0) {
                    assertFalse(
                        "constant $level reopened gate",
                        state.open
                    )
                }
            }
            assertTrue("constant $level never opened", opened)
            assertTrue(
                "constant $level held gate open",
                closedAt in 1..40
            )
        }
    }

    @Test
    fun gate_varyingSpeechStillOpensAfterFan() {
        val gate = EnergyGate()
        repeat(100) { gate.feed(0.02) } // fan bed, gate closed
        assertFalse(gate.isOpen)
        // Varying louder speech over the bed re-opens it.
        val states = listOf(0.04, 0.07, 0.03, 0.08, 0.05, 0.06)
            .map { gate.feed(it).open }
        assertTrue(states.last())
    }

    @Test
    fun gate_closeGateKeepsLearnedFloor() {
        val gate = EnergyGate()
        repeat(100) { gate.feed(0.02) }
        val learned = gate.noiseFloor
        assertTrue(learned > EnergyGate.INITIAL_NOISE_FLOOR)
        gate.closeGate()
        assertFalse(gate.isOpen)
        assertEquals(0, gate.framesAbove)
        assertEquals(learned, gate.noiseFloor, 0.0)
    }

    // ---- Overlay sheet foreground block / single instance ------

    @Test
    fun overlaySheet_blockedWhenMainForeground() {
        assertEquals(
            OverlaySheetLogic.Decision.BLOCKED_MAIN_FOREGROUND,
            OverlaySheetLogic.decide(
                mainActivityForeground = true,
                sheetAlreadyVisible = false
            )
        )
        assertEquals(
            OverlaySheetLogic.Decision.BLOCKED_ALREADY_VISIBLE,
            OverlaySheetLogic.decide(
                mainActivityForeground = false,
                sheetAlreadyVisible = true
            )
        )
        assertEquals(
            OverlaySheetLogic.Decision.SHOW,
            OverlaySheetLogic.decide(
                mainActivityForeground = false,
                sheetAlreadyVisible = false
            )
        )
    }

    @Test
    fun overlayVisibility_singleInstanceLock() {
        val token = OverlayVisibility.TOKEN_CONFIRMATION
        try {
            assertTrue(OverlayVisibility.acquire(token))
            // Second acquire: no stacking, ever.
            assertFalse(OverlayVisibility.acquire(token))
            assertTrue(OverlayVisibility.visible.value)
            assertTrue(OverlayVisibility.isHeld(token))
        } finally {
            OverlayVisibility.release(token)
        }
        assertFalse(OverlayVisibility.isHeld(token))
        assertFalse(OverlayVisibility.visible.value)
        // Foreground flag round-trips for the sheet gate.
        OverlayVisibility.setMainActivityForeground(true)
        assertTrue(OverlayVisibility.mainActivityForeground.value)
        OverlayVisibility.setMainActivityForeground(false)
        assertFalse(
            OverlayVisibility.mainActivityForeground.value
        )
    }

    // ---- AEC attach decision ------------------------------------

    @Test
    fun aec_attachesOnlyWhenEnabledAvailableValidSession() {
        assertTrue(
            WakeAecLogic.shouldAttach(
                userEnabled = true,
                echoCancelerAvailable = true,
                audioSessionId = 42
            )
        )
        assertFalse(
            WakeAecLogic.shouldAttach(
                userEnabled = false,
                echoCancelerAvailable = true,
                audioSessionId = 42
            )
        )
        assertFalse(
            WakeAecLogic.shouldAttach(
                userEnabled = true,
                echoCancelerAvailable = false,
                audioSessionId = 42
            )
        )
        assertFalse(
            WakeAecLogic.shouldAttach(
                userEnabled = true,
                echoCancelerAvailable = true,
                audioSessionId = 0
            )
        )
    }
}
