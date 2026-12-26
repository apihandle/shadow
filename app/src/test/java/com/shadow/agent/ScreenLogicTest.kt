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
        top: Int = id * 100
    ) = RawNode(
        id = id, text = text, contentDescription = desc,
        hintText = hint, viewId = viewId, isClickable = clickable,
        isEditable = editable, isFocused = focused,
        isPassword = password, parentId = parentId,
        boundsLeft = 0, boundsTop = top,
        boundsRight = 200, boundsBottom = top + 80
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
}
