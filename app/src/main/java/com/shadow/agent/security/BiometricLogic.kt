package com.shadow.agent.security

import androidx.biometric.BiometricManager.Authenticators

/**
 * Pure BiometricPrompt branching (v1.5.6), API 26-35.
 *
 * API 30+: BIOMETRIC_STRONG | DEVICE_CREDENTIAL and NO negative
 * button (combining DEVICE_CREDENTIAL with setNegativeButtonText
 * throws IllegalArgumentException).
 * API 26-29: BIOMETRIC_WEAK with a "Cancel" negative button, and
 * the caller must first check KeyguardManager.isDeviceSecure —
 * without a secure lock screen the toggle stays off so the user
 * is never locked out.
 *
 * The authenticator constants are compile-time ints, so this
 * object is unit-testable on the JVM.
 */
object BiometricLogic {

    data class Plan(
        val authenticators: Int,
        val negativeButtonText: String?,
        val requiresDeviceSecureCheck: Boolean
    )

    fun plan(sdkInt: Int): Plan =
        if (sdkInt >= 30) {
            Plan(
                authenticators = Authenticators.BIOMETRIC_STRONG or
                    Authenticators.DEVICE_CREDENTIAL,
                negativeButtonText = null,
                requiresDeviceSecureCheck = false
            )
        } else {
            Plan(
                authenticators = Authenticators.BIOMETRIC_WEAK,
                negativeButtonText = "Cancel",
                requiresDeviceSecureCheck = true
            )
        }

    /**
     * Whether the opt-in toggle may turn on: the device must report
     * BIOMETRIC_SUCCESS for the exact flags the prompt will use,
     * and on API 26-29 a secure lock screen must exist.
     */
    fun canEnable(
        sdkInt: Int,
        canAuthenticateResult: Int,
        isDeviceSecure: Boolean
    ): Boolean {
        val plan = plan(sdkInt)
        if (plan.requiresDeviceSecureCheck && !isDeviceSecure) {
            return false
        }
        return canAuthenticateResult ==
            androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS
    }

    /** User-facing reason the toggle cannot turn on (never a lockout). */
    fun unavailableMessage(
        sdkInt: Int,
        canAuthenticateResult: Int,
        isDeviceSecure: Boolean
    ): String = when {
        plan(sdkInt).requiresDeviceSecureCheck && !isDeviceSecure ->
            "Pehle phone me PIN/pattern lock lagao, phir ye on hoga."
        canAuthenticateResult ==
            androidx.biometric.BiometricManager
                .BIOMETRIC_ERROR_NONE_ENROLLED ->
            "Phone me fingerprint/face ya PIN set nahi hai — " +
                "pehle Settings me set karo."
        canAuthenticateResult ==
            androidx.biometric.BiometricManager
                .BIOMETRIC_ERROR_NO_HARDWARE ->
            "Is phone me biometric hardware nahi hai."
        else ->
            "Biometric abhi available nahi hai, isliye toggle off raha."
    }
}
