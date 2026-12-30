package com.shadow.agent.live

import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log

/**
 * Hardware echo/noise cancellation for Gemini Live mic capture
 * (v1.5.9, spec Section 17).
 *
 * Zero-Harm: pure in-flight HAL/DSP processing — no audio is saved,
 * effects live only while the mic runs, and [release] is idempotent
 * so every teardown path (stop, error, route switch, finally) can
 * call it safely. When the OEM HAL lacks AEC/NS this is a graceful
 * no-op and capture continues on the plain mic path; availability is
 * reported honestly, never mocked.
 */

/** One native AudioEffect handle, abstracted for unit tests. */
interface AudioEffectHandle {
    var enabled: Boolean
    fun release()
}

/** Pure attach/source decisions, unit-tested without Android. */
object AudioPreProcessorLogic {

    /** Which effects to attach for one mic session. */
    data class AttachPlan(
        val attachEchoCanceler: Boolean,
        val attachNoiseSuppressor: Boolean
    ) {
        val anyAttached: Boolean
            get() = attachEchoCanceler || attachNoiseSuppressor
    }

    /**
     * Attach only what the user left enabled AND the hardware
     * actually offers. Toggle OFF attaches nothing (plain mic).
     */
    fun plan(
        userEnabled: Boolean,
        echoCancelerAvailable: Boolean,
        noiseSuppressorAvailable: Boolean
    ): AttachPlan = AttachPlan(
        attachEchoCanceler = userEnabled && echoCancelerAvailable,
        attachNoiseSuppressor = userEnabled && noiseSuppressorAvailable
    )

    /**
     * Audio sources to try, in order: VOICE_COMMUNICATION first (it
     * enables the platform voice-processing path), plain MIC only as
     * an OEM fallback when the first fails to initialise.
     */
    val SOURCE_ORDER: List<Int> = listOf(
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        MediaRecorder.AudioSource.MIC
    )

    /** Honest one-line hardware status for Settings. */
    fun statusText(
        userEnabled: Boolean,
        echoCancelerAvailable: Boolean,
        noiseSuppressorAvailable: Boolean
    ): String = when {
        !echoCancelerAvailable && !noiseSuppressorAvailable ->
            "Is phone me hardware echo/noise cancellation " +
                "available nahi hai — mic normal chalega."
        !userEnabled ->
            "Off hai. On karne par speaker ki awaaz mic me " +
                "echo nahi karegi."
        echoCancelerAvailable && noiseSuppressorAvailable ->
            "Hardware echo cancellation + noise suppression " +
                "dono available hain."
        echoCancelerAvailable ->
            "Hardware echo cancellation available hai " +
                "(noise suppression nahi)."
        else ->
            "Hardware noise suppression available hai " +
                "(echo cancellation nahi)."
    }
}

/**
 * Owns the AEC/NS handles for one mic session. Factories are
 * injectable so attach/release logic is unit-testable; production
 * defaults wrap the real platform effects.
 */
