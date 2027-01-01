package com.shadow.agent

import com.shadow.agent.invocation.WakeModelShapeLogic
import com.shadow.agent.security.PrivacyShieldLogic
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.25 hotfix: bundled wake model is NHWC
 * [1, 74, 40, 1] and v1.5.24's shape validator rejected
 * it on device ("model input shape [1, 74, 40, 1] is not
 * [74, 40] log-mel"), so the model never loaded and
 * AudioRecord never started. Plus Settings theme /
 * FLAG_SECURE scoping.
 */
class V1525HotfixTest {

    @Test
    fun modelShape_allLogMelLayoutsAccepted() {
        // 4D NHWC — the actual bundled model shape.
        assertNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 74, 40, 1), intArrayOf(1, 2)
            )
        )
        assertNull(
            WakeModelShapeLogic.validate(
                intArrayOf(-1, 74, 40, 1), intArrayOf(1, 2)
            )
        )
        // 3D batched and 2D bare grid.
        assertNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 74, 40), intArrayOf(1, 2)
            )
        )
        assertNull(
            WakeModelShapeLogic.validate(
                intArrayOf(74, 40), intArrayOf(2)
            )
        )
        // Single-score outputs.
        assertNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 74, 40, 1), intArrayOf(1, 1)
            )
        )
        assertNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 74, 40, 1), intArrayOf(1)
            )
        )
    }

    @Test
    fun modelShape_wrongShapesStillRejected() {
        // Transposed mel in every layout.
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 40, 74, 1), intArrayOf(1, 2)
            )
        )
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(40, 74), intArrayOf(1, 2)
            )
        )
        // Channel dim must be exactly 1.
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 74, 40, 3), intArrayOf(1, 2)
            )
        )
        // Batch must be 1/dynamic, grid must be 74x40.
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(2, 74, 40, 1), intArrayOf(1, 2)
            )
        )
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 74, 41, 1), intArrayOf(1, 2)
            )
        )
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(74, 40, 1), intArrayOf(1, 2)
            )
        )
        // Extra output classes / bad output shapes.
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 74, 40, 1), intArrayOf(1, 3)
            )
        )
        assertNotNull(
            WakeModelShapeLogic.validate(
                intArrayOf(1, 74, 40, 1), intArrayOf()
            )
        )
    }

    @Test
    fun modelShape_positiveClassIndex() {
        assertEquals(
            1,
            WakeModelShapeLogic.positiveClassIndex(
                intArrayOf(1, 2)
            )
        )
        assertEquals(
            0,
            WakeModelShapeLogic.positiveClassIndex(
                intArrayOf(1, 1)
            )
        )
        assertEquals(
            2,
            WakeModelShapeLogic.outputElementCount(
                intArrayOf(1, 2)
            )
        )
        assertEquals(
            1,
            WakeModelShapeLogic.outputElementCount(
                intArrayOf(1)
            )
        )
        assertNull(
            WakeModelShapeLogic.outputElementCount(
                intArrayOf(1, 4)
            )
        )
    }

    /**
     * The ACTUAL bundled asset: parse its TFLite flatbuffer
     * (Model -> subgraphs[0] -> inputs/outputs -> tensor
     * shapes) and assert the engine's validator accepts
     * exactly those shapes. Native interpreter.run on a
     * dummy 74x40 buffer is covered by
     * WakeWordModelInstrumentedTest (JNI cannot run in a
     * JVM unit test).
     */
    @Test
    fun bundledModelAssetShapeAccepted() {
        val file = listOf(
            File("src/main/assets/hey_nova_int8.tflite"),
            File("app/src/main/assets/hey_nova_int8.tflite")
        ).firstOrNull { it.exists() }
        assertTrue("wake model asset missing", file != null)
        val shapes = TfliteShapeParser.ioShapes(file!!.readBytes())
        assertEquals(
            listOf(1, 74, 40, 1), shapes.first.toList()
        )
        assertEquals(listOf(1, 2), shapes.second.toList())
        assertNull(
            WakeModelShapeLogic.validate(
                shapes.first, shapes.second
            )
        )
        // Dummy log-mel buffer the engine feeds: 74x40
        // float32 native order = 11840 bytes (int8 model
        // quantizes to 2960; element count is what matters).
        val dummy = ByteBuffer
            .allocateDirect(74 * 40 * 4)
            .order(ByteOrder.nativeOrder())
        repeat(74 * 40) { dummy.putFloat(-4f) }
        dummy.rewind()
        assertEquals(74 * 40 * 4, dummy.remaining())
    }

    @Test
    fun flagSecure_onlySecretEntryScreens() {
        assertTrue(
            PrivacyShieldLogic.shouldSecure("phone_lock_security")
        )
        assertTrue(
            PrivacyShieldLogic.shouldSecure("gemini_api_voice")
        )
        assertTrue(
            PrivacyShieldLogic.shouldSecure("api_key_vault")
        )
        // Hub + non-secret screens stay screenshot-friendly.
        assertFalse(PrivacyShieldLogic.shouldSecure("settings"))
        assertFalse(PrivacyShieldLogic.shouldSecure("backup"))
        assertFalse(PrivacyShieldLogic.shouldSecure("home"))
        assertFalse(PrivacyShieldLogic.shouldSecure(null))
    }

    @Test
    fun settingsTheme_followsAppThemeNotForcedDark() {
        val main = sourceFile(
            "java/com/shadow/agent/MainActivity.kt"
        ).readText()
        assertFalse(
            "Settings must not be forced to DARK appearance",
            main.contains(
                "RootScreen.SETTINGS -> AppearanceMode.DARK"
            ) || main.contains(
                "RootScreen.PERMISSIONS,\n" +
                    "        RootScreen.SETTINGS"
            )
        )
        val settings = sourceFile(
            "java/com/shadow/agent/ui/settings/" +
                "SettingsScreen.kt"
        ).readText()
        // No hardcoded dark palette constants in Settings.
        for (dark in listOf(
            "ShadowTextPrimary", "ShadowTextSecondary",
            "ShadowBackground", "ShadowSurfaceSoft",
            "ShadowSurfaceRaised", "ShadowAmber"
        )) {
            assertFalse(
                "SettingsScreen still hardcodes $dark",
                settings.contains(dark)
            )
        }
        assertTrue(settings.contains("LocalShadowPalette"))
        // FLAG_SECURE scoped to lock + API key categories.
        assertTrue(
            settings.contains("SettingsCategory.LOCK_SECURITY")
        )
        assertTrue(
            settings.contains("SettingsCategory.GEMINI_VOICE")
        )
        assertFalse(
            settings.contains("SecureScreenEffect(enabled = true)")
        )
    }

    private fun sourceFile(relative: String): File =
        listOf(
            File("src/main/$relative"),
            File("app/src/main/$relative")
        ).first { it.exists() }

    /**
     * Minimal TFLite flatbuffer reader: just enough of the
     * Model/SubGraph/Tensor schema to read input/output
     * tensor shapes from the bundled asset in a JVM test.
     */
    private object TfliteShapeParser {
        fun ioShapes(bytes: ByteArray): Pair<IntArray, IntArray> {
            val buf = ByteBuffer.wrap(bytes)
                .order(ByteOrder.LITTLE_ENDIAN)
            fun u16(o: Int) = buf.getShort(o).toInt() and 0xFFFF
            fun u32(o: Int) = buf.getInt(o)
            fun field(table: Int, index: Int): Int? {
                val vtable = table - u32(table)
                if (4 + index * 2 >= u16(vtable)) return null
                val offset = u16(vtable + 4 + index * 2)
                return if (offset == 0) null else table + offset
            }
            fun vectorBase(pos: Int): Pair<Int, Int> {
                val vector = pos + u32(pos)
                return vector + 4 to u32(vector)
            }
            fun tableVector(pos: Int): List<Int> {
                val (base, count) = vectorBase(pos)
                return List(count) { base + it * 4 + u32(base + it * 4) }
            }
            fun intVector(pos: Int): IntArray {
                val (base, count) = vectorBase(pos)
                return IntArray(count) { u32(base + it * 4) }
            }
            val root = u32(0)
            // Model.subgraphs = field 2; SubGraph.tensors = 0,
            // inputs = 1, outputs = 2; Tensor.shape = 0.
            val subgraph = tableVector(field(root, 2)!!)[0]
            val tensors = tableVector(field(subgraph, 0)!!)
            val inputIndex = intVector(field(subgraph, 1)!!)[0]
            val outputIndex = intVector(field(subgraph, 2)!!)[0]
            return intVector(field(tensors[inputIndex], 0)!!) to
                intVector(field(tensors[outputIndex], 0)!!)
        }
    }
}
