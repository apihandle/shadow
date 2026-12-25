package com.shadow.agent

import android.graphics.Rect
import com.shadow.agent.accessibility.ScreenSnapshot
import com.shadow.agent.accessibility.UiElement
import com.shadow.agent.llm.ActionParser
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.ScrollDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionParserTest {

    private val parser = ActionParser()

    private val snapshot = ScreenSnapshot(
        packageName = "com.example.app",
        elements = listOf(
            UiElement(
                id = 1,
                className = "Button",
                text = "Search",
                contentDesc = "",
                bounds = Rect(0, 0, 200, 80),
                centerX = 100,
                centerY = 40,
                isClickable = true,
                isEditable = false,
                isScrollable = false,
                isCheckable = false,
                isPassword = false
            ),
            UiElement(
                id = 2,
                className = "EditText",
                text = "",
                contentDesc = "Search box",
                bounds = Rect(0, 100, 800, 200),
                centerX = 400,
                centerY = 150,
                isClickable = true,
                isEditable = true,
                isScrollable = false,
                isCheckable = false,
                isPassword = false
            )
        ),
        compactPromptText = "[1] Button \"Search\"",
        screenHash = "hash"
    )

    private fun json(
        action: String,
        targetId: Int = 0,
        text: String = "",
        direction: String = "NONE"
    ): String =
        """{"thought":"step","action":"$action","target_id":$targetId,""" +
            """"text":"$text","direction":"$direction"}"""

    @Test
    fun `all ten action types parse`() {
        val cases = listOf(
            Triple("TAP", 1, AgentActionType.TAP),
            Triple("LONG_PRESS", 1, AgentActionType.LONG_PRESS),
            Triple("TYPE", 2, AgentActionType.TYPE),
            Triple("SWIPE", 0, AgentActionType.SWIPE),
            Triple("SCROLL", 0, AgentActionType.SCROLL),
            Triple("OPEN_APP", 0, AgentActionType.OPEN_APP),
            Triple("BACK", 0, AgentActionType.BACK),
            Triple("HOME", 0, AgentActionType.HOME),
            Triple("WAIT", 0, AgentActionType.WAIT),
            Triple("DONE", 0, AgentActionType.DONE)
        )
        for ((name, targetId, expected) in cases) {
            val text = when (expected) {
                AgentActionType.TYPE -> "hello"
                AgentActionType.OPEN_APP -> "YouTube"
                else -> ""
            }
            val direction = when (expected) {
                AgentActionType.SWIPE,
                AgentActionType.SCROLL -> "DOWN"
                else -> "NONE"
            }
            val result = parser.parse(
                json(name, targetId, text, direction),
                snapshot
            )
            assertTrue("$name should parse: $result", result.isSuccess)
            assertEquals(expected, result.getOrThrow().action)
        }
    }

    @Test
    fun `whitespace and wrapping text are recovered`() {
        val wrapped = "  \n" + json("TAP", targetId = 1) + "  \n"
        val result = parser.parse(wrapped, snapshot)
        assertTrue(result.isSuccess)
        assertEquals(1, result.getOrThrow().target_id)
    }

    @Test
    fun `invalid target id is rejected`() {
        val result = parser.parse(json("TAP", targetId = 99), snapshot)
        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull()?.message
                ?.contains("does not exist") == true
        )
    }

    @Test
    fun `open app without text is rejected`() {
        val result = parser.parse(json("OPEN_APP", text = ""), snapshot)
        assertTrue(result.isFailure)
    }

    @Test
    fun `scroll without direction is rejected`() {
        val result = parser.parse(
            json("SCROLL", direction = "NONE"),
            snapshot
        )
        assertTrue(result.isFailure)
    }

    @Test
    fun `type without text is rejected`() {
        val result = parser.parse(json("TYPE", targetId = 2), snapshot)
        assertTrue(result.isFailure)
    }

    @Test
    fun `garbage output is rejected`() {
        assertTrue(parser.parse("no json here", snapshot).isFailure)
        assertTrue(parser.parse("", snapshot).isFailure)
        assertTrue(
            parser.parse("""{"action":"FLY"}""", snapshot).isFailure
        )
    }

    @Test
    fun `parsed action converts to planned action`() {
        val result = parser.parse(
            json("SCROLL", direction = "UP"),
            snapshot
        )
        val planned = result.getOrThrow().toPlannedAction()
        assertEquals(AgentActionType.SCROLL, planned.type)
        assertEquals(ScrollDirection.UP, planned.direction)
        assertEquals("step", planned.thought)
    }
}
