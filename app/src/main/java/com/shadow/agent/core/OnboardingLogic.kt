package com.shadow.agent.core

import com.shadow.agent.live.LiveProtocol

/** Where the app routes after the splash screen. */
enum class LaunchRoute { ONBOARDING_API_KEY, HOME }

/** How the user got past onboarding Page 1. */
enum class ApiKeyStepOutcome { VERIFIED, SKIPPED, PENDING }

/** One permission step on onboarding Page 2. */
enum class PermissionStep { MICROPHONE, NOTIFICATIONS, ACCESSIBILITY }

/** Live verification state of the three Page 2 steps. */
data class PermissionState(
    val microphoneVerified: Boolean = false,
    val notificationsVerified: Boolean = false,
    val accessibilityVerified: Boolean = false,
    val accessibilitySkipped: Boolean = false
) {
    val verifiedCount: Int
        get() = listOf(
            microphoneVerified, notificationsVerified, accessibilityVerified
        ).count { it }

    /** First step still needing attention, or null when all are done. */
    val currentStep: PermissionStep?
        get() = when {
            !microphoneVerified -> PermissionStep.MICROPHONE
            !notificationsVerified -> PermissionStep.NOTIFICATIONS
            !accessibilityVerified && !accessibilitySkipped ->
                PermissionStep.ACCESSIBILITY
            else -> null
        }

    /** Continue to Home unlocks once the microphone is verified. */
    val canContinueToHome: Boolean get() = microphoneVerified
}

/**
 * Pure onboarding/routing logic for v1.2.0 — no Android APIs, so every
 * transition is unit-testable on the JVM.
 */
object OnboardingLogic {

    fun launchRoute(onboardingCompleted: Boolean): LaunchRoute =
        if (onboardingCompleted) LaunchRoute.HOME
        else LaunchRoute.ONBOARDING_API_KEY

    /** Page 1 outcome from what the user actually did. */
    fun apiKeyOutcome(verified: Boolean, skipped: Boolean): ApiKeyStepOutcome =
        when {
            verified -> ApiKeyStepOutcome.VERIFIED
            skipped -> ApiKeyStepOutcome.SKIPPED
            else -> ApiKeyStepOutcome.PENDING
        }

    /** Home shows the Add API Key pill only when no key is saved. */
    fun showAddApiKeyPill(hasApiKey: Boolean): Boolean = !hasApiKey

    /** Mic/Send prompt for a key instead of failing silently. */
    fun needsApiKeyPrompt(hasApiKey: Boolean): Boolean = !hasApiKey

    /**
     * Model to persist: only the two known Live models are accepted;
     * anything else falls back to the free-tier default so a stale or
     * corrupt preference can never break connecting.
     */
    fun sanitizeModel(stored: String?): String =
        if (stored in LiveProtocol.MODEL_OPTIONS) stored!!
        else LiveProtocol.DEFAULT_MODEL

    fun isFreeTier(model: String): Boolean =
        model == LiveProtocol.FREE_TIER_MODEL

    /**
     * Notifications need a runtime dialog only on Android 13+ (API 33+);
     * on API 26-32 they are verified automatically.
     */
    fun notificationsAutoVerified(sdkInt: Int): Boolean = sdkInt < 33

    fun initialPermissionState(
        sdkInt: Int,
        microphoneGranted: Boolean,
        notificationsGranted: Boolean,
        accessibilityEnabled: Boolean
    ): PermissionState = PermissionState(
        microphoneVerified = microphoneGranted,
        notificationsVerified =
            notificationsAutoVerified(sdkInt) || notificationsGranted,
        accessibilityVerified = accessibilityEnabled
    )

    /** Re-check after a runtime dialog or returning from Settings. */
    fun refresh(
        state: PermissionState,
        sdkInt: Int,
        microphoneGranted: Boolean,
        notificationsGranted: Boolean,
        accessibilityEnabled: Boolean
    ): PermissionState = state.copy(
        microphoneVerified = microphoneGranted,
        notificationsVerified =
            notificationsAutoVerified(sdkInt) || notificationsGranted,
        accessibilityVerified = accessibilityEnabled
    )

    fun skipAccessibility(state: PermissionState): PermissionState =
        state.copy(accessibilitySkipped = true)

    /** Time-aware greeting for the Home screen. */
    fun greeting(hourOfDay: Int): String = when (hourOfDay) {
        in 5..11 -> "Good morning, dost"
        in 12..16 -> "Good afternoon, dost"
        else -> "Good evening, dost"
    }
}
