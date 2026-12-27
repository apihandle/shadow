package com.shadow.agent

import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.accessibility.ScreenLogic
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenLogicTest {

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        hint: String = "",
        viewId: String = "",
        clickable: Boolean = false,
        editable: Boolean = false,
        focused: Boolean = false,
        password: Boolean = false,
        parentId: Int? = null,
        top: Int = id * 100,
        left: Int = 0,
        right: Int = 200,
        bottom: Int = top + 80,
        tooltip: String = "",
        pane: String = ""
    ) = RawNode(
        id = id, text = text, contentDescription = desc,
        hintText = hint, viewId = viewId, isClickable = clickable,
        isEditable = editable, isFocused = focused,
        isPassword = password, parentId = parentId,
        boundsLeft = left, boundsTop = top,
        boundsRight = right, boundsBottom = bottom,
        tooltipText = tooltip, paneTitle = pane
    )

    @Test
    fun `tap matches contentDescription and viewId for search icon`() {
        val nodes = listOf(
            node(1, text = "Home", clickable = true),
            node(2, desc = "Search", clickable = true),
            node(3, viewId = "com.google.android.youtube:id/search_button")
        )
        assertEquals(2, ScreenLogic.matchTapTarget(nodes, "Search")?.id)
        assertEquals(
            2, ScreenLogic.matchTapTarget(nodes, "search")?.id
        )
        // viewId-only node resolves when it is the only candidate
        assertEquals(
            3,
            ScreenLogic.matchTapTarget(listOf(nodes[2]), "Search")?.id
        )
        assertEquals(
            3,
            ScreenLogic.matchTapTarget(
                listOf(nodes[2]), "search_button"
            )?.id
        )
        val hinted = listOf(node(4, hint = "Search YouTube", editable = true))
        assertEquals(
            4, ScreenLogic.matchTapTarget(hinted, "Search YouTube")?.id
        )
    }

    @Test
    fun `clickable parent traversal walks up`() {
        val nodes = listOf(
            node(1, clickable = true),
            node(2, parentId = 1),
            node(3, desc = "Search", parentId = 2)
        )
        val ancestor = ScreenLogic.clickableAncestor(nodes, nodes[2])
        assertEquals(1, ancestor?.id)
        assertNull(
            ScreenLogic.clickableAncestor(
                listOf(node(9, desc = "x")), node(9, desc = "x")
            )
        )
    }

    @Test
    fun `get_screen_elements filters decorative and redacts secrets`() {
        val nodes = listOf(
            node(1), // decorative empty -> dropped
            node(2, text = "anime", editable = true, hint = "Search"),
            node(3, text = "hunter2", password = true, editable = true),
            node(4, text = "123456", hint = "Enter OTP", editable = true),
            node(5, desc = "Search", clickable = true)
        )
        val filtered = ScreenLogic.filterElements(nodes)
        assertEquals(4, filtered.size)
        val json = ScreenLogic.snapshotJson("com.youtube", nodes)
        assertTrue(json.contains("com.youtube"))
        assertTrue(json.contains("[REDACTED_PASSWORD]"))
        assertTrue(json.contains("[REDACTED_CODE]"))
        assertFalse(json.contains("hunter2"))
        assertFalse(json.contains("123456"))
        assertTrue(json.contains("\"isClickable\":true"))
        assertTrue(json.contains("\"bounds\""))
    }

    @Test
    fun `type_text schema has submit boolean default true`() {
        val decls = LiveProtocol.toolDeclarations()
        val typeText = decls.map { it.jsonObject }
            .first { it["name"]?.jsonPrimitive?.content == "type_text" }
        val props = typeText["parameters"]!!.jsonObject["properties"]!!
            .jsonObject
        assertEquals(
            "BOOLEAN",
            props["submit"]!!.jsonObject["type"]?.jsonPrimitive?.content
        )
        assertTrue(props.containsKey("target"))
        val required = typeText["parameters"]!!.jsonObject["required"]!!
            .jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("text"), required)
        // submit defaults true, explicit false respected
        assertTrue(
            LiveProtocol.submitArg(
                ToolCall("1", "type_text", mapOf("text" to "anime"))
            )
        )
        assertFalse(
            LiveProtocol.submitArg(
                ToolCall(
                    "1", "type_text",
                    mapOf("text" to "anime", "submit" to "false")
                )
            )
        )
        // new tools declared
        val names = decls.map {
            it.jsonObject["name"]?.jsonPrimitive?.content
        }
        assertTrue("get_screen_elements" in names)
        assertTrue("press_enter" in names)
    }

    @Test
    fun `submit plan and fallback target selection`() {
        assertEquals(
            listOf("IME_ENTER", "SUBMIT_BUTTON", "IME_ACTION_TAP"),
            ScreenLogic.submitPlan(34)
        )
        assertEquals(
            listOf("SUBMIT_BUTTON", "IME_ACTION_TAP"),
            ScreenLogic.submitPlan(28)
        )
        val nodes = listOf(
            node(1, text = "anime", clickable = true),
            node(2, desc = "Search", clickable = true)
        )
        // exact suggestion wins over generic search button
        assertEquals(1, ScreenLogic.matchSubmitTarget(nodes, "anime")?.id)
        assertEquals(2, ScreenLogic.matchSubmitTarget(nodes, "xyz")?.id)
    }

    @Test
    fun `editable matching prefers target then focused then first`() {
        val nodes = listOf(
            node(1, hint = "Comment", editable = true),
            node(2, hint = "Search YouTube", editable = true),
            node(3, hint = "Other", editable = true, focused = true)
        )
        assertEquals(2, ScreenLogic.matchEditable(nodes, "Search")?.id)
        assertEquals(3, ScreenLogic.matchEditable(nodes, null)?.id)
        assertEquals(
            1,
            ScreenLogic.matchEditable(nodes.dropLast(1), null)?.id
        )
    }

    @Test
    fun `system instruction demands autonomy`() {
        val instruction = LiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(instruction.contains("NEVER tell the user to tap"))
        assertTrue(instruction.contains("submit=true"))
        assertTrue(instruction.contains("get_screen_elements"))
    }

    @Test
    fun `descendant label aggregates onto clickable ancestor`() {
        // YouTube comment: clickable container unlabelled, child
        // icon carries the Send description.
        val nodes = listOf(
            node(
                1, clickable = true, left = 800, right = 1000,
                top = 900, bottom = 980
            ),
            node(
                2, desc = "Send", parentId = 1, left = 840,
                right = 960, top = 920, bottom = 960
            )
        )
        val filtered = ScreenLogic.filterElements(nodes)
        val container = filtered.first { it.isClickable }
        assertEquals("Send", container.aggregatedLabel)
        assertEquals(
            container.id,
            ScreenLogic.matchTapTarget(filtered, "Send")?.id
        )
        val json = ScreenLogic.snapshotJson("com.youtube", nodes)
        assertTrue(json.contains("\"aggregatedLabel\":\"Send\""))
    }

    @Test
    fun `aggregation caps at 120 and skips editable and password`() {
        val longA = "A".repeat(100)
        val longB = "B".repeat(100)
        val nodes = listOf(
            node(
                1, clickable = true, left = 0, right = 1000,
                top = 0, bottom = 400
            ),
            node(
                2, text = longA, parentId = 1, left = 0,
                right = 500, top = 10, bottom = 60
            ),
            node(
                3, text = longB, parentId = 1, left = 0,
                right = 500, top = 70, bottom = 120
            ),
            node(
                4, text = "mera typed comment", editable = true,
                parentId = 1, left = 0, right = 500,
                top = 130, bottom = 180
            ),
            node(
                5, text = "secret123", password = true,
                editable = true, parentId = 1, left = 0,
                right = 500, top = 190, bottom = 240
            )
        )
        val aggregated = ScreenLogic.aggregateDescendantLabels(nodes)
        val label = aggregated.first { it.id == 1 }.aggregatedLabel
        assertTrue(label.length <= 120)
        assertFalse(label.contains("mera typed comment"))
        assertFalse(label.contains("secret123"))
    }

    @Test
    fun `aggregation nearest clickable only and needs containment`() {
        val nodes = listOf(
            node(
                1, clickable = true, left = 0, right = 1000,
                top = 0, bottom = 500
            ),
            node(
                2, clickable = true, parentId = 1, left = 100,
                right = 400, top = 100, bottom = 300
            ),
            node(
                3, desc = "Reply", parentId = 2, left = 150,
                right = 350, top = 150, bottom = 250
            ),
            // Centre outside its clickable parent: stale parentId
            // must not mislabel the container.
            node(
                4, desc = "Outside", parentId = 2, left = 800,
                right = 900, top = 800, bottom = 900
            )
        )
        val aggregated = ScreenLogic.aggregateDescendantLabels(nodes)
        assertEquals(
            "Reply",
            aggregated.first { it.id == 2 }.aggregatedLabel
        )
        assertEquals(
            "",
            aggregated.first { it.id == 1 }.aggregatedLabel
        )
    }

    @Test
    fun `tooltip and paneTitle match and serialize`() {
        val nodes = listOf(
            node(
                1, clickable = true, tooltip = "Send",
                pane = "Comments"
            )
        )
        val filtered = ScreenLogic.filterElements(nodes)
        assertEquals(
            1, ScreenLogic.matchTapTarget(filtered, "Send")?.id
        )
        val json = ScreenLogic.snapshotJson("com.youtube", nodes)
        assertTrue(json.contains("\"tooltipText\":\"Send\""))
        assertTrue(json.contains("\"paneTitle\":\"Comments\""))
    }

    @Test
    fun `parentId remaps to nearest kept ancestor`() {
        val nodes = listOf(
            node(
                1, text = "Comments", clickable = true,
                left = 0, right = 1000, top = 800, bottom = 1100
            ),
            // Decorative container: dropped by filtering.
            node(
                2, parentId = 1, left = 0, right = 1000,
                top = 850, bottom = 1000
            ),
            node(
                3, hint = "Add a comment...", editable = true,
                focused = true, parentId = 2, left = 0,
                right = 700, top = 900, bottom = 980
            ),
            node(
                4, desc = "Send", clickable = true, parentId = 2,
                left = 720, right = 800, top = 900, bottom = 980
            )
        )
        val filtered = ScreenLogic.filterElements(nodes)
        val edit = filtered.first { it.isEditable }
        val send = filtered.first {
            it.contentDescription == "Send"
        }
        assertTrue(edit.parentId != null)
        assertEquals(edit.parentId, send.parentId)
    }

    @Test
    fun `needsShowOnScreen only for clipped bounds`() {
        val inside = node(
            1, clickable = true, left = 0, right = 500,
            top = 0, bottom = 100
        )
        val clippedRight = node(
            2, clickable = true, left = 900, right = 1200,
            top = 0, bottom = 100
        )
        val clippedTop = node(
            3, clickable = true, left = 0, right = 500,
            top = -40, bottom = 60
        )
        val zeroSize = node(
            4, clickable = true, left = 10, right = 10,
            top = 10, bottom = 10
        )
        assertFalse(
            ScreenLogic.needsShowOnScreen(inside, 1080, 2400)
        )
        assertTrue(
            ScreenLogic.needsShowOnScreen(clippedRight, 1080, 2400)
        )
        assertTrue(
            ScreenLogic.needsShowOnScreen(clippedTop, 1080, 2400)
        )
        assertFalse(
            ScreenLogic.needsShowOnScreen(zeroSize, 1080, 2400)
        )
    }
}
