package com.shadow.agent

import com.shadow.agent.core.ApiKeyStepOutcome
import com.shadow.agent.core.LaunchRoute
import com.shadow.agent.core.OnboardingLogic
import com.shadow.agent.core.PermissionState
import com.shadow.agent.core.PermissionStep
import com.shadow.agent.live.LiveProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.0 onboarding routing, model persistence, permission states. */
class OnboardingLogicTest {

    @Test
    fun `completed onboarding routes straight home`() {
        assertEquals(
            LaunchRoute.HOME,
            OnboardingLogic.launchRoute(onboardingCompleted = true)
        )
    }

    @Test
    fun `first launch routes to api key onboarding`() {
        assertEquals(
            LaunchRoute.ONBOARDING_API_KEY,
            OnboardingLogic.launchRoute(onboardingCompleted = false)
        )
    }

    @Test
    fun `verified key outcome wins over skip`() {
        assertEquals(
            ApiKeyStepOutcome.VERIFIED,
            OnboardingLogic.apiKeyOutcome(verified = true, skipped = true)
        )
        assertEquals(
            ApiKeyStepOutcome.SKIPPED,
            OnboardingLogic.apiKeyOutcome(verified = false, skipped = true)
        )
        assertEquals(
            ApiKeyStepOutcome.PENDING,
            OnboardingLogic.apiKeyOutcome(verified = false, skipped = false)
        )
    }

    @Test
    fun `skipped key shows add pill and prompts on mic or send`() {
        assertTrue(OnboardingLogic.showAddApiKeyPill(hasApiKey = false))
        assertFalse(OnboardingLogic.showAddApiKeyPill(hasApiKey = true))
        assertTrue(OnboardingLogic.needsApiKeyPrompt(hasApiKey = false))
        assertFalse(OnboardingLogic.needsApiKeyPrompt(hasApiKey = true))
    }

    @Test
    fun `default model is paid fast tier and both models persist`() {
        assertEquals("gemini-live-1", LiveProtocol.DEFAULT_MODEL)
        assertEquals(
            "gemini-4-live",
            OnboardingLogic.sanitizeModel("gemini-4-live")
        )
        assertEquals(
            "gemini-live-1",
            OnboardingLogic.sanitizeModel("gemini-live-1")
        )
        assertTrue(OnboardingLogic.isFreeTier("gemini-4-live"))
        assertFalse(OnboardingLogic.isFreeTier("gemini-live-1"))
    }

    @Test
    fun `unknown stored model falls back to fast default`() {
        assertEquals(
            "gemini-live-1", OnboardingLogic.sanitizeModel(null)
        )
        assertEquals(
            "gemini-live-1",
            OnboardingLogic.sanitizeModel("gemini-2.0-flash-live-001")
        )
        assertEquals(
            "gemini-live-1", OnboardingLogic.sanitizeModel("")
        )
    }

    @Test
    fun `notifications auto verified before android 13`() {
        assertTrue(OnboardingLogic.notificationsAutoVerified(26))
        assertTrue(OnboardingLogic.notificationsAutoVerified(32))
        assertFalse(OnboardingLogic.notificationsAutoVerified(33))
        assertFalse(OnboardingLogic.notificationsAutoVerified(35))
    }

    @Test
    fun `permission steps advance one by one`() {
        var state = OnboardingLogic.initialPermissionState(
            sdkInt = 35,
            microphoneGranted = false,
            notificationsGranted = false,
            accessibilityEnabled = false
        )
        assertEquals(0, state.verifiedCount)
        assertEquals(PermissionStep.MICROPHONE, state.currentStep)
        assertFalse(state.canContinueToHome)

        state = OnboardingLogic.refresh(
            state, sdkInt = 35, microphoneGranted = true,
            notificationsGranted = false, accessibilityEnabled = false
        )
        assertEquals(1, state.verifiedCount)
        assertEquals(PermissionStep.NOTIFICATIONS, state.currentStep)
        assertTrue(state.canContinueToHome)

        state = OnboardingLogic.refresh(
            state, sdkInt = 35, microphoneGranted = true,
            notificationsGranted = true, accessibilityEnabled = false
        )
        assertEquals(2, state.verifiedCount)
        assertEquals(PermissionStep.ACCESSIBILITY, state.currentStep)

        state = OnboardingLogic.refresh(
            state, sdkInt = 35, microphoneGranted = true,
            notificationsGranted = true, accessibilityEnabled = true
        )
        assertEquals(3, state.verifiedCount)
        assertNull(state.currentStep)
    }

    @Test
    fun `old android counts notifications verified immediately`() {
        val state = OnboardingLogic.initialPermissionState(
            sdkInt = 29,
            microphoneGranted = false,
            notificationsGranted = false,
            accessibilityEnabled = false
        )
        assertTrue(state.notificationsVerified)
        assertEquals(1, state.verifiedCount)
    }

    @Test
    fun `accessibility skip finishes steps without verifying`() {
        var state = PermissionState(
            microphoneVerified = true, notificationsVerified = true
        )
        assertEquals(PermissionStep.ACCESSIBILITY, state.currentStep)
        state = OnboardingLogic.skipAccessibility(state)
        assertNull(state.currentStep)
        assertEquals(2, state.verifiedCount)
        assertTrue(state.canContinueToHome)
    }

    @Test
    fun `greeting follows time of day`() {
        assertEquals("Good morning, dost", OnboardingLogic.greeting(9))
        assertEquals("Good afternoon, dost", OnboardingLogic.greeting(14))
        assertEquals("Good evening, dost", OnboardingLogic.greeting(20))
        assertEquals("Good evening, dost", OnboardingLogic.greeting(2))
    }
}
