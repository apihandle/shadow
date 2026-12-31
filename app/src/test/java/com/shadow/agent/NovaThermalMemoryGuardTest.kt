package com.shadow.agent

import com.shadow.agent.core.NovaThermalMemoryGuard
import com.shadow.agent.core.ThermalLogic
import com.shadow.agent.core.ThermalTier
import com.shadow.agent.core.TrimAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Thermal/memory guard tests. Pure-logic cases need no Android; the guard
 * cases use the Robolectric application as context and an injected
 * torch-off counter instead of camera hardware.
 */
@RunWith(RobolectricTestRunner::class)
class NovaThermalMemoryGuardTest {

    // ---- ThermalLogic.tierForStatus ----

    @Test
    fun `tierForStatus maps every platform status`() {
        assertEquals(ThermalTier.NORMAL, ThermalLogic.tierForStatus(0)) // NONE
        assertEquals(ThermalTier.NORMAL, ThermalLogic.tierForStatus(1)) // LIGHT
        assertEquals(ThermalTier.MODERATE, ThermalLogic.tierForStatus(2)) // MODERATE
        assertEquals(ThermalTier.SEVERE, ThermalLogic.tierForStatus(3)) // SEVERE
        assertEquals(ThermalTier.SEVERE, ThermalLogic.tierForStatus(4)) // CRITICAL
        assertEquals(ThermalTier.SEVERE, ThermalLogic.tierForStatus(5)) // EMERGENCY
        assertEquals(ThermalTier.SEVERE, ThermalLogic.tierForStatus(6)) // SHUTDOWN
    }

    @Test
    fun `tierForStatus handles unknown values`() {
        assertEquals(ThermalTier.NORMAL, ThermalLogic.tierForStatus(-1))
        assertEquals(ThermalTier.SEVERE, ThermalLogic.tierForStatus(7))
        assertEquals(ThermalTier.SEVERE, ThermalLogic.tierForStatus(100))
    }

    // ---- ThermalLogic.policyFor ----

    @Test
    fun `normal policy is full quality with no banner`() {
        val policy = ThermalLogic.policyFor(ThermalTier.NORMAL)
        assertEquals(720, policy.maxVisionPx)
        assertEquals(1500L, policy.screenshotCooldownMs)
        assertFalse(policy.pauseWakeWord)
        assertFalse(policy.unbindCamera)
        assertFalse(policy.torchOff)
        assertFalse(policy.textFirstStudy)
        assertNull(policy.banner)
    }

    @Test
    fun `moderate policy is lightweight but keeps camera and torch`() {
        val policy = ThermalLogic.policyFor(ThermalTier.MODERATE)
        assertEquals(480, policy.maxVisionPx)
        assertEquals(3000L, policy.screenshotCooldownMs)
        assertTrue(policy.pauseWakeWord)
        assertFalse(policy.unbindCamera)
        assertFalse(policy.torchOff)
        assertFalse(policy.textFirstStudy)
        assertEquals(
            "Phone thoda garam hai — lightweight mode, " +
                "\"Hey Nova\" wake word pause hai",
            policy.banner
        )
    }

    @Test
    fun `severe policy unbinds camera, kills torch, goes text-first`() {
        val policy = ThermalLogic.policyFor(ThermalTier.SEVERE)
        assertEquals(480, policy.maxVisionPx)
        assertEquals(3000L, policy.screenshotCooldownMs)
        assertTrue(policy.pauseWakeWord)
        assertTrue(policy.unbindCamera)
        assertTrue(policy.torchOff)
        assertTrue(policy.textFirstStudy)
        assertEquals(
            "Phone zyada garam hai — lightweight mode, " +
                "\"Hey Nova\" wake word pause hai",
            policy.banner
        )
    }

    // ---- ThermalLogic.trimActionForLevel ----

    @Test
    fun `trimActionForLevel maps every platform level`() {
        assertEquals(TrimAction.TRIM_NOTES_AND_FLUSH, ThermalLogic.trimActionForLevel(80)) // COMPLETE
        assertEquals(TrimAction.TRIM_NOTES_AND_FLUSH, ThermalLogic.trimActionForLevel(60)) // MODERATE
        assertEquals(TrimAction.TRIM_NOTES_AND_FLUSH, ThermalLogic.trimActionForLevel(40)) // BACKGROUND
        assertEquals(TrimAction.FLUSH_CACHES, ThermalLogic.trimActionForLevel(20)) // UI_HIDDEN
        assertEquals(TrimAction.FLUSH_CACHES, ThermalLogic.trimActionForLevel(15)) // RUNNING_CRITICAL
        assertEquals(TrimAction.NONE, ThermalLogic.trimActionForLevel(10)) // RUNNING_LOW
        assertEquals(TrimAction.NONE, ThermalLogic.trimActionForLevel(5)) // RUNNING_MODERATE
        assertEquals(TrimAction.NONE, ThermalLogic.trimActionForLevel(0))
    }

