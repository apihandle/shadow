package com.shadow.agent

import com.shadow.agent.core.ThermalLogic
import com.shadow.agent.core.ThermalTier
import com.shadow.agent.invocation.EchoCooldownTracker
import com.shadow.agent.invocation.InvocationLogic
import com.shadow.agent.invocation.PendingWakeMicLogic
import com.shadow.agent.invocation.SleepCommandLogic
import com.shadow.agent.invocation.WakeCallStateLogic
import com.shadow.agent.invocation.WakePermissionResumeLogic
import com.shadow.agent.invocation.WakeResumeTriggers
import com.shadow.agent.invocation.WakeTestPauseLogic
import com.shadow.agent.overlay.OverlayVisibility
import com.shadow.agent.tts.TtsWatchdogLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.24 pause/state integration: leaked overlay tokens,
 * call-end resume, test-pause lease, TTS/echo state, sleep
 * guards, pending wake mic, charging exception, honest
 * thermal/saver reasons. Existing 749 tests preserved;
 * these are additive.
 */
class WakePauseStateV1524Test {

    // ---- 7: overlay token real check / lease recovery ----

    @Test
    fun leakedOverlayTokenExpiresInsteadOfPausingForever() {
        val token = "test_leaked_token"
        val t0 = 1_000_000L
        assertTrue(OverlayVisibility.acquire(token, t0))
        assertTrue(OverlayVisibility.isAnyHeld(t0 + 1_000L))
        // Past the lease with no renew: reaped by real check.
        val after = t0 + OverlayVisibility.ttlFor(token) + 1L
        assertFalse(OverlayVisibility.isHeld(token, after))
        assertFalse(OverlayVisibility.isAnyHeld(after))
        assertFalse(OverlayVisibility.visible.value)
        // And a fresh acquire is not blocked by the leak.
        assertTrue(OverlayVisibility.acquire(token, after))
        OverlayVisibility.release(token)
    }

    @Test
    fun renewedOverlayTokenStaysHeld() {
        val token = OverlayVisibility.TOKEN_MINI_ORB
        val t0 = 2_000_000L
        assertTrue(OverlayVisibility.acquire(token, t0))
        val renewAt = t0 + OverlayVisibility.ttlFor(token) - 1_000L
        assertTrue(OverlayVisibility.renew(token, renewAt))
        // Original expiry passed, renewed lease still held:
        // a restart mirror cleared to false must still see it.
        assertTrue(
            OverlayVisibility.isAnyHeld(
                t0 + OverlayVisibility.ttlFor(token) + 1_000L
            )
        )
        OverlayVisibility.release(token)
        assertFalse(OverlayVisibility.isAnyHeld(renewAt))
        // Renew after release honestly fails.
        assertFalse(OverlayVisibility.renew(token, renewAt))
    }

    @Test
    fun confirmationLeaseCoversItsOwnTimeoutOnly() {
        assertEquals(
            75_000L,
            OverlayVisibility.ttlFor(
                OverlayVisibility.TOKEN_CONFIRMATION
            )
        )
        assertTrue(
            OverlayVisibility.ttlFor(
                OverlayVisibility.TOKEN_MINI_ORB
            ) > 60_000L
        )
    }

    // ---- 8: call state / Bluetooth / resume triggers ----

    @Test
    fun bluetoothCommunicationModeIsNotFalseInCall() {
        // Nova's own Bluetooth Live routing.
        assertFalse(
            WakeCallStateLogic.isInCall(
                WakeCallStateLogic.MODE_IN_COMMUNICATION,
                ownCommunicationMode = true
            )
        )
        // Another app's VoIP call.
        assertTrue(
            WakeCallStateLogic.isInCall(
                WakeCallStateLogic.MODE_IN_COMMUNICATION,
                ownCommunicationMode = false
            )
        )
        assertTrue(
            WakeCallStateLogic.isInCall(
                WakeCallStateLogic.MODE_IN_CALL,
                ownCommunicationMode = true
            )
        )
        assertFalse(
            WakeCallStateLogic.isInCall(
                WakeCallStateLogic.MODE_NORMAL,
                ownCommunicationMode = false
            )
        )
        // Ringing counts whatever the mode says.
        assertTrue(
            WakeCallStateLogic.isInCall(
                WakeCallStateLogic.MODE_RINGTONE,
                ownCommunicationMode = false,
                telephonyCallState =
                    WakeCallStateLogic.CALL_STATE_RINGING
            )
        )
    }

