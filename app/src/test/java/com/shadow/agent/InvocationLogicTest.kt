package com.shadow.agent

import com.shadow.agent.invocation.InvocationLogic
import com.shadow.agent.invocation.InvocationLogic.AssistRoute
import com.shadow.agent.invocation.InvocationLogic.TileLaunchMode
import com.shadow.agent.invocation.InvocationLogic.WakeDecision
import com.shadow.agent.invocation.InvocationLogic.WakeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InvocationLogicTest {

    @Test
    fun `tile uses PendingIntent on API 34 plus, Intent below`() {
        assertEquals(
            TileLaunchMode.LEGACY_INTENT,
            InvocationLogic.tileLaunchMode(26)
        )
        assertEquals(
            TileLaunchMode.LEGACY_INTENT,
            InvocationLogic.tileLaunchMode(33)
        )
        assertEquals(
            TileLaunchMode.PENDING_INTENT,
            InvocationLogic.tileLaunchMode(34)
        )
        assertEquals(
            TileLaunchMode.PENDING_INTENT,
            InvocationLogic.tileLaunchMode(35)
        )
    }

    @Test
    fun `assist routing opens mini orb, no key opens main`() {
        assertEquals(
            AssistRoute.MINI_ORB,
            InvocationLogic.assistRoute(
                "android.intent.action.ASSIST", true
            )
        )
        assertEquals(
            AssistRoute.MINI_ORB,
            InvocationLogic.assistRoute(
                "android.intent.action.VOICE_COMMAND", true
            )
        )
        assertEquals(
            AssistRoute.MINI_ORB,
            InvocationLogic.assistRoute(null, true)
        )
        assertEquals(
            AssistRoute.OPEN_MAIN,
            InvocationLogic.assistRoute(
                "android.intent.action.ASSIST", false
            )
        )
        assertEquals(
            AssistRoute.OPEN_MAIN,
            InvocationLogic.assistRoute(
                "android.intent.action.MAIN", true
            )
        )
    }

    private fun env(
        optIn: Boolean = true,
        model: Boolean = true,
        battery: Int = 80,
        charging: Boolean = false,
        saver: Boolean = false,
        call: Boolean = false,
        screen: Boolean = true,
        fgs: Boolean = false
    ) = WakeEnvironment(
        userOptIn = optIn, modelBundled = model,
        batteryPercent = battery, charging = charging,
        batterySaverOn = saver, inCall = call, screenOn = screen,
        foregroundServiceEnabled = fgs
    )

    @Test
    fun `wake guards pause in every unsafe state`() {
        assertEquals(
            WakeDecision.DISABLED_BY_USER,
            InvocationLogic.wakeDecision(env(optIn = false))
        )
        assertEquals(
            WakeDecision.MODEL_NOT_BUNDLED,
            InvocationLogic.wakeDecision(env(model = false))
        )
        assertEquals(
            WakeDecision.LOW_BATTERY,
            InvocationLogic.wakeDecision(env(battery = 14))
        )
        assertEquals(
            WakeDecision.LOW_BATTERY,
            InvocationLogic.wakeDecision(env(battery = 15))
        )
        // v1.5.24 charging exception: at/below 15% on
        // external power keeps listening.
        assertEquals(
            WakeDecision.READY,
            InvocationLogic.wakeDecision(
                env(battery = 10, charging = true)
            )
        )
        assertEquals(
            WakeDecision.READY,
            InvocationLogic.wakeDecision(env(battery = 16))
        )
        assertEquals(
            WakeDecision.BATTERY_SAVER,
            InvocationLogic.wakeDecision(env(saver = true))
        )
        assertEquals(
            WakeDecision.IN_CALL,
            InvocationLogic.wakeDecision(env(call = true))
        )
        assertEquals(
            WakeDecision.SCREEN_OFF_NOT_CHARGING,
            InvocationLogic.wakeDecision(env(screen = false))
        )
        // Screen off but charging is allowed.
        assertEquals(
            WakeDecision.READY,
            InvocationLogic.wakeDecision(
                env(screen = false, charging = true)
            )
        )
        // v1.5.21: screen off/locked + microphone FGS keeps
        // listening without charging.
        assertEquals(
            WakeDecision.READY,
            InvocationLogic.wakeDecision(
                env(screen = false, fgs = true)
            )
        )
        // FGS does not override the battery guard.
        assertEquals(
            WakeDecision.LOW_BATTERY,
            InvocationLogic.wakeDecision(
                env(screen = false, fgs = true, battery = 10)
            )
        )
        assertEquals(
            WakeDecision.READY, InvocationLogic.wakeDecision(env())
        )
    }

    @Test
    fun `bundled model plus opt-in is ready`() {
        assertTrue(InvocationLogic.MODEL_BUNDLED)
        val decision = InvocationLogic.wakeDecision(
            WakeEnvironment(
                userOptIn = true, batteryPercent = 100,
                charging = true, batterySaverOn = false,
                inCall = false, screenOn = true
            )
        )
        assertEquals(WakeDecision.READY, decision)
        // Missing-model guard still exists for safety.
        assertEquals(
            WakeDecision.MODEL_NOT_BUNDLED,
            InvocationLogic.wakeDecision(env(model = false))
        )
    }

    @Test
    fun `vad rms threshold separates silence from speech`() {
        val silence = ShortArray(160) { 0 }
        val quiet = ShortArray(160) { 100 }
        val speech = ShortArray(160) { 8000 }
        assertEquals(0.0, InvocationLogic.frameRms(silence), 0.0)
        assertFalse(InvocationLogic.isSpeechFrame(silence))
        assertFalse(InvocationLogic.isSpeechFrame(quiet))
        assertTrue(InvocationLogic.isSpeechFrame(speech))
        assertFalse(InvocationLogic.isSpeechFrame(ShortArray(0)))
    }

    @Test
    fun `vad gate needs consecutive frames both ways`() {
        val gate = InvocationLogic.VadGate(requiredFrames = 3)
        val speech = ShortArray(160) { 8000 }
        val silence = ShortArray(160) { 0 }
        assertFalse(gate.feed(speech))
        assertFalse(gate.feed(speech))
        assertTrue(gate.feed(speech))
        // Hangover: brief silence keeps speech state.
        assertTrue(gate.feed(silence))
        assertTrue(gate.feed(silence))
        assertFalse(gate.feed(silence))
        // Single pop never triggers.
        assertFalse(gate.feed(speech))
        assertFalse(gate.feed(silence))
        gate.reset()
        assertFalse(gate.isSpeech)
    }
}