    // ---- ThermalLogic.screenshotCooldownRemainingMs ----

    @Test
    fun `screenshot cooldown remaining cases`() {
        // No previous screenshot -> no wait.
        assertEquals(0L, ThermalLogic.screenshotCooldownRemainingMs(10_000L, 0L, 1500L))
        assertEquals(0L, ThermalLogic.screenshotCooldownRemainingMs(10_000L, -5L, 1500L))
        // Inside the cooldown -> the leftover.
        assertEquals(1000L, ThermalLogic.screenshotCooldownRemainingMs(10_500L, 10_000L, 1500L))
        assertEquals(1500L, ThermalLogic.screenshotCooldownRemainingMs(10_000L, 10_000L, 1500L))
        // Exactly elapsed and beyond -> no wait.
        assertEquals(0L, ThermalLogic.screenshotCooldownRemainingMs(11_500L, 10_000L, 1500L))
        assertEquals(0L, ThermalLogic.screenshotCooldownRemainingMs(20_000L, 10_000L, 1500L))
    }

    // ---- NovaThermalMemoryGuard thermal transitions ----

    @Test
    fun `guard fires torch-off once per transition into severe`() {
        var torchOffCount = 0
        val guard = NovaThermalMemoryGuard(
            context = RuntimeEnvironment.getApplication(),
            torchOffAction = { torchOffCount++ }
        )
        assertEquals(ThermalTier.NORMAL, guard.tier.value)

        guard.onThermalStatusChanged(2) // MODERATE
        assertEquals(ThermalTier.MODERATE, guard.tier.value)
        assertEquals(0, torchOffCount)

        guard.onThermalStatusChanged(3) // SEVERE: transition fires torch-off
        assertEquals(ThermalTier.SEVERE, guard.tier.value)
        assertEquals(1, torchOffCount)

        guard.onThermalStatusChanged(4) // still SEVERE: no re-fire
        assertEquals(ThermalTier.SEVERE, guard.tier.value)
        assertEquals(1, torchOffCount)

        guard.onThermalStatusChanged(0) // back to NORMAL
        assertEquals(ThermalTier.NORMAL, guard.tier.value)
        assertEquals(1, torchOffCount)

        guard.onThermalStatusChanged(5) // SEVERE again: fires again
        assertEquals(ThermalTier.SEVERE, guard.tier.value)
        assertEquals(2, torchOffCount)
    }

    @Test
    fun `guard policy follows current tier`() {
        val guard = NovaThermalMemoryGuard(
            context = RuntimeEnvironment.getApplication(),
            torchOffAction = {}
        )
        assertEquals(720, guard.policy.maxVisionPx)
        assertNull(guard.policy.banner)

        guard.onThermalStatusChanged(2)
        assertEquals(480, guard.policy.maxVisionPx)
        assertTrue(guard.policy.pauseWakeWord)
    }

    // ---- NovaThermalMemoryGuard trim handling ----

    @Test
    fun `handleTrimMemory flush level calls back and emits`() = runBlocking {
        val callbacks = mutableListOf<TrimAction>()
        val guard = NovaThermalMemoryGuard(
            context = RuntimeEnvironment.getApplication(),
            onTrimAction = { callbacks.add(it) },
            torchOffAction = {}
        )
        // Unconfined async subscribes synchronously before suspending on
        // first(), so the tryEmit below is delivered deterministically.
        val emitted = async(Dispatchers.Unconfined) { guard.trimEvents.first() }

        val action = guard.handleTrimMemory(20) // TRIM_MEMORY_UI_HIDDEN

        assertEquals(TrimAction.FLUSH_CACHES, action)
        assertEquals(listOf(TrimAction.FLUSH_CACHES), callbacks)
        assertEquals(TrimAction.FLUSH_CACHES, emitted.await())
    }

    @Test
    fun `handleTrimMemory low level is none and stays silent`() {
        val callbacks = mutableListOf<TrimAction>()
        val guard = NovaThermalMemoryGuard(
            context = RuntimeEnvironment.getApplication(),
            onTrimAction = { callbacks.add(it) },
            torchOffAction = {}
        )

        val action = guard.handleTrimMemory(5) // TRIM_MEMORY_RUNNING_MODERATE

        assertEquals(TrimAction.NONE, action)
        assertTrue(callbacks.isEmpty())
    }

    @Test
    fun `start and stop are idempotent`() {
        val guard = NovaThermalMemoryGuard(
            context = RuntimeEnvironment.getApplication(),
            torchOffAction = {}
        )
        guard.stop() // stop before start: no crash
        guard.start()
        guard.start() // second start: no-op
        guard.stop()
        guard.stop() // second stop: no-op
    }
}
