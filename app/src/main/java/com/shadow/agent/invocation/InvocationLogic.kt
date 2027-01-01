package com.shadow.agent.invocation

import kotlin.math.sqrt

/**
 * Pure, unit-tested decision logic for system-wide invocation
 * (v1.5.3): Quick Settings tile launch branching, assist-intent
 * routing, wake-word Zero-Harm guards and the VAD gate.
 *
 * The trained "Hey Nova" model (user's own voice, trained
 * locally) is bundled in assets ([MODEL_BUNDLED] is true);
 * detection is real on-device inference, never faked, and the
 * guards below still gate every start.
 */
object InvocationLogic {

    /** True only when a real trained wake-word model ships. */
    const val MODEL_BUNDLED = true

    /** Wake listening pauses at or below this percent (v2). */
    const val LOW_BATTERY_PERCENT = 15

    /**
     * Battery percent from a BATTERY_CHANGED intent's level/
     * scale extras; -1 when unknown (never pauses on unknown).
     */
    fun batteryPercent(level: Int, scale: Int): Int =
        if (level >= 0 && scale > 0) level * 100 / scale else -1

    /** True at/below 15% (unknown -1 is not low). */
    fun isLowBattery(percent: Int): Boolean =
        percent in 0..LOW_BATTERY_PERCENT

    // BatteryManager constants, mirrored for JVM tests.
    const val BATTERY_STATUS_CHARGING = 2
    const val BATTERY_STATUS_FULL = 5

    /**
     * Charging for the low-battery exception (v1.5.24): plugged
     * in counts even when the status is NOT_CHARGING (battery
     * held at a charge limit / full) — the phone is on external
     * power, so <=15% must not pause wake. [plugged] is
     * BatteryManager.EXTRA_PLUGGED (0 = on battery).
     */
    fun isCharging(status: Int, plugged: Int): Boolean =
        plugged != 0 ||
            status == BATTERY_STATUS_CHARGING ||
            status == BATTERY_STATUS_FULL

    enum class TileLaunchMode { PENDING_INTENT, LEGACY_INTENT }

    /**
     * Android 14 (API 34) requires startActivityAndCollapse(
     * PendingIntent); the Intent overload throws there. API 26-33
     * uses the Intent overload.
     */
    fun tileLaunchMode(sdkInt: Int): TileLaunchMode =
        if (sdkInt >= 34) TileLaunchMode.PENDING_INTENT
        else TileLaunchMode.LEGACY_INTENT

    enum class AssistRoute { MINI_ORB, OPEN_MAIN }

    /**
     * ACTION_ASSIST / ACTION_VOICE_COMMAND open the floating Mini
     * Orb sheet over the current app; anything else (or a missing
     * API key, where onboarding/settings is needed) opens Nova.
     */
    fun assistRoute(action: String?, hasApiKey: Boolean): AssistRoute {
        if (!hasApiKey) return AssistRoute.OPEN_MAIN
        return when (action) {
            "android.intent.action.ASSIST",
            "android.intent.action.VOICE_COMMAND",
            null -> AssistRoute.MINI_ORB
            else -> AssistRoute.OPEN_MAIN
        }
    }

    /** Where a heard "Hey Nova" may actually go (v1.5.24). */
    enum class WakeEntryRoute {
        HOME_LIVE, MINI_ORB, OPEN_MAIN_ADD_API_KEY
    }

    /**
     * Honest no-key explanation (v1.5.24): without a Gemini API
     * key a wake can neither start Live nor show the Mini Orb
     * voice sheet, so it routes to Nova main / onboarding and
     * SAYS why instead of silently opening the app.
     */
    const val NO_API_KEY_WAKE_EXPLANATION =
        "\"Hey Nova\" suna gaya, lekin Gemini API key nahi " +
            "hai — pehle key lagao, phir voice chalegi."

    /** Intent extra flagging a no-key wake landing in main. */
    const val EXTRA_WAKE_NO_API_KEY =
        "com.shadow.agent.extra.WAKE_NO_API_KEY"

    // screenOn/deviceLocked kept for call-site compatibility;
    // the v1.5.26 hard guard no longer lets them override a
    // foreground MainActivity into the external overlay.
    @Suppress("UNUSED_PARAMETER")
    fun wakeEntryRoute(
        hasApiKey: Boolean,
        mainActivityForeground: Boolean,
        screenOn: Boolean,
        deviceLocked: Boolean
    ): WakeEntryRoute = when {
        !hasApiKey -> WakeEntryRoute.OPEN_MAIN_ADD_API_KEY
        // Hard guard (v1.5.26): MainActivity foreground
        // (resumed or started/visible) always routes Home,
        // never the external Mini Orb dark overlay —
        // screen/lock readings do not override it.
        mainActivityForeground -> WakeEntryRoute.HOME_LIVE
        else -> WakeEntryRoute.MINI_ORB
    }