    @Test
    fun callEndAndAudioRouteResumeTriggersExist() {
        assertTrue(
            WakeResumeTriggers.ACTIONS.contains(
                "android.intent.action.PHONE_STATE"
            )
        )
        assertTrue(
            WakeResumeTriggers.ACTIONS.contains(
                "android.media.ACTION_SCO_AUDIO_STATE_UPDATED"
            )
        )
        assertTrue(WakeResumeTriggers.ACTIONS.size >= 4)
    }

    @Test
    fun micRegrantResumesOnlyWhenOptedInAndNotLatched() {
        assertEquals(
            WakePermissionResumeLogic.Action.RESUME_WAKE,
            WakePermissionResumeLogic.decide(
                wasGranted = false, nowGranted = true,
                wakeOptedIn = true, stopOptOutLatched = false
            )
        )
        assertEquals(
            WakePermissionResumeLogic.Action.NONE,
            WakePermissionResumeLogic.decide(
                wasGranted = true, nowGranted = true,
                wakeOptedIn = true, stopOptOutLatched = false
            )
        )
        assertEquals(
            WakePermissionResumeLogic.Action.NONE,
            WakePermissionResumeLogic.decide(
                wasGranted = false, nowGranted = true,
                wakeOptedIn = false, stopOptOutLatched = false
            )
        )
        assertEquals(
            WakePermissionResumeLogic.Action.NONE,
            WakePermissionResumeLogic.decide(
                wasGranted = false, nowGranted = true,
                wakeOptedIn = true, stopOptOutLatched = true
            )
        )
    }

    // ---- 9: testPaused lease / after-test action ----

    @Test
    fun testPauseLeaseExpiresWithoutHeartbeat() {
        val t0 = 3_000_000L
        assertTrue(
            WakeTestPauseLogic.isActive(t0, t0, t0 + 1_000L)
        )
        assertFalse(
            WakeTestPauseLogic.isActive(
                t0, t0,
                t0 + WakeTestPauseLogic.MAX_TEST_PAUSE_MS + 1L
            )
        )
        // Heartbeat extends the lease.
        val beat = t0 + WakeTestPauseLogic.MAX_TEST_PAUSE_MS - 1_000L
        assertTrue(
            WakeTestPauseLogic.isActive(
                t0, beat, beat + 60_000L
            )
        )
        assertFalse(
            WakeTestPauseLogic.isActive(null, null, t0)
        )
    }

    @Test
    fun afterTestAlwaysClearsHeldPause() {
        assertEquals(
            WakeTestPauseLogic.AfterTestAction.RESUME_SERVICE,
            WakeTestPauseLogic.afterTestAction(
                testPauseHeld = true, wakeOptedIn = true
            )
        )
        // The old leak: held pause + opted out cleared nothing.
        assertEquals(
            WakeTestPauseLogic.AfterTestAction.CLEAR_ONLY,
            WakeTestPauseLogic.afterTestAction(
                testPauseHeld = true, wakeOptedIn = false
            )
        )
        assertEquals(
            WakeTestPauseLogic.AfterTestAction.NONE,
            WakeTestPauseLogic.afterTestAction(
                testPauseHeld = false, wakeOptedIn = true
            )
        )
    }

    // ---- 10: TTS watchdog / echo tracker ----

    @Test
    fun ttsWatchdogDeadlineIsGenerousButBounded() {
        assertEquals(
            TtsWatchdogLogic.BASE_MS,
            TtsWatchdogLogic.timeoutMs(0)
        )
        assertTrue(
            TtsWatchdogLogic.timeoutMs(100) >
                TtsWatchdogLogic.timeoutMs(10)
        )
        assertEquals(
            TtsWatchdogLogic.MAX_MS,
            TtsWatchdogLogic.timeoutMs(100_000)
        )
        assertTrue(TtsWatchdogLogic.INIT_TIMEOUT_MS > 0L)
    }

