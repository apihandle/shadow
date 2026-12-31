package com.shadow.agent

import com.shadow.agent.invocation.InvocationLogic
import com.shadow.agent.invocation.LogMelExtractor
import com.shadow.agent.invocation.NovaWakeWordEngine
import com.shadow.agent.invocation.WakeWordConstants
import com.shadow.agent.invocation.WakeWordRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/** v1.5.14 wake-word fix tests. */
class WakeWordFixTest {

    @Test
    fun thresholdClampedToSliderRange() {
        assertEquals(0.30f, WakeWordConstants.clampThreshold(0.1f), 0f)
        assertEquals(0.90f, WakeWordConstants.clampThreshold(1.5f), 0f)
        assertEquals(0.85f, WakeWordConstants.clampThreshold(0.85f), 0f)
    }

    @Test
    fun failureReasonsAreExactAndDistinct() {
        val noPerm = WakeWordRuntime.reasonFor(
            NovaWakeWordEngine.StartResult.NO_PERMISSION
        )
        assertTrue(noPerm.contains("permission"))
        val lowBatt = WakeWordRuntime.reasonFor(
            NovaWakeWordEngine.StartResult.NOT_READY,
            InvocationLogic.WakeDecision.LOW_BATTERY
        )
        assertTrue(lowBatt.contains("15%"))
        val mic = WakeWordRuntime.reasonFor(
            NovaWakeWordEngine.StartResult.MIC_FAILED,
            detail = "state=0"
        )
        assertTrue(mic.contains("AudioRecord"))
        assertTrue(mic.contains("state=0"))
        assertEquals(
            "Listening",
            WakeWordRuntime.reasonFor(
                NovaWakeWordEngine.StartResult.STARTED
            )
        )
    }

    /**
     * Log-mel parity with the Python training pipeline
     * (train_model.py: periodic Hann, rfft 1024, HTK mel
     * 80-7600, log(x+1e-6); PCM scaled /32768 in
     * prepare_data.py, mirrored by engine step[i]/32768f).
     * Expected values computed with numpy float64.
     */
    @Test
    fun logMelMatchesPythonTraining() {
        val extractor = LogMelExtractor()
        val silence = extractor.extract(FloatArray(24000))
        assertEquals(74 * 40, silence.size)
        assertEquals(-13.815511f, silence[0], 0.001f)

        val constant = extractor.extract(
            FloatArray(24000) { 0.5f }
        )
        assertEquals(-0.808745f, constant[0], 0.01f)
        assertEquals(-8.003813f, constant[5], 0.01f)
        assertEquals(-11.58545f, constant[10], 0.01f)

        val sine = extractor.extract(FloatArray(24000) { n ->
            (0.5 * sin(2.0 * PI * 440.0 * n / 16000.0)).toFloat()
        })
        assertEquals(-7.914297f, sine[0], 0.02f)
        assertEquals(8.791787f, sine[5], 0.02f)
        assertEquals(-7.810223f, sine[10], 0.02f)
        assertEquals(-7.777782f, sine[36 * 40 + 10], 0.02f)
    }

    /**
     * Model asset ships and is a real TFLite flatbuffer
     * (identifier "TFL3" at offset 4). Native load+inference
     * is covered by the instrumented test — the TFLite JNI
     * library cannot run in a JVM unit test.
     */
    @Test
    fun modelAssetPresentAndValidHeader() {
        val candidates = listOf(
            File("src/main/assets/hey_nova_int8.tflite"),
            File("app/src/main/assets/hey_nova_int8.tflite")
        )
        val file = candidates.firstOrNull { it.exists() }
        assertTrue(
            "hey_nova_int8.tflite missing from assets",
            file != null
        )
        val bytes = file!!.readBytes()
        // No exact-size assert: the model asset is retrained
        // and replaced independently of this code.
        assertTrue(bytes.size > 1000)
        assertEquals("TFL3", String(bytes, 4, 4, Charsets.US_ASCII))
        val config = candidates.map {
            File(it.parentFile, "hey_nova_config.json")
        }.first { it.exists() }
        assertTrue(config.length() > 0)
        assertTrue(config.readText().contains(".tflite"))
    }

    @Test
    fun normalizeWindow_quietMicBoostedCapped() {
        // v1.5.24: quiet window RMS 0.01 -> toward the 0.06
        // training level via the live SoftVoiceAgc path.
        val quiet = FloatArray(24000) { 0.01f }
        val out = WakeWordConstants.normalizeWindow(quiet)
        val rms = com.shadow.agent.invocation.RmsGate.rms(out)
        assertTrue(rms > 0.055 && rms < 0.065)
        // Loud window RMS 0.50 -> scaled down toward 0.06.
        val loud = FloatArray(24000) { 0.50f }
        val out2 = WakeWordConstants.normalizeWindow(loud)
        val rms2 = com.shadow.agent.invocation.RmsGate.rms(out2)
        assertTrue(rms2 > 0.055 && rms2 < 0.065)
        // Silence untouched.
        val sil = WakeWordConstants.normalizeWindow(
            FloatArray(24000)
        )
        assertTrue(sil.all { it == 0f })
    }
}
