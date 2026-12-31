package com.shadow.agent.core

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** How hot the phone is, collapsed from the platform thermal statuses. */
enum class ThermalTier { NORMAL, MODERATE, SEVERE }

/**
 * What Nova should do at a given [ThermalTier]. Pure data — the UI and
 * engines read the current policy and adapt; nothing here touches hardware
 * except the severe-tier torch-off in [NovaThermalMemoryGuard].
 */
data class ThermalPolicy(
    /** Longest edge (px) vision/screenshot frames should be scaled to. */
    val maxVisionPx: Int,
    /** Minimum gap between screenshots. */
    val screenshotCooldownMs: Long,
    /** Wake-word engine should stay paused while this is true. */
    val pauseWakeWord: Boolean,
    /** Camera should be unbound (UI collects the tier flow and unbinds). */
    val unbindCamera: Boolean,
    /** Torch should be forced off. */
    val torchOff: Boolean,
    /** Study mode should prefer text over camera/vision. */
    val textFirstStudy: Boolean,
    /** Hinglish banner for the user, or null when nothing to show. */
    val banner: String?
)

/** What to do when Android asks the app to trim memory. */
enum class TrimAction { NONE, FLUSH_CACHES, TRIM_NOTES_AND_FLUSH }

/**
 * Pure thermal/memory decision logic — no Android APIs, so every mapping is
 * unit-testable on the JVM. Status/level ints mirror the platform constants:
 * `PowerManager.THERMAL_STATUS_*` and
 * `android.content.ComponentCallbacks2.TRIM_MEMORY_*`.
 */
object ThermalLogic {

    // PowerManager thermal statuses (API 29+):
    // NONE=0, LIGHT=1, MODERATE=2, SEVERE=3, CRITICAL=4, EMERGENCY=5, SHUTDOWN=6.
    fun tierForStatus(status: Int): ThermalTier = when {
        status < 0 -> ThermalTier.NORMAL // unknown negative: assume fine
        status <= 1 -> ThermalTier.NORMAL // NONE, LIGHT
        status == 2 -> ThermalTier.MODERATE
        else -> ThermalTier.SEVERE // SEVERE..SHUTDOWN and anything hotter
    }

    fun policyFor(tier: ThermalTier): ThermalPolicy = when (tier) {
        ThermalTier.NORMAL -> ThermalPolicy(
            maxVisionPx = 720,
            screenshotCooldownMs = 1500L,
            pauseWakeWord = false,
            unbindCamera = false,
            torchOff = false,
            textFirstStudy = false,
            banner = null
        )
        ThermalTier.MODERATE -> ThermalPolicy(
            maxVisionPx = 480,
            screenshotCooldownMs = 3000L,
            pauseWakeWord = true,
            unbindCamera = false,
            torchOff = false,
            textFirstStudy = false,
            banner = "Phone thoda garam hai — lightweight mode, " +
                "\"Hey Nova\" wake word pause hai"
        )
        ThermalTier.SEVERE -> ThermalPolicy(
            maxVisionPx = 480,
            screenshotCooldownMs = 3000L,
            pauseWakeWord = true,
            unbindCamera = true,
            torchOff = true,
            textFirstStudy = true,
            banner = "Phone zyada garam hai — lightweight mode, " +
                "\"Hey Nova\" wake word pause hai"
        )
    }

    // ComponentCallbacks2 trim levels:
    // RUNNING_MODERATE=5, RUNNING_LOW=10, RUNNING_CRITICAL=15, UI_HIDDEN=20,
    // BACKGROUND=40, MODERATE=60, COMPLETE=80.
    fun trimActionForLevel(level: Int): TrimAction = when {
        level >= 40 -> TrimAction.TRIM_NOTES_AND_FLUSH // BACKGROUND and worse
        level >= 15 -> TrimAction.FLUSH_CACHES // RUNNING_CRITICAL, UI_HIDDEN
        else -> TrimAction.NONE // RUNNING_LOW / RUNNING_MODERATE / below
    }

    /**
     * Honest wake-pause reason per tier (v1.5.24): MODERATE
     * already pauses wake, so the status must say so (and
     * that it self-resumes on cooling) instead of a generic
     * "phone garam hai" that reads like a fault. Null when
     * wake is not thermally paused.
     */
    fun wakePauseReason(tier: ThermalTier): String? =
        when (tier) {
            ThermalTier.NORMAL -> null
            ThermalTier.MODERATE ->
                "Phone thoda garam hai — wake word pause hai, " +
                    "thanda hote hi khud chalega"
            ThermalTier.SEVERE ->
                "Phone zyada garam hai — wake word pause hai, " +
                    "thanda hote hi khud chalega"
        }

    /**
     * Milliseconds still to wait before the next screenshot is allowed.
     * 0 when there was no previous screenshot ([lastScreenshotMs] <= 0) or
     * the cooldown has already elapsed.
     */
    fun screenshotCooldownRemainingMs(
        nowMs: Long,
        lastScreenshotMs: Long,
        cooldownMs: Long
    ): Long {
        if (lastScreenshotMs <= 0L) return 0L
        val elapsedMs = nowMs - lastScreenshotMs
        return if (elapsedMs >= cooldownMs) 0L else cooldownMs - elapsedMs
    }
}