    @Test
    fun echoCooldownStampsOnlyWhenLastSourceStops() {
        val tracker = EchoCooldownTracker(cooldownMs = 800L)
        val t0 = 4_000_000L
        tracker.onSpeakingChanged(
            EchoCooldownTracker.Source.LIVE, true, t0
        )
        tracker.onSpeakingChanged(
            EchoCooldownTracker.Source.TTS, true, t0 + 100L
        )
        // Live stops but TTS still speaks: no cooldown stamp.
        val edge = tracker.onSpeakingChanged(
            EchoCooldownTracker.Source.LIVE, false, t0 + 200L
        )
        assertTrue(edge.speaking)
        assertNull(edge.resumeAtMs)
        assertFalse(tracker.inEchoCooldown(t0 + 300L))
        // Last source stops: cooldown + resume token.
        val end = tracker.onSpeakingChanged(
            EchoCooldownTracker.Source.TTS, false, t0 + 400L
        )
        assertFalse(end.speaking)
        assertEquals(t0 + 400L + 850L, end.resumeAtMs)
        assertTrue(tracker.inEchoCooldown(t0 + 800L))
        assertFalse(tracker.inEchoCooldown(t0 + 1_300L))
        assertTrue(tracker.isTokenCurrent(end.token))
    }

    @Test
    fun sleepRearmClearDropsTtsMirrorAndStaleToken() {
        val tracker = EchoCooldownTracker(cooldownMs = 800L)
        val t0 = 5_000_000L
        tracker.onSpeakingChanged(
            EchoCooldownTracker.Source.TTS, true, t0
        )
        val staleToken = tracker.currentToken()
        tracker.clearForSleepRearm()
        assertFalse(tracker.isSpeaking())
        assertFalse(tracker.isTtsSpeaking())
        assertNull(tracker.speechEndedAtMs())
        assertFalse(tracker.inEchoCooldown(t0 + 100L))
        assertFalse(tracker.isTokenCurrent(staleToken))
    }

    // ---- 11: sleep partial guard / re-arm retry ----

    @Test
    fun partialTranscriptNeverTriggersSleep() {
        assertFalse(
            SleepCommandLogic.shouldHandleTranscript(
                "nova so jao", partial = true
            )
        )
        assertTrue(
            SleepCommandLogic.shouldHandleTranscript(
                "nova so jao", partial = false
            )
        )
        assertFalse(
            SleepCommandLogic.shouldHandleTranscript(
                "nova so jao kal", partial = false
            )
        )
    }

    @Test
    fun sleepRearmRetryIsBoundedAndConditional() {
        assertTrue(
            SleepCommandLogic.shouldRetryRearm(
                attempt = 1, wakeOptedIn = true, standby = true,
                serviceRunning = false, stopOptOutLatched = false
            )
        )
        // Running service (even guard-paused) needs no retry.
        assertFalse(
            SleepCommandLogic.shouldRetryRearm(
                attempt = 1, wakeOptedIn = true, standby = true,
                serviceRunning = true, stopOptOutLatched = false
            )
        )
        assertFalse(
            SleepCommandLogic.shouldRetryRearm(
                attempt = SleepCommandLogic.REARM_MAX_ATTEMPTS,
                wakeOptedIn = true, standby = true,
                serviceRunning = false, stopOptOutLatched = false
            )
        )
        assertFalse(
            SleepCommandLogic.shouldRetryRearm(
                attempt = 1, wakeOptedIn = true, standby = false,
                serviceRunning = false, stopOptOutLatched = false
            )
        )
        assertFalse(
            SleepCommandLogic.shouldRetryRearm(
                attempt = 1, wakeOptedIn = true, standby = true,
                serviceRunning = false, stopOptOutLatched = true
            )
        )
    }

    // ---- 15: pending wake mic expiry/retry, no-key route ----

    @Test
    fun pendingWakeMicExpiresAndRetriesBounded() {
        val pending = PendingWakeMicLogic()
        val t0 = 6_000_000L
        pending.request(t0)
        assertTrue(pending.shouldAttempt(t0 + 1_000L))
        assertEquals(
            PendingWakeMicLogic.AttemptOutcome.RETRY,
            pending.onAttemptResult(false, t0 + 1_000L)
        )
        assertEquals(
            PendingWakeMicLogic.AttemptOutcome.RETRY,
            pending.onAttemptResult(false, t0 + 2_000L)
        )
        assertEquals(
            PendingWakeMicLogic.AttemptOutcome.GIVE_UP,
            pending.onAttemptResult(false, t0 + 3_000L)
        )
        assertFalse(pending.isPending)
        // Stale request: expired, never attempts.
        pending.request(t0)
        assertFalse(
            pending.shouldAttempt(
                t0 + PendingWakeMicLogic.EXPIRY_MS + 1L
            )
        )
        assertFalse(pending.isPending)
        // Success clears at once.
        pending.request(t0)
        assertEquals(
            PendingWakeMicLogic.AttemptOutcome.STARTED,
            pending.onAttemptResult(true, t0 + 500L)
        )
        assertFalse(pending.isPending)
    }

