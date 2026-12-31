package com.shadow.agent

import com.shadow.agent.invocation.WakeBootLogic
import com.shadow.agent.invocation.WakeLockPolicy
import com.shadow.agent.invocation.WakeNotificationLogic
import com.shadow.agent.invocation.WakePromptLogic
import com.shadow.agent.invocation.WakeRestartBackoff
import com.shadow.agent.invocation.WakeSessionLockoutLogic
import com.shadow.agent.invocation.WakeWatchdogLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.24 wake service reliability: boot/package-replaced
 * re-arm gating, bounded restart backoff, capture watchdog
 * heartbeat decisions, session-lockout bound, honest
 * notification content, partial-wake-lock policy and opt-in
 * prompt throttling. Pure logic only; the Android wiring
 * (FGS start, alarms, FSI) is verified on device.
 */
class WakeWordV1524ServiceTest {

    // ---- Boot / package-replaced re-arm --------------------

    @Test
    fun boot_rearmsOnlyWithOptInMicAndNoLatch() {
        assertEquals(
            WakeBootLogic.Decision.REARM,
            WakeBootLogic.decide(
                "android.intent.action.BOOT_COMPLETED",
                wakeWordOptIn = true,
                recordAudioGranted = true,
                stopLatched = false
            )
        )
        assertEquals(
            WakeBootLogic.Decision.REARM,
            WakeBootLogic.decide(
                "android.intent.action.MY_PACKAGE_REPLACED",
                wakeWordOptIn = true,
                recordAudioGranted = true,
                stopLatched = false
            )
        )
        assertEquals(
            WakeBootLogic.Decision.REARM,
            WakeBootLogic.decide(
                WakeBootLogic.ACTION_RESTART_RETRY,
                wakeWordOptIn = true,
                recordAudioGranted = true,
                stopLatched = false
            )
        )
    }

    @Test
    fun boot_neverRearmsOptedOutLatchedOrWithoutMic() {
        val boot = "android.intent.action.BOOT_COMPLETED"
        assertEquals(
            WakeBootLogic.Decision.OPTED_OUT,
            WakeBootLogic.decide(boot, false, true, false)
        )
        assertEquals(
            WakeBootLogic.Decision.NO_MIC_PERMISSION,
            WakeBootLogic.decide(boot, true, false, false)
        )
        // Persisted Stop/emergency latch beats everything.
        assertEquals(
            WakeBootLogic.Decision.STOP_LATCHED,
            WakeBootLogic.decide(boot, true, true, true)
        )
        assertEquals(
            WakeBootLogic.Decision.IGNORED_ACTION,
            WakeBootLogic.decide(
                "android.intent.action.SCREEN_ON",
                true, true, false
            )
        )
        assertEquals(
            WakeBootLogic.Decision.IGNORED_ACTION,
            WakeBootLogic.decide(null, true, true, false)
        )
    }

    // ---- Restart backoff -----------------------------------

    @Test
    fun backoff_doublesToCapAndIsBounded() {
        assertEquals(2_000L, WakeRestartBackoff.delayForAttempt(1))
        assertEquals(4_000L, WakeRestartBackoff.delayForAttempt(2))
        assertEquals(8_000L, WakeRestartBackoff.delayForAttempt(3))
        assertEquals(
            WakeRestartBackoff.MAX_DELAY_MS,
            WakeRestartBackoff.delayForAttempt(30)
        )
        assertTrue(WakeRestartBackoff.shouldRetry(0))
        assertTrue(
            WakeRestartBackoff.shouldRetry(
                WakeRestartBackoff.MAX_ATTEMPTS - 1
            )
        )
        assertFalse(
            WakeRestartBackoff.shouldRetry(
                WakeRestartBackoff.MAX_ATTEMPTS
            )
        )
        // Mic-busy retry is capped tighter.
        assertTrue(
            WakeRestartBackoff.micBusyDelayForAttempt(30) <=
                60_000L
        )
    }

    // ---- Capture watchdog ----------------------------------

    @Test
    fun watchdog_healthyHeartbeatIsOk() {
        assertEquals(
            WakeWatchdogLogic.Action.OK,
            WakeWatchdogLogic.decide(
                shouldBeListening = true,
                engineRunning = true,
                engineStartedAtMs = 0L,
                lastFrameAtMs = 9_900L,
                consecutiveRestarts = 0,
                nowMs = 10_000L
            )
        )
    }

