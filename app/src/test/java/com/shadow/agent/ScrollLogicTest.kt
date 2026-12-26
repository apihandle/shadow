package com.shadow.agent

import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.accessibility.ScrollAmount
import com.shadow.agent.accessibility.ScrollLogic
import com.shadow.agent.accessibility.SettleTracker
import com.shadow.agent.update.UpdateLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollLogicTest {

    private fun node(
        id: Int, text: String = "", scrollable: Boolean = false,
        w: Int = 200, h: Int = 80, top: Int = id * 100
    ) = RawNode(
        id = id, text = text, isScrollable = scrollable,
        boundsLeft = 0, boundsTop = top,
        boundsRight = w, boundsBottom = top + h
    )

    @Test
    fun `swipe plan down drags 75 to 25 percent medium`() {
        val plan = ScrollLogic.swipePlan(
            "down", ScrollAmount.MEDIUM, 1000, 2000
        )
        assertEquals(500f, plan.startX, 0.01f)
        assertEquals(1500f, plan.startY, 0.01f)
        assertEquals(500f, plan.endY, 0.01f)
        assertEquals(350L, plan.durationMs)
        val up = ScrollLogic.swipePlan("up", ScrollAmount.MEDIUM, 1000, 2000)
        assertTrue(up.startY < up.endY)
        val small = ScrollLogic.swipePlan(
            "down", ScrollAmount.SMALL, 1000, 2000
        )
        assertTrue(small.startY - small.endY < plan.startY - plan.endY)
        assertEquals(
            ScrollAmount.LARGE, ScrollLogic.parseAmount("large")
        )
        assertEquals(
            ScrollAmount.MEDIUM, ScrollLogic.parseAmount(null)
        )
    }

    @Test
    fun `largest scrollable container wins, none means gesture`() {
        val nodes = listOf(
            node(1, scrollable = true, w = 200, h = 200),
            node(2, scrollable = true, w = 1000, h = 1800),
            node(3, text = "hello")
        )
        assertEquals(2, ScrollLogic.largestScrollable(nodes)?.id)
        assertEquals(
            null,
            ScrollLogic.largestScrollable(listOf(node(3, text = "x")))
        )
    }

    @Test
    fun `content change detection via hash`() {
        val a = ScrollLogic.contentHash(
            "com.app", listOf(node(1, text = "Anime"))
        )
        val b = ScrollLogic.contentHash(
            "com.app", listOf(node(1, text = "Naruto"))
        )
        assertFalse(ScrollLogic.contentChanged(a, a))
        assertTrue(ScrollLogic.contentChanged(a, b))
    }

    @Test
    fun `scroll and find match and early stop`() {
        assertEquals(
            "FOUND", ScrollLogic.findStep(true, 0, 6, true)
        )
        assertEquals(
            "SCROLL_AGAIN", ScrollLogic.findStep(false, 0, 6, true)
        )
        assertEquals(
            "SCROLL_AGAIN", ScrollLogic.findStep(false, 2, 6, true)
        )
        // content unchanged after a scroll = end of page
        assertEquals(
            "STOP_END", ScrollLogic.findStep(false, 2, 6, false)
        )
        assertEquals(
            "STOP_MAX", ScrollLogic.findStep(false, 6, 6, true)
        )
        assertEquals(6, ScrollLogic.clampMaxScrolls(null))
        assertEquals(20, ScrollLogic.clampMaxScrolls("99"))
        assertTrue(ScrollLogic.boolArg("true"))
        assertFalse(ScrollLogic.boolArg(null))
    }

    @Test
    fun `settle tracker stabilizes and times out`() {
        val tracker = SettleTracker(maxWaitMs = 2_800)
        assertEquals("WAITING", tracker.poll("a", 0))
        assertEquals("WAITING", tracker.poll("b", 175))
        assertEquals("SETTLED", tracker.poll("b", 350))

        val slow = SettleTracker(maxWaitMs = 2_800)
        assertEquals("WAITING", slow.poll("a", 0))
        assertEquals("WAITING", slow.poll("b", 1_000))
        assertEquals("WAITING", slow.poll("c", 2_000))
        assertEquals("TIMEOUT", slow.poll("d", 2_900))
    }

    @Test
    fun `release notes markdown cleanup`() {
        val cleaned = UpdateLogic.cleanReleaseNotes(
            "## Shadow v1.3.2\n\n### Fixes\n" +
                "- **Scroll** reliable\n- `web_search` added\n" +
                "1. [Notes](https://example.com)\n"
        )
        assertFalse(cleaned.contains("#"))
        assertFalse(cleaned.contains("**"))
        assertFalse(cleaned.contains("`"))
        assertTrue(cleaned.contains("Shadow v1.3.2"))
        assertTrue(cleaned.contains("• Scroll reliable"))
        assertTrue(cleaned.contains("• web_search added"))
        assertTrue(cleaned.contains("• Notes"))
    }
}
