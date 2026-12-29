package com.shadow.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shadow.agent.invocation.LogMelExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Real TFLite load + dummy 1.5 s PCM inference on device.
 * (Native JNI cannot run in JVM unit tests; CI unit tests
 * cover the asset header + mel parity instead.)
 */
@RunWith(AndroidJUnit4::class)
class WakeWordModelInstrumentedTest {

    @Test
    fun modelLoadsAndInfersSilence() {
        val context = InstrumentationRegistry
            .getInstrumentation().targetContext
        val bytes = context.assets.open("hey_nova_int8.tflite")
            .use { it.readBytes() }
        assertTrue(bytes.isNotEmpty())
        val buffer = ByteBuffer.allocateDirect(bytes.size)
            .order(ByteOrder.nativeOrder())
        buffer.put(bytes); buffer.rewind()
        Interpreter(buffer).use { interpreter ->
            val mel = LogMelExtractor().extract(FloatArray(24000))
            assertEquals(74 * 40, mel.size)
            val inputTensor = interpreter.getInputTensor(0)
            val input = ByteBuffer.allocateDirect(
                mel.size * inputTensor.dataType().byteSize()
            ).order(ByteOrder.nativeOrder())
            val q = inputTensor.quantizationParams()
            mel.forEach {
                val v = (it / q.scale + q.zeroPoint).toInt()
                    .coerceIn(-128, 127)
                input.put(v.toByte())
            }
            input.rewind()
            val output = ByteBuffer.allocateDirect(2)
                .order(ByteOrder.nativeOrder())
            interpreter.run(input, output)
            output.rewind()
            val outQ = interpreter.getOutputTensor(0)
                .quantizationParams()
            val scores = FloatArray(2) {
                (output.get().toInt() - outQ.zeroPoint) * outQ.scale
            }
            // Silence must not look like "Hey Nova".
            assertTrue(scores[1] < 0.85f)
        }
    }
}
