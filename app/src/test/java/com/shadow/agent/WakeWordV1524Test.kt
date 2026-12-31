package com.shadow.agent

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.shadow.agent.core.PreferencesStore
import com.shadow.agent.invocation.WakeEngineState
import com.shadow.agent.invocation.WakeServiceState
import com.shadow.agent.invocation.WakeWordConstants
import com.shadow.agent.invocation.WakeWordRuntime
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * v1.5.24 wake fix (Settings/runtime/prefs slice): atomic
 * WakeWordRuntime updates, diagnostics reset on (re)start,
 * heartbeat + failure-pill honesty, gate frame count,
 * NaN threshold guard, DataStore corruption degradation.
 * UI-only behaviour (resume resync, test-meter permission
 * split, battery/notification prompts, slider debounce) is
 * not unit-testable here and is verified by code inspection.
 */
class WakeWordV1524Test {

    // ---- Atomic runtime updates -----------------------------

    @Test
    fun runtime_updateIsAtomicUnderConcurrency() {
        val before = WakeWordRuntime.status.value
        try {
            WakeWordRuntime.publish(
                WakeWordRuntime.Status(inferenceErrors = 0)
            )
            val threads = (1..8).map {
                Thread {
                    repeat(500) {
                        WakeWordRuntime.update { s ->
                            s.copy(
                                inferenceErrors =
                                    s.inferenceErrors + 1
                            )
                        }
                    }
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            // No lost increments: value = transform(value)
            // would drop updates under this contention.
            assertEquals(
                4000,
                WakeWordRuntime.status.value.inferenceErrors
            )
        } finally {
            WakeWordRuntime.publish(before)
        }
    }

    @Test
    fun runtime_noteHeartbeatStamps() {
        val before = WakeWordRuntime.status.value
        try {
            WakeWordRuntime.publish(WakeWordRuntime.Status())
            WakeWordRuntime.noteHeartbeat(123_456L)
            assertEquals(
                123_456L,
                WakeWordRuntime.status.value.lastHeartbeatAtMs
            )
        } finally {
            WakeWordRuntime.publish(before)
        }
    }

    // ---- Diagnostics reset on start/restart -----------------

    @Test
    fun diagnostics_listeningResetsPeakAndLastError() {
        val dirty = WakeWordRuntime.Status(
            peakConfidence = 0.91f,
            lastError = "purana error",
            inferenceErrors = 7,
            lastInferenceError = "purana inference error",
            rms = 0.4f, confidence = 0.8f,
            gateOpen = true, gateFrames = 3
        )
        val s = WakeWordRuntime.listening(
            dirty, source = 6, threshold = 0.55f, nowMs = 999L
        )
        assertEquals(0f, s.peakConfidence)
        assertNull(s.lastError)
        assertEquals(0, s.inferenceErrors)
        assertNull(s.lastInferenceError)
        assertEquals(0f, s.rms)
        assertEquals(0f, s.confidence)
        assertFalse(s.gateOpen)
        assertEquals(999L, s.lastHeartbeatAtMs)
        assertTrue(s.running)
        assertEquals(
            WakeEngineState.LISTENING, s.engineState
        )
    }

    @Test
    fun diagnostics_resetForStartClearsStaleRun() {
        val dirty = WakeWordRuntime.Status(
            peakConfidence = 0.9f, lastError = "x",
            pauseReason = "y", normalizedEnergy = 0.2f
        )
        val s = WakeWordRuntime.resetForStart(dirty, 42L)
        assertEquals(0f, s.peakConfidence)
        assertNull(s.lastError)
        assertNull(s.pauseReason)
        assertEquals(0f, s.normalizedEnergy)
        assertEquals(42L, s.lastHeartbeatAtMs)
    }

    @Test
    fun diagnostics_errorCanMarkServiceStopped() {
        val running = WakeWordRuntime.listening(
            WakeWordRuntime.Status(), 6, 0.55f, nowMs = 1L
        )
        val inService = WakeWordRuntime.error(
            running, "mic busy"
        )
        // In-service error: FGS honestly still RUNNING.
        assertEquals(
            WakeServiceState.RUNNING, inService.serviceState
        )
        assertFalse(inService.micCaptureActive)
        val dead = WakeWordRuntime.error(
            running, "mic permission nahi mili",
            serviceState = WakeServiceState.STOPPED
        )
        assertEquals(
            WakeServiceState.STOPPED, dead.serviceState
        )
        assertEquals(WakeEngineState.ERROR, dead.engineState)
    }

    @Test
    fun diagnostics_stoppedClearsTestMode() {
        val s = WakeWordRuntime.stopped(
            WakeWordRuntime.Status(testMode = true),
            "Wake word band hai"
        )
        assertFalse(s.testMode)
        assertEquals(
            WakeServiceState.STOPPED, s.serviceState
        )
        assertFalse(s.micCaptureActive)
    }

    // ---- Heartbeat + failure pill ---------------------------

    @Test
    fun heartbeat_textIsHonest() {
        assertEquals(
            "Heartbeat: abhi tak nahi aaya",
            WakeWordRuntime.Status().heartbeatText(10_000L)
        )
        val s = WakeWordRuntime.Status(
            lastHeartbeatAtMs = 10_000L
        )
        assertEquals(
            "Heartbeat: abhi", s.heartbeatText(10_500L)
        )
        assertEquals(
            "Heartbeat: 5s pehle", s.heartbeatText(15_000L)
        )
        assertEquals(
            "Heartbeat: 2m 5s pehle",
            s.heartbeatText(135_000L)
        )
        // Clock skew never yields a negative age.
        assertEquals(
            "Heartbeat: abhi", s.heartbeatText(9_000L)
        )
    }

    @Test
    fun failurePill_onlyWhenSomethingIsWrong() {
        // Opted out + stopped: not a failure.
        assertNull(
            WakeWordRuntime.Status()
                .failureReasonPill(optedIn = false)
        )
        // Listening: no pill.
        val listening = WakeWordRuntime.listening(
            WakeWordRuntime.Status(), 6, 0.55f, nowMs = 1L
        )
        assertNull(listening.failureReasonPill(optedIn = true))
        // Opted in but stopped: pill with reason.
        val stopped = WakeWordRuntime.stopped(
            listening, "service band ho gaya"
        )
        assertEquals(
            "Wake word band hai: service band ho gaya",
            stopped.failureReasonPill(optedIn = true)
        )
        // Paused: pill with pause reason.
        val paused = WakeWordRuntime.paused(
            listening, "Battery Saver on hai", 0.55f
        )
        assertEquals(
            "Wake word pause: Battery Saver on hai",
            paused.failureReasonPill(optedIn = true)
        )
        // Error: pill even before opt-in state is known.
        val error = WakeWordRuntime.error(
            listening, "Model load fail"
        )
        assertEquals(
            "Wake word fail: Model load fail",
            error.failureReasonPill(optedIn = false)
        )
        // Test meter owning the mic is not a failure.
        assertNull(
            paused.copy(testMode = true)
                .failureReasonPill(optedIn = true)
        )
    }

    @Test
    fun gate_requiredFramesIsExposedConstant() {
        // Whatever the engine constant is, the badge/runtime
        // must show exactly it (was hardcoded 4 in Settings).
        assertEquals(
            WakeWordConstants.ENERGY_GATE_FRAMES,
            WakeWordRuntime.Status().gateRequiredFrames
        )
    }

    // ---- Threshold NaN guard --------------------------------

    @Test
    fun threshold_nanAndInfinityFallBackToDefault() {
        assertEquals(
            PreferencesStore.DEFAULT_WAKE_THRESHOLD,
            PreferencesStore.sanitizeWakeThreshold(Float.NaN)
        )
        assertEquals(
            PreferencesStore.DEFAULT_WAKE_THRESHOLD,
            PreferencesStore.sanitizeWakeThreshold(
                Float.NaN, userSet = true
            )
        )
        assertEquals(
            PreferencesStore.DEFAULT_WAKE_THRESHOLD,
            PreferencesStore.sanitizeWakeThreshold(
                Float.POSITIVE_INFINITY, userSet = true
            )
        )
        assertEquals(
            PreferencesStore.DEFAULT_WAKE_THRESHOLD,
            PreferencesStore.sanitizeWakeThreshold(
                Float.NEGATIVE_INFINITY
            )
        )
        // Finite choices still clamp/preserve as before.
        assertEquals(
            0.90f,
            PreferencesStore.sanitizeWakeThreshold(
                1.4f, userSet = true
            )
        )
    }

    // ---- DataStore corruption degradation -------------------

    private fun storeThrowing(
        error: Throwable
    ): PreferencesStore = PreferencesStore(
        object : DataStore<Preferences> {
            override val data: Flow<Preferences>
                get() = flow { throw error }

            override suspend fun updateData(
                transform: suspend (Preferences) -> Preferences
            ): Preferences = throw error
        }
    )

    @Test
    fun prefs_corruptionDegradesToDefaults() = runBlocking {
        val prefs = storeThrowing(
            CorruptionException("damaged file")
        ).preferences.first()
        // Wake word safely OFF with the default threshold;
        // collectors get defaults instead of a crash.
        assertFalse(prefs.wakeWordOptIn)
        assertEquals(
            PreferencesStore.DEFAULT_WAKE_THRESHOLD,
            prefs.wakeThreshold
        )
    }

    @Test
    fun prefs_ioErrorDegradesToDefaults() = runBlocking {
        val prefs = storeThrowing(
            IOException("disk gone")
        ).preferences.first()
        assertFalse(prefs.wakeWordOptIn)
    }

    @Test
    fun prefs_nonIoErrorStillPropagates() = runBlocking {
        try {
            storeThrowing(
                IllegalStateException("bug")
            ).preferences.first()
            fail("non-IO error must propagate")
        } catch (expected: IllegalStateException) {
            assertEquals("bug", expected.message)
        }
    }
}
