package com.shadow.agent.live

import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor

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

    /** True while at least one effect handle is held. */
    val isAttached: Boolean
        get() = echoCanceler != null || noiseSuppressor != null

    /**
     * Attaches effects to [audioSessionId] per the pure plan.
     * Any previous handles are released first, so re-attach after a
     * Bluetooth route switch never leaks native sessions. Failures
     * are swallowed per-effect: capture must never break because
     * an OEM effect misbehaves.
     */
    fun attach(audioSessionId: Int, userEnabled: Boolean) {
        release()
        val plan = AudioPreProcessorLogic.plan(
            userEnabled = userEnabled,
            echoCancelerAvailable = runCatching {
                echoCancelerAvailable()
            }.getOrDefault(false),
            noiseSuppressorAvailable = runCatching {
                noiseSuppressorAvailable()
            }.getOrDefault(false)
        )
        if (plan.attachEchoCanceler) {
            echoCanceler = runCatching {
                createEchoCanceler(audioSessionId)?.apply {
                    enabled = true
                }
            }.getOrNull()
        }
        if (plan.attachNoiseSuppressor) {
            noiseSuppressor = runCatching {
                createNoiseSuppressor(audioSessionId)?.apply {
                    enabled = true
                }
            }.getOrNull()
        }
    }

    /**
     * Frees both native handles. Idempotent and exception-safe:
     * safe from finally {}, error paths and repeated stops.
     */
    fun release() {
        val aec = echoCanceler
        val ns = noiseSuppressor
        echoCanceler = null
        noiseSuppressor = null
        runCatching { aec?.release() }
        runCatching { ns?.release() }
    }

    companion object {
        /** Real hardware availability for the Settings status. */
        fun hardwareEchoCancelerAvailable(): Boolean =
            runCatching { AcousticEchoCanceler.isAvailable() }
                .getOrDefault(false)

        fun hardwareNoiseSuppressorAvailable(): Boolean =
            runCatching { NoiseSuppressor.isAvailable() }
                .getOrDefault(false)
    }
}