class AudioPreProcessorController(
    private val createEchoCanceler: (Int) -> AudioEffectHandle? =
        { sessionId ->
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(sessionId)?.let { fx ->
                    object : AudioEffectHandle {
                        override var enabled: Boolean
                            get() = fx.enabled
                            set(value) { fx.enabled = value }
                        override fun release() = fx.release()
                    }
                }
            } else {
                null
            }
        },
    private val createNoiseSuppressor: (Int) -> AudioEffectHandle? =
        { sessionId ->
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(sessionId)?.let { fx ->
                    object : AudioEffectHandle {
                        override var enabled: Boolean
                            get() = fx.enabled
                            set(value) { fx.enabled = value }
                        override fun release() = fx.release()
                    }
                }
            } else {
                null
            }
        },
    private val echoCancelerAvailable: () -> Boolean =
        { AcousticEchoCanceler.isAvailable() },
    private val noiseSuppressorAvailable: () -> Boolean =
        { NoiseSuppressor.isAvailable() }
) {
    private var echoCanceler: AudioEffectHandle? = null
    private var noiseSuppressor: AudioEffectHandle? = null

    /**
     * Guards both handles: attach (mic start / route switch) and
     * release (stop / capture finally / error paths) run on
     * different threads, and an unsynchronized pair could leak a
     * native session or release a handle twice (v1.5.18).
     */
    private val lock = Any()

    /** True while at least one effect handle is held. */
    val isAttached: Boolean
        get() = synchronized(lock) {
            echoCanceler != null || noiseSuppressor != null
        }

    /**
     * Attaches effects to [audioSessionId] per the pure plan.
     * Any previous handles are released first, so re-attach after a
     * Bluetooth route switch never leaks native sessions. Failures
     * are logged per-effect and that effect stays unattached:
     * capture must never break because an OEM effect misbehaves.
     */
    fun attach(audioSessionId: Int, userEnabled: Boolean) {
        synchronized(lock) {
            releaseLocked()
            val plan = AudioPreProcessorLogic.plan(
                userEnabled = userEnabled,
                echoCancelerAvailable = availability(
                    "echoCanceler", echoCancelerAvailable
                ),
                noiseSuppressorAvailable = availability(
                    "noiseSuppressor", noiseSuppressorAvailable
                )
            )
            if (plan.attachEchoCanceler) {
                echoCanceler = createEnabled(
                    "echoCanceler", audioSessionId, createEchoCanceler
                )
            }
            if (plan.attachNoiseSuppressor) {
                noiseSuppressor = createEnabled(
                    "noiseSuppressor", audioSessionId,
                    createNoiseSuppressor
                )
            }
        }
    }

    /** Availability probe: a throwing OEM HAL means unavailable. */
    private fun availability(
        name: String,
        probe: () -> Boolean
    ): Boolean = try {
        probe()
    } catch (error: Exception) {
        logWarn("event=preprocessor_availability_failed " +
            "effect=$name error=${error.javaClass.simpleName}")
        false
    }

    /**
     * Creates and enables one effect. If enabling throws, the
     * just-created native handle is released before returning
     * null — the old runCatching shape leaked it (v1.5.18).
     * Capture continues without the effect; failure is logged,
     * never presented as attached.
     */
    private fun createEnabled(
        name: String,
        audioSessionId: Int,
        factory: (Int) -> AudioEffectHandle?
    ): AudioEffectHandle? {
        val handle = try {
            factory(audioSessionId)
        } catch (error: Exception) {
            logWarn("event=preprocessor_create_failed " +
                "effect=$name error=${error.javaClass.simpleName}")
            return null
        } ?: return null
        return try {
            handle.enabled = true
            handle
        } catch (error: Exception) {
            logWarn("event=preprocessor_enable_failed " +
                "effect=$name error=${error.javaClass.simpleName}")
            releaseHandle(name, handle)
            null
        }
    }

    private fun releaseHandle(name: String, handle: AudioEffectHandle?) {
        try {
            handle?.release()
        } catch (error: Exception) {
            logWarn("event=preprocessor_release_failed " +
                "effect=$name error=${error.javaClass.simpleName}")
        }
    }

    /**
     * Frees both native handles. Idempotent and exception-safe:
     * safe from finally {}, error paths and repeated stops.
     */
    fun release() {
        synchronized(lock) { releaseLocked() }
    }

    /** Caller holds [lock]; fields cleared before native calls. */
    private fun releaseLocked() {
        val aec = echoCanceler
        val ns = noiseSuppressor
        echoCanceler = null
        noiseSuppressor = null
        releaseHandle("echoCanceler", aec)
        releaseHandle("noiseSuppressor", ns)
    }

    companion object {
        private const val TAG = "NovaAudioPreProc"

        /**
         * Failure logging must never throw: on JVM unit tests
         * android.util.Log is a stub (isReturnDefaultValues =
         * false) and a throwing Log.w inside a catch block
         * would mask the handled failure (v1.5.18 CI fix).
         */
        private fun logWarn(message: String) {
            runCatching { Log.w(TAG, message) }
        }

        /** Real hardware availability for the Settings status. */
        fun hardwareEchoCancelerAvailable(): Boolean = try {
            AcousticEchoCanceler.isAvailable()
        } catch (error: Exception) {
            logWarn("event=preprocessor_availability_failed " +
                "effect=echoCanceler " +
                "error=${error.javaClass.simpleName}")
            false
        }

        fun hardwareNoiseSuppressorAvailable(): Boolean = try {
            NoiseSuppressor.isAvailable()
        } catch (error: Exception) {
            logWarn("event=preprocessor_availability_failed " +
                "effect=noiseSuppressor " +
                "error=${error.javaClass.simpleName}")
            false
        }
    }
}