    @Test
    fun watchdog_staleCaptureRestarts() {
        assertEquals(
            WakeWatchdogLogic.Action.RESTART_STALE_CAPTURE,
            WakeWatchdogLogic.decide(
                shouldBeListening = true,
                engineRunning = true,
                engineStartedAtMs = 0L,
                lastFrameAtMs = 1_000L,
                consecutiveRestarts = 0,
                nowMs = 20_000L
            )
        )
        // Running but never delivered a frame past grace.
        assertEquals(
            WakeWatchdogLogic.Action.RESTART_STALE_CAPTURE,
            WakeWatchdogLogic.decide(
                shouldBeListening = true,
                engineRunning = true,
                engineStartedAtMs = 0L,
                lastFrameAtMs = null,
                consecutiveRestarts = 0,
                nowMs = 20_000L
            )
        )
    }

    @Test
    fun watchdog_deadEngineRestartsButPauseDoesNot() {
        assertEquals(
            WakeWatchdogLogic.Action.RESTART_DEAD_ENGINE,
            WakeWatchdogLogic.decide(
                shouldBeListening = true,
                engineRunning = false,
                engineStartedAtMs = null,
                lastFrameAtMs = null,
                consecutiveRestarts = 0,
                nowMs = 20_000L
            )
        )
        // Intentional pause (session/thermal/env/opt-out):
        // never restart, even with a dead engine.
        assertEquals(
            WakeWatchdogLogic.Action.NOT_EXPECTED,
            WakeWatchdogLogic.decide(
                shouldBeListening = false,
                engineRunning = false,
                engineStartedAtMs = null,
                lastFrameAtMs = null,
                consecutiveRestarts = 0,
                nowMs = 20_000L
            )
        )
    }

    @Test
    fun watchdog_startGraceAndGiveUpBound() {
        assertEquals(
            WakeWatchdogLogic.Action.STARTING,
            WakeWatchdogLogic.decide(
                shouldBeListening = true,
                engineRunning = true,
                engineStartedAtMs = 9_000L,
                lastFrameAtMs = null,
                consecutiveRestarts = 0,
                nowMs = 10_000L
            )
        )
        assertEquals(
            WakeWatchdogLogic.Action.GIVE_UP,
            WakeWatchdogLogic.decide(
                shouldBeListening = true,
                engineRunning = false,
                engineStartedAtMs = null,
                lastFrameAtMs = null,
                consecutiveRestarts =
                    WakeWatchdogLogic.MAX_CONSECUTIVE_RESTARTS,
                nowMs = 20_000L
            )
        )
    }

    // ---- Session lockout bound -----------------------------

    @Test
    fun lockout_orbBlockedSessionExpires() {
        // BAL-blocked orb: idle session, no mic, no UI.
        assertTrue(
            WakeSessionLockoutLogic.effectiveSessionPause(
                sessionActive = true,
                sessionSinceMs = 0L,
                micActive = false,
                mainActivityForeground = false,
                overlayVisible = false,
                orbLaunchBlocked = true,
                nowMs = 10_000L
            )
        )
        assertFalse(
            WakeSessionLockoutLogic.effectiveSessionPause(
                sessionActive = true,
                sessionSinceMs = 0L,
                micActive = false,
                mainActivityForeground = false,
                overlayVisible = false,
                orbLaunchBlocked = true,
                nowMs = WakeSessionLockoutLogic
                    .ORB_BLOCKED_BOUND_MS + 1
            )
        )
    }

    @Test
    fun lockout_idleSessionExpiresLater() {
        assertTrue(
            WakeSessionLockoutLogic.effectiveSessionPause(
                true, 0L, false, false, false, false,
                WakeSessionLockoutLogic.IDLE_SESSION_BOUND_MS - 1
            )
        )
        assertFalse(
            WakeSessionLockoutLogic.effectiveSessionPause(
                true, 0L, false, false, false, false,
                WakeSessionLockoutLogic.IDLE_SESSION_BOUND_MS + 1
            )
        )
    }

    @Test
    fun lockout_realUseNeverExpires() {
        val longAgo = WakeSessionLockoutLogic
            .IDLE_SESSION_BOUND_MS * 10
        // Capturing Live mic: absolute pause.
        assertTrue(
            WakeSessionLockoutLogic.effectiveSessionPause(
                true, 0L, true, false, false, true, longAgo
            )
        )
        // Nova foreground: Home owns the session.
        assertTrue(
            WakeSessionLockoutLogic.effectiveSessionPause(
                true, 0L, false, true, false, true, longAgo
            )
        )
        // Overlay visible: absolute pause.
        assertTrue(
            WakeSessionLockoutLogic.effectiveSessionPause(
                true, 0L, false, false, true, true, longAgo
            )
        )
        // No session: no pause; unknown start: no instant
        // unlock.
        assertFalse(
            WakeSessionLockoutLogic.effectiveSessionPause(
                false, null, false, false, false, false, longAgo
            )
        )
        assertTrue(
            WakeSessionLockoutLogic.effectiveSessionPause(
                true, null, false, false, false, true, longAgo
            )
        )
    }

