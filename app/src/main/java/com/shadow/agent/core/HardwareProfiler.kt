package com.shadow.agent.core

import android.app.ActivityManager
import android.content.Context
import com.shadow.agent.llm.InferenceConfig

/** Hardware tier that selects the model size, context length and cursor rate. */
enum class HardwareProfile {
    ECO,
    BALANCED,
    PERFORMANCE
}

/**
 * Reads the phone's real memory and CPU figures and maps them to a
 * [HardwareProfile]. Nothing is estimated from the model name or marketing
 * tier: the values come from [ActivityManager.MemoryInfo] and the runtime.
 */
class HardwareProfiler(context: Context) {

    private val appContext: Context = context.applicationContext

    /** Total physical RAM in bytes, as reported by the kernel. */
    fun totalRamBytes(): Long = memoryInfo().totalMem

    /** RAM currently available to apps without killing background processes. */
    fun availableRamBytes(): Long = memoryInfo().availMem

    /** Number of CPU cores visible to this process. */
    fun cpuCoreCount(): Int = Runtime.getRuntime().availableProcessors()

    /** True when Android reports the device is under memory pressure. */
    fun isLowMemory(): Boolean = memoryInfo().lowMemory

    fun profile(): HardwareProfile = profileForRam(totalRamBytes())

    fun getInferenceConfig(profile: HardwareProfile): InferenceConfig = when (profile) {
        HardwareProfile.ECO -> InferenceConfig.ECO
        HardwareProfile.BALANCED -> InferenceConfig.BALANCED
        HardwareProfile.PERFORMANCE -> InferenceConfig.PERFORMANCE
    }

    /** Accessibility cursor refresh rate for the tier. */
    fun getCursorFps(profile: HardwareProfile): Int = when (profile) {
        HardwareProfile.ECO -> 30
        HardwareProfile.BALANCED -> 60
        HardwareProfile.PERFORMANCE -> 60
    }

    private fun memoryInfo(): ActivityManager.MemoryInfo {
        val activityManager =
            appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return ActivityManager.MemoryInfo().also { info ->
            activityManager.getMemoryInfo(info)
        }
    }

    companion object {
        // Phones report less RAM than the marketed size because the kernel
        // and hardware reservations are excluded, so the tier boundaries sit
        // between the marketed sizes: up to 4 GB is ECO, 5-7 GB is
        // BALANCED, and 8 GB or more is PERFORMANCE.
        private const val ECO_MAX_BYTES = 4_500_000_000L
        private const val BALANCED_MAX_BYTES = 7_500_000_000L

        fun profileForRam(totalRamBytes: Long): HardwareProfile = when {
            totalRamBytes <= ECO_MAX_BYTES -> HardwareProfile.ECO
            totalRamBytes <= BALANCED_MAX_BYTES -> HardwareProfile.BALANCED
            else -> HardwareProfile.PERFORMANCE
        }
    }
}