    enum class WakeDecision {
        READY,
        DISABLED_BY_USER,
        MODEL_NOT_BUNDLED,
        LOW_BATTERY,
        BATTERY_SAVER,
        IN_CALL,
        SCREEN_OFF_NOT_CHARGING
    }

    data class WakeEnvironment(
        val userOptIn: Boolean,
        val modelBundled: Boolean = MODEL_BUNDLED,
        val batteryPercent: Int,
        val charging: Boolean,
        val batterySaverOn: Boolean,
        val inCall: Boolean,
        val screenOn: Boolean,
        /**
         * True when the microphone foreground service is
         * actually running (v1.5.21): screen-off/locked then
         * keeps listening instead of pausing. Callers without
         * an FGS (test meter) leave this false.
         */
        val foregroundServiceEnabled: Boolean = false
    )

    /**
     * Zero-Harm wake-word guards, in priority order. Screen-off
     * listening needs charging OR the microphone foreground
     * service (v1.5.21: FGS enabled = keep listening with the
     * screen off/locked); auto-pause at/below 15%
     * battery ONLY when not charging (v1.5.24 charging
     * exception: on external power the guard has nothing to
     * protect), on Battery Saver, and during calls. Low
     * battery outranks Battery Saver so the surfaced reason
     * is the binding one — "saver off karo" must not promise
     * a resume that a 10% battery would still block. With no model
     * bundled the answer is always MODEL_NOT_BUNDLED once the user
     * opts in, so no mic service starts without the model.
     */
    fun wakeDecision(env: WakeEnvironment): WakeDecision = when {
        !env.userOptIn -> WakeDecision.DISABLED_BY_USER
        !env.modelBundled -> WakeDecision.MODEL_NOT_BUNDLED
        env.inCall -> WakeDecision.IN_CALL
        isLowBattery(env.batteryPercent) && !env.charging ->
            WakeDecision.LOW_BATTERY
        env.batterySaverOn -> WakeDecision.BATTERY_SAVER
        !env.screenOn && !env.charging &&
            !env.foregroundServiceEnabled ->
            WakeDecision.SCREEN_OFF_NOT_CHARGING
        else -> WakeDecision.READY
    }

    fun wakeStatusText(decision: WakeDecision): String = when (decision) {
        WakeDecision.READY -> "Hey Nova sunne ke liye ready hai."
        WakeDecision.DISABLED_BY_USER ->
            "Wake word band hai (default). On karne par " +
                "\"Hey Nova\" sunne ke liye mic chalega."
        WakeDecision.MODEL_NOT_BUNDLED ->
            "Hey Nova model abhi bundled nahi hai — wake word " +
                "abhi kaam nahi karega, mic start nahi hoga."
        WakeDecision.LOW_BATTERY ->
            "Battery 15% ya usse kam hai aur charging nahi " +
                "hai — wake word pause hai. Charger lagate hi " +
                "ya battery 15% se upar jaate hi khud chalega."
        WakeDecision.BATTERY_SAVER ->
            "Battery Saver on hai — wake word pause hai. " +
                "Saver off hote hi khud chalega; charging se " +
                "is pause par farak nahi padta."
        WakeDecision.IN_CALL ->
            "Call ke dauran wake word pause rahega."
        WakeDecision.SCREEN_OFF_NOT_CHARGING ->
            "Wake word screen off par sirf charging ya " +
                "foreground service ke saath chalega."
    }

    /**
     * Lightweight VAD: RMS energy of a PCM16 frame against a
     * threshold, so a future classifier runs only during speech.
     * Pure math, no allocation beyond the input frame.
     */
    fun frameRms(samples: ShortArray): Double {
        if (samples.isEmpty()) return 0.0
        var sum = 0.0
        for (s in samples) {
            val v = s.toDouble() / Short.MAX_VALUE
            sum += v * v
        }
        return sqrt(sum / samples.size)
    }

    fun isSpeechFrame(
        samples: ShortArray,
        threshold: Double = DEFAULT_VAD_THRESHOLD
    ): Boolean = frameRms(samples) >= threshold

    const val DEFAULT_VAD_THRESHOLD = 0.02

    /**
     * Stateful VAD gate: speech is declared only after
     * [requiredFrames] consecutive speech frames, and clears after
     * [requiredFrames] consecutive silent frames (hangover), so a
     * single click/pop never triggers classification.
     */
    class VadGate(
        private val threshold: Double = DEFAULT_VAD_THRESHOLD,
        private val requiredFrames: Int = 3
    ) {
        private var speechRun = 0
        private var silenceRun = 0
        var isSpeech: Boolean = false
            private set

        fun feed(samples: ShortArray): Boolean {
            if (isSpeechFrame(samples, threshold)) {
                speechRun++
                silenceRun = 0
                if (speechRun >= requiredFrames) isSpeech = true
            } else {
                silenceRun++
                speechRun = 0
                if (silenceRun >= requiredFrames) isSpeech = false
            }
            return isSpeech
        }

        fun reset() {
            speechRun = 0
            silenceRun = 0
            isSpeech = false
        }
    }
}
