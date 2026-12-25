package com.shadow.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.shadow.agent.accessibility.UiTreeSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class UiTreeSerializerTest {

    private val serializer = UiTreeSerializer()

    private fun node(
        text: String = "",
        contentDesc: String = "",
        bounds: Rect = Rect(0, 0, 200, 80),
        clickable: Boolean = false,
        editable: Boolean = false,
        password: Boolean = false,
        visible: Boolean = true,
        className: String = "android.widget.Button"
    ): AccessibilityNodeInfo {
        val info = AccessibilityNodeInfo.obtain()
        info.className = className
        info.text = text
        info.contentDescription = contentDesc
        info.setBoundsInScreen(bounds)
        info.isClickable = clickable
        info.isEditable = editable
        info.isPassword = password
        info.isVisibleToUser = visible
        return info
    }

    private fun rootWith(vararg children: AccessibilityNodeInfo):
        AccessibilityNodeInfo {
        val root = node(
            bounds = Rect(0, 0, 1080, 2400),
            className = "android.widget.FrameLayout"
        )
        root.packageName = "com.example.app"
        children.forEach { shadowOf(root).addChild(it) }
        return root
    }

    @Test
    fun `password nodes are strictly redacted`() {
        val snapshot = serializer.serialize(
            rootWith(
                node(
                    text = "hunter2secret",
                    contentDesc = "Password field",
                    editable = true,
                    password = true,
                    bounds = Rect(40, 400, 1040, 520),
                    className = "android.widget.EditText"
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(1, snapshot.elements.size)
        val element = snapshot.elements.first()
        assertEquals("[REDACTED_PASSWORD]", element.text)
        assertEquals("[REDACTED_PASSWORD]", element.contentDesc)
        assertTrue(element.isPassword)
        assertFalse(snapshot.compactPromptText.contains("hunter2secret"))
    }

    @Test
    fun `otp field value is redacted but label survives`() {
        val snapshot = serializer.serialize(
            rootWith(
                node(
                    text = "482910",
                    contentDesc = "Enter OTP",
                    editable = true,
                    bounds = Rect(40, 400, 1040, 520),
                    className = "android.widget.EditText"
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        val element = snapshot.elements.first()
        assertEquals("[REDACTED_CODE]", element.text)
        assertEquals("Enter OTP", element.contentDesc)
        assertFalse(snapshot.compactPromptText.contains("482910"))
    }

    @Test
    fun `invisible and zero area nodes are skipped`() {
        val snapshot = serializer.serialize(
            rootWith(
                node(
                    text = "Hidden",
                    visible = false,
                    bounds = Rect(0, 0, 200, 80)
                ),
                node(
                    text = "Zero area",
                    bounds = Rect(100, 100, 100, 100)
                ),
                node(
                    text = "Off screen",
                    bounds = Rect(2000, 0, 2200, 80)
                ),
                node(
                    text = "Visible",
                    clickable = true,
                    bounds = Rect(40, 200, 500, 300)
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(listOf("Visible"), snapshot.elements.map { it.text })
    }

    @Test
    fun `elements are capped at sixty and sorted top to bottom`() {
        val children = (1..80).map { index ->
            node(
                text = "Item $index",
                clickable = true,
                bounds = Rect(
                    40,
                    (80 - index) * 28,
                    1040,
                    (80 - index) * 28 + 24
                )
            )
        }.toTypedArray()
        val snapshot = serializer.serialize(
            rootWith(*children),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(60, snapshot.elements.size)
        val tops = snapshot.elements.map { it.bounds.top }
        assertEquals(tops.sorted(), tops)
        assertEquals((1..60).toList(), snapshot.elements.map { it.id })
    }

    @Test
    fun `centers are computed from bounds`() {
        val snapshot = serializer.serialize(
            rootWith(
                node(
                    text = "Search",
                    clickable = true,
                    bounds = Rect(100, 200, 500, 400)
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        val element = snapshot.elements.first()
        assertEquals(300, element.centerX)
        assertEquals(300, element.centerY)
    }

    @Test
    fun `screen hash is deterministic and content sensitive`() {
        fun snapshotWith(label: String) = serializer.serialize(
            rootWith(
                node(
                    text = label,
                    clickable = true,
                    bounds = Rect(40, 200, 500, 300)
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        val first = snapshotWith("Search")
        val second = snapshotWith("Search")
        val changed = snapshotWith("Settings")
        assertEquals(first.screenHash, second.screenHash)
        assertEquals(64, first.screenHash.length)
        assertFalse(first.screenHash == changed.screenHash)
        assertEquals("com.example.app", first.packageName)
    }

    @Test
    fun `null root produces empty snapshot`() {
        val snapshot = serializer.serialize(null, 1080, 2400)
        assertTrue(snapshot.elements.isEmpty())
        assertEquals("", snapshot.packageName)
    }
}