/**
 * Event-driven thermal + memory guard. ZERO polling: the platform pushes
 * thermal-status changes (API 29+ `PowerManager.OnThermalStatusChangedListener`)
 * and the app forwards `onTrimMemory` levels into [handleTrimMemory].
 * Zero new permissions — thermal status and torch-off need none.
 *
 * Consumers collect [tier] (or read [policy]) and adapt: smaller vision
 * frames, longer screenshot cooldown, banner display, and — at SEVERE —
 * camera unbind, which is handled by the UI collecting the tier flow (this
 * guard deliberately does not own the camera lifecycle). [ThermalPolicy.pauseWakeWord]
 * is likewise only a policy flag: NovaWakeWordService honours it by pausing the engine
 * until its model ships, so nothing here starts or stops it directly.
 *
 * The one hardware action taken here is forcing the torch off on the
 * transition into [ThermalTier.SEVERE] (repeated SEVERE callbacks do not
 * re-fire it). [torchOffAction] is injectable so tests can count firings
 * without camera hardware; when null, the real CameraManager path runs.
 *
 * Below API 29 there is no thermal-status API, so [start] is a no-op and
 * the tier stays [ThermalTier.NORMAL]; trim handling works on every API.
 */
class NovaThermalMemoryGuard(
    context: Context,
    private val onTrimAction: (TrimAction) -> Unit = {},
    private val torchOffAction: (() -> Unit)? = null
) {
    private val appContext: Context = context.applicationContext

    private val _tier = MutableStateFlow(ThermalTier.NORMAL)

    /** Current thermal tier; collect this to react to changes. */
    val tier: StateFlow<ThermalTier> = _tier.asStateFlow()

    /** Policy for the current tier. */
    val policy: ThermalPolicy get() = ThermalLogic.policyFor(_tier.value)

    private val _trimEvents = MutableSharedFlow<TrimAction>(
        replay = 0,
        extraBufferCapacity = 4
    )

    /** Non-NONE trim actions as they happen (also sent to the constructor callback). */
    val trimEvents: SharedFlow<TrimAction> = _trimEvents.asSharedFlow()

    // Stored as Any? on purpose: PowerManager.OnThermalStatusChangedListener
    // only exists on API 29+, and a field typed with a missing class can
    // break class loading on API 26-28. It is only ever created, cast and
    // removed inside SDK_INT >= 29 guarded code below.
    private var thermalListener: Any? = null
    private var started = false

    /**
     * Starts listening for thermal-status changes. Idempotent. On API 29+
     * the current status is applied immediately, then updates arrive via
     * the listener on the main executor. Below API 29 this is a no-op.
     */
    fun start() {
        if (started) return
        started = true
        if (Build.VERSION.SDK_INT < 29) return
        runCatching {
            val powerManager = appContext.getSystemService(PowerManager::class.java)
                ?: return
            onThermalStatusChanged(powerManager.currentThermalStatus)
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                onThermalStatusChanged(status)
            }
            thermalListener = listener
            powerManager.addThermalStatusListener(
                ContextCompat.getMainExecutor(appContext),
                listener
            )
        }
    }

    /** Stops listening. Idempotent; safe to call without [start]. */
    fun stop() {
        if (!started) return
        started = false
        if (Build.VERSION.SDK_INT < 29) return
        val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener
        thermalListener = null
        if (listener == null) return
        runCatching {
            appContext.getSystemService(PowerManager::class.java)
                ?.removeThermalStatusListener(listener)
        }
    }

    /**
     * Applies a platform thermal status. Public so the platform listener
     * and tests share one path. On the transition into
     * [ThermalTier.SEVERE] the torch is forced off exactly once; staying
     * SEVERE across further callbacks does not re-fire it.
     */
    fun onThermalStatusChanged(status: Int) {
        val previous = _tier.value
        val next = ThermalLogic.tierForStatus(status)
        _tier.value = next
        if (next == ThermalTier.SEVERE && previous != ThermalTier.SEVERE) {
            turnTorchOff()
        }
    }

    /**
     * Forwards an `onTrimMemory` level. Non-NONE actions are delivered to
     * the constructor callback and emitted on [trimEvents]; the computed
     * action is returned either way.
     */
    fun handleTrimMemory(level: Int): TrimAction {
        val action = ThermalLogic.trimActionForLevel(level)
        if (action != TrimAction.NONE) {
            onTrimAction(action)
            _trimEvents.tryEmit(action)
        }
        return action
    }

    private fun turnTorchOff() {
        val injected = torchOffAction
        if (injected != null) {
            runCatching { injected() }
            return
        }
        runCatching {
            val cameraManager = appContext.getSystemService(CameraManager::class.java)
                ?: return
            for (cameraId in cameraManager.cameraIdList) {
                runCatching {
                    val hasFlash = cameraManager
                        .getCameraCharacteristics(cameraId)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    if (hasFlash) {
                        cameraManager.setTorchMode(cameraId, false)
                    }
                }
            }
        }
    }
}
