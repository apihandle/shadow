package com.shadow.agent.security

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * BiometricPrompt gate (v1.5.6, opt-in).
 *
 * Activities register themselves while resumed (MainActivity,
 * Mini Orb) so background tool execution can prompt on the
 * foreground activity. Branching comes from [BiometricLogic];
 * canAuthenticate is always pre-checked with the identical flags
 * the prompt will use. If no activity is foreground or biometric
 * is unavailable, [authenticate] returns false — the gated action
 * does not run, but the user is never locked out of the app.
 */
object BiometricGate {

    @Volatile
    private var activityRef: WeakReference<FragmentActivity>? = null

    fun register(activity: FragmentActivity) {
        activityRef = WeakReference(activity)
    }

    /** Foreground host activity, if any (QR scanner, v1.5.8). */
    fun currentActivity(): FragmentActivity? =
        activityRef?.get()?.takeIf {
            !it.isFinishing && !it.isDestroyed
        }

    fun unregister(activity: FragmentActivity) {
        if (activityRef?.get() === activity) activityRef = null
    }

    fun isDeviceSecure(context: Context): Boolean {
        val keyguard = context.getSystemService(
            Context.KEYGUARD_SERVICE
        ) as? KeyguardManager ?: return false
        return keyguard.isDeviceSecure
    }

    /** Raw BiometricManager result for the plan's exact flags. */
    fun canAuthenticateResult(context: Context): Int {
        val plan = BiometricLogic.plan(Build.VERSION.SDK_INT)
        return BiometricManager.from(context)
            .canAuthenticate(plan.authenticators)
    }

    /** True when the opt-in toggle may turn on right now. */
    fun canEnable(context: Context): Boolean =
        BiometricLogic.canEnable(
            sdkInt = Build.VERSION.SDK_INT,
            canAuthenticateResult = canAuthenticateResult(context),
            isDeviceSecure = isDeviceSecure(context)
        )

    fun unavailableMessage(context: Context): String =
        BiometricLogic.unavailableMessage(
            sdkInt = Build.VERSION.SDK_INT,
            canAuthenticateResult = canAuthenticateResult(context),
            isDeviceSecure = isDeviceSecure(context)
        )

    /**
     * Prompts on [activity] (or the registered foreground one).
     * Suspends until success / error / cancel; true only on
     * onAuthenticationSucceeded.
     */
    suspend fun authenticate(
        context: Context,
        title: String,
        subtitle: String? = null,
        activity: FragmentActivity? = null
    ): Boolean {
        val host = activity ?: activityRef?.get() ?: return false
        if (host.isFinishing || host.isDestroyed) return false
        if (!canEnable(context)) return false
        val plan = BiometricLogic.plan(Build.VERSION.SDK_INT)
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val prompt = BiometricPrompt(
                    host,
                    ContextCompat.getMainExecutor(host),
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(
                            result: BiometricPrompt.AuthenticationResult
                        ) {
                            if (continuation.isActive) {
                                continuation.resume(true)
                            }
                        }

                        override fun onAuthenticationError(
                            errorCode: Int,
                            errString: CharSequence
                        ) {
                            if (continuation.isActive) {
                                continuation.resume(false)
                            }
                        }
                        // onAuthenticationFailed (one bad read) keeps
                        // the prompt open for another try.
                    }
                )
                val builder = BiometricPrompt.PromptInfo.Builder()
                    .setTitle(title)
                    .setAllowedAuthenticators(plan.authenticators)
                if (subtitle != null) builder.setSubtitle(subtitle)
                plan.negativeButtonText?.let {
                    builder.setNegativeButtonText(it)
                }
                runCatching { prompt.authenticate(builder.build()) }
                    .onFailure {
                        if (continuation.isActive) {
                            continuation.resume(false)
                        }
                    }
                continuation.invokeOnCancellation {
                    runCatching { prompt.cancelAuthentication() }
                }
            }
        }
    }
}