    @Test
    fun noApiKeyWakeRoutesToMainWithExplanation() {
        assertEquals(
            InvocationLogic.WakeEntryRoute.OPEN_MAIN_ADD_API_KEY,
            InvocationLogic.wakeEntryRoute(
                hasApiKey = false, mainActivityForeground = true,
                screenOn = true, deviceLocked = false
            )
        )
        assertEquals(
            InvocationLogic.WakeEntryRoute.HOME_LIVE,
            InvocationLogic.wakeEntryRoute(
                hasApiKey = true, mainActivityForeground = true,
                screenOn = true, deviceLocked = false
            )
        )
        assertEquals(
            InvocationLogic.WakeEntryRoute.MINI_ORB,
            InvocationLogic.wakeEntryRoute(
                hasApiKey = true, mainActivityForeground = false,
                screenOn = true, deviceLocked = false
            )
        )
        assertTrue(
            InvocationLogic.NO_API_KEY_WAKE_EXPLANATION
                .contains("API key")
        )
    }

    // ---- Medium: charging exception, honest reasons ----

    @Test
    fun lowBatteryChargingExceptionAndPluggedCounts() {
        fun env(battery: Int, charging: Boolean, saver: Boolean) =
            InvocationLogic.WakeEnvironment(
                userOptIn = true, batteryPercent = battery,
                charging = charging, batterySaverOn = saver,
                inCall = false, screenOn = true,
                foregroundServiceEnabled = true
            )
        assertEquals(
            InvocationLogic.WakeDecision.READY,
            InvocationLogic.wakeDecision(env(15, true, false))
        )
        assertEquals(
            InvocationLogic.WakeDecision.LOW_BATTERY,
            InvocationLogic.wakeDecision(env(15, false, false))
        )
        // Low battery is the binding reason over Battery Saver.
        assertEquals(
            InvocationLogic.WakeDecision.LOW_BATTERY,
            InvocationLogic.wakeDecision(env(10, false, true))
        )
        assertEquals(
            InvocationLogic.WakeDecision.BATTERY_SAVER,
            InvocationLogic.wakeDecision(env(10, true, true))
        )
        // Plugged-in (charge limit / full) counts as charging.
        assertTrue(InvocationLogic.isCharging(status = 4, plugged = 1))
        assertTrue(
            InvocationLogic.isCharging(
                InvocationLogic.BATTERY_STATUS_FULL, plugged = 0
            )
        )
        assertFalse(InvocationLogic.isCharging(status = 3, plugged = 0))
        assertTrue(
            InvocationLogic.wakeStatusText(
                InvocationLogic.WakeDecision.LOW_BATTERY
            ).contains("charging")
        )
        assertTrue(
            InvocationLogic.wakeStatusText(
                InvocationLogic.WakeDecision.BATTERY_SAVER
            ).contains("Saver off")
        )
    }

    @Test
    fun thermalPauseReasonsAreHonestPerTier() {
        assertNull(ThermalLogic.wakePauseReason(ThermalTier.NORMAL))
        val moderate = ThermalLogic.wakePauseReason(
            ThermalTier.MODERATE
        )!!
        val severe = ThermalLogic.wakePauseReason(
            ThermalTier.SEVERE
        )!!
        assertTrue(moderate.contains("thoda garam"))
        assertTrue(severe.contains("zyada garam"))
        assertTrue(moderate.contains("wake word pause"))
        assertTrue(severe.contains("khud chalega"))
        // Banners admit the wake pause too.
        assertTrue(
            ThermalLogic.policyFor(ThermalTier.MODERATE)
                .banner!!.contains("wake word pause")
        )
    }
}