    // ---- Honest notification -------------------------------

    @Test
    fun notification_startingNeverClaimsListening() {
        val starting = WakeNotificationLogic.content(
            WakeNotificationLogic.State.STARTING
        )
        assertFalse(starting.title.contains("sun raha hai"))
        assertFalse(starting.text.contains("sun raha hai"))
        val listening = WakeNotificationLogic.content(
            WakeNotificationLogic.State.LISTENING
        )
        assertTrue(listening.title.contains("sun raha hai"))
        val paused = WakeNotificationLogic.content(
            WakeNotificationLogic.State.PAUSED,
            "Battery 15% ya usse kam hai, wake word pause hai"
        )
        assertTrue(paused.text.contains("Battery"))
        val error = WakeNotificationLogic.content(
            WakeNotificationLogic.State.ERROR, "Mic busy hai"
        )
        assertTrue(error.text.contains("Mic busy"))
    }

    @Test
    fun notification_updatesOnlyOnChange() {
        val a = WakeNotificationLogic.content(
            WakeNotificationLogic.State.LISTENING
        )
        assertFalse(WakeNotificationLogic.shouldUpdate(a, a))
        assertTrue(WakeNotificationLogic.shouldUpdate(null, a))
        assertTrue(
            WakeNotificationLogic.shouldUpdate(
                a,
                WakeNotificationLogic.content(
                    WakeNotificationLogic.State.PAUSED, "pause"
                )
            )
        )
    }

    // ---- Partial wake lock policy --------------------------

    @Test
    fun wakeLock_onlyListeningScreenOffOrHandoff() {
        assertTrue(
            WakeLockPolicy.shouldHold(
                optedIn = true, engineListening = true,
                screenOn = false, wakeHandoffPending = false
            )
        )
        // Screen on: CPU already awake, no lock.
        assertFalse(
            WakeLockPolicy.shouldHold(true, true, true, false)
        )
        // Paused screen-off: no lock (battery).
        assertFalse(
            WakeLockPolicy.shouldHold(true, false, false, false)
        )
        // Wake handoff in flight: hold briefly.
        assertTrue(
            WakeLockPolicy.shouldHold(true, false, false, true)
        )
        // Opted out: never.
        assertFalse(
            WakeLockPolicy.shouldHold(false, true, false, true)
        )
    }

    // ---- Opt-in prompt policy ------------------------------

    @Test
    fun prompts_batteryFirstThenFullScreenThrottled() {
        val now = 100L * 24 * 60 * 60_000L
        assertEquals(
            WakePromptLogic.Prompt.BATTERY_WHITELIST,
            WakePromptLogic.decide(
                sdkInt = 35,
                batteryWhitelisted = false,
                canUseFullScreenIntent = false,
                lastBatteryPromptMs = 0L,
                lastFullScreenPromptMs = 0L,
                nowMs = now
            )
        )
        // Whitelisted: FSI grant next (Android 14+ only).
        assertEquals(
            WakePromptLogic.Prompt.FULL_SCREEN,
            WakePromptLogic.decide(35, true, false, 0L, 0L, now)
        )
        assertEquals(
            WakePromptLogic.Prompt.NONE,
            WakePromptLogic.decide(33, true, false, 0L, 0L, now)
        )
        // Both granted: nothing.
        assertEquals(
            WakePromptLogic.Prompt.NONE,
            WakePromptLogic.decide(35, true, true, 0L, 0L, now)
        )
        // Recently prompted: throttled, no nag loop.
        assertEquals(
            WakePromptLogic.Prompt.NONE,
            WakePromptLogic.decide(
                35, false, false, now - 1_000L, now - 1_000L, now
            )
        )
        // Battery prompted yesterday: FSI waits for the gap
        // only if battery is still due; whitelisted + gap
        // passed -> FSI.
        assertEquals(
            WakePromptLogic.Prompt.FULL_SCREEN,
            WakePromptLogic.decide(
                35, true, false,
                now - WakePromptLogic.MIN_GAP_MS - 1,
                0L, now
            )
        )
    }
}
