package com.shadow.agent

import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.accessibility.UiSnapshotText
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import com.shadow.agent.live.ToolDecision
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Speed slice: model/thinking, pruner+delta, compound tools. */
class SpeedLogicTest {

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        className: String = "android.widget.TextView",
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        checkable: Boolean = false,
        focused: Boolean = false,
        parentId: Int? = null,
        aggregated: String = "",
        top: Int = id * 100,
        left: Int = 40,
        right: Int = 1000,
        bottom: Int = id * 100 + 80
    ) = RawNode(
        id = id, text = text, contentDescription = desc,
        viewId = viewId, className = className,
        isClickable = clickable, isEditable = editable,
        isScrollable = scrollable, isCheckable = checkable,
        isFocused = focused, parentId = parentId,
        aggregatedLabel = aggregated,
        boundsLeft = left, boundsTop = top,
        boundsRight = right, boundsBottom = bottom
    )

    @Test
    fun `default model is gemini-live-1 free tier stays option`() {
        assertEquals("gemini-live-1", LiveProtocol.DEFAULT_MODEL)
        assertEquals(
            "gemini-live-1", LiveProtocol.PAID_TIER_MODEL
        )
        assertEquals("gemini-4-live", LiveProtocol.FREE_TIER_MODEL)
        assertEquals(
            listOf("gemini-live-1", "gemini-4-live"),
            LiveProtocol.MODEL_OPTIONS
        )
        assertTrue(
            LiveProtocol.DEFAULT_MODEL_LABEL.contains("Default")
        )
        assertTrue(
            LiveProtocol.FREE_TIER_MODEL_LABEL.contains("Free")
        )
    }

    @Test
    fun `thinking minimal normal medium study no budget`() {
        fun thinking(study: Boolean): String {
            val setup = Json.parseToJsonElement(
                LiveProtocol.buildSetupJson(
                    LiveProtocol.DEFAULT_MODEL, "Kore",
                    studyMode = study
                )
            ).jsonObject["setup"]!!.jsonObject
            val generation = setup["generationConfig"]!!.jsonObject
            val thinking = generation["thinkingConfig"]!!.jsonObject
            assertFalse(thinking.containsKey("thinkingBudget"))
            return thinking["thinkingLevel"]!!.jsonPrimitive.content
        }
        assertEquals("MINIMAL", thinking(false))
        assertEquals("MEDIUM", thinking(true))
        assertEquals(
            "MINIMAL", LiveProtocol.thinkingLevelFor(false)
        )
        assertEquals(
            "MEDIUM", LiveProtocol.thinkingLevelFor(true)
        )
    }

    @Test
    fun `pruner drops decorative wrappers keeps actionable`() {
        val nodes = listOf(
            // Empty wrapper + viewId-only wrapper: dropped.
            node(1, className = "android.widget.FrameLayout"),
            node(
                2, viewId = "com.app:id/container",
                className = "android.widget.LinearLayout"
            ),
            // Decorative image, zero-area: dropped.
            node(
                3, className = "android.widget.ImageView",
                top = 300, bottom = 300
            ),
            // Clickable parent carrying the child label.
            node(
                4, clickable = true, aggregated = "Search",
                className = "android.widget.Button",
                top = 400, bottom = 700
            ),
            // Duplicate child label under that parent: dropped.
            node(5, text = "Search", parentId = 4),
            // Informative text, input, icon button (viewId only
            // but clickable): kept.
            node(6, text = "Results for anime"),
            node(
                7, desc = "Search box", editable = true,
                focused = true,
                className = "android.widget.EditText"
            ),
            node(
                8, viewId = "com.app:id/send_button",
                clickable = true,
                className = "android.widget.ImageButton"
            )
        )
        val pruned = UiSnapshotText.prune(nodes)
        assertEquals(
            listOf(1, 2, 3, 4), pruned.map { it.id }
        )
        assertEquals(
            listOf(
                "Search", "Results for anime", "Search box", ""
            ),
            pruned.map { UiSnapshotText.labelOf(it) }
        )
        // Idempotent under the existing filter (fresh-match path).
        val refiltered =
            com.shadow.agent.accessibility.ScreenLogic
                .filterElements(pruned)
        assertEquals(
            pruned.map { it.id }, refiltered.map { it.id }
        )
    }

    @Test
    fun `pruner caps nodes by priority reading order`() {
        val nodes = (1..80).map { i ->
            node(
                i, text = "Item $i",
                clickable = i > 70,
                editable = i == 80
            )
        }
        val pruned = UiSnapshotText.prune(nodes)
        assertEquals(UiSnapshotText.MAX_NODES, pruned.size)
        assertEquals(
            (1..UiSnapshotText.MAX_NODES).toList(),
            pruned.map { it.id }
        )
        // Editable + clickable survive the cap.
        assertTrue(pruned.any { it.isEditable })
        assertEquals(10, pruned.count { it.isClickable })
        val tops = pruned.map { it.boundsTop }
        assertEquals(tops.sorted(), tops)
    }

    @Test
    fun `compact line role label flags bounds payload cap`() {
        val input = node(
            3, desc = "Search", editable = true, focused = true,
            className = "android.widget.EditText",
            top = 200, bottom = 300
        )
        assertEquals(
            "[3] input \"Search\" focused @40,200-1000,300",
            UiSnapshotText.line(input)
        )
        val many = (1..60).map { i ->
            node(i, text = "Label $i " + "x".repeat(80))
        }
        val full = UiSnapshotText.renderFull(
            "com.example", UiSnapshotText.prune(many)
        )
        assertTrue(
            full.length <=
                UiSnapshotText.MAX_PAYLOAD_CHARS + 64
        )
        assertTrue(full.contains("omitted (payload cap)"))
        assertTrue(full.startsWith("pkg=com.example"))
    }

    @Test
    fun `delta only changed added removed same package`() {
        fun screen(banner: String) = UiSnapshotText.prune(
            listOf(
                node(1, text = "Home", clickable = true),
                node(2, text = banner),
                node(3, text = "Search", clickable = true),
                node(4, text = "Shorts", clickable = true),
                node(5, text = "Subscriptions", clickable = true),
                node(6, text = "Library", clickable = true),
                node(7, text = "Trending videos today"),
                node(8, text = "Settings", clickable = true)
            )
        )
        val previous = screen("Old banner")
        val current = screen("New banner")
        val delta = UiSnapshotText.renderDelta(
            "com.example", previous, "com.example", current
        )
        assertNotNull(delta)
        assertTrue(delta!!.startsWith("delta=true"))
        assertTrue(delta.contains("unchanged=7"))
        assertTrue(delta.contains("- [2] \"Old banner\""))
        assertTrue(delta.contains("+ [2] text \"New banner\""))
        assertFalse(delta.contains("\"Home\""))
        // No-change delta is tiny and explicit.
        val same = UiSnapshotText.renderDelta(
            "com.example", current, "com.example", current
        )
        assertNotNull(same)
        assertTrue(same!!.contains("no changes"))
    }

    @Test
    fun `delta falls back full on package or index shift`() {
        val previous = UiSnapshotText.prune(
            listOf(
                node(1, text = "Home", clickable = true),
                node(2, text = "Search", clickable = true)
            )
        )
        // Package changed: full fallback.
        assertNull(
            UiSnapshotText.renderDelta(
                "com.example", previous, "com.other", previous
            )
        )
        // Insertion shifts unchanged indexes: full fallback.
        val shifted = UiSnapshotText.prune(
            listOf(
                node(1, text = "Inserted", top = 10, bottom = 90),
                node(2, text = "Home", clickable = true),
                node(3, text = "Search", clickable = true)
            )
        )
        assertNull(
            UiSnapshotText.renderDelta(
                "com.example", previous, "com.example", shifted
            )
        )
        // No previous snapshot: full fallback.
        assertNull(
            UiSnapshotText.renderDelta(
                "", emptyList(), "com.example", previous
            )
        )
    }

    @Test
    fun `46 tools compound mapped with safety tiers`() {
        val names = LiveProtocol.toolDeclarations().map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(46, names.size)
        assertEquals(names.size, names.toSet().size)
        assertTrue("type_and_submit" in names)
        assertTrue("open_app_and_wait" in names)
        // Every declared tool has a planned action.
        for (name in names) {
            assertNotNull(
                name,
                LiveProtocol.plannedActionFor(
                    ToolCall("1", name, emptyMap())
                )
            )
        }

        val gate = SafetyGate()
        // type_and_submit: same TYPE tier as type_text.
        val typeCall = ToolCall(
            "1", "type_and_submit",
            mapOf("index" to "3", "text" to "anime")
        )
        val typePlanned = LiveProtocol.plannedActionFor(typeCall)!!
        assertEquals(AgentActionType.TYPE, typePlanned.type)
        assertEquals(
            RiskLevel.SAFE,
            gate.evaluate(
                typePlanned, null, "com.example"
            ).level
        )
        val otpCall = ToolCall(
            "2", "type_and_submit",
            mapOf("index" to "3", "text" to "otp 123456")
        )
        assertEquals(
            RiskLevel.BLOCKED,
            gate.evaluate(
                LiveProtocol.plannedActionFor(otpCall)!!,
                null, "com.example", screenText = "enter otp"
            ).level
        )
        // Needs accessibility (unlike the launcher compound).
        assertEquals(
            ToolDecision.ACCESSIBILITY_OFF,
            LiveProtocol.decideTool(typeCall, null, false).decision
        )

        // open_app_and_wait: same OPEN_APP tier as open_app,
        // payment apps still confirm, launcher needs no service.
        val openCall = ToolCall(
            "3", "open_app_and_wait",
            mapOf("appName" to "YouTube")
        )
        val openPlanned = LiveProtocol.plannedActionFor(openCall)!!
        assertEquals(AgentActionType.OPEN_APP, openPlanned.type)
        assertEquals("YouTube", openPlanned.text)
        assertEquals(
            ToolDecision.EXECUTE,
            LiveProtocol.decideTool(openCall, null, false).decision
        )
        val payCall = ToolCall(
            "4", "open_app_and_wait",
            mapOf("appName" to "PhonePe")
        )
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            gate.evaluate(
                LiveProtocol.plannedActionFor(payCall)!!,
                null, "com.example"
            ).level
        )
        // app_name alias + pressEnter defaults.
        assertEquals(
            "Maps",
            LiveProtocol.appNameArg(
                ToolCall(
                    "5", "open_app_and_wait",
                    mapOf("app_name" to "Maps")
                )
            )
        )
        assertTrue(LiveProtocol.pressEnterArg(typeCall))
        assertFalse(
            LiveProtocol.pressEnterArg(
                ToolCall(
                    "6", "type_and_submit",
                    mapOf(
                        "index" to "3", "text" to "x",
                        "pressEnter" to "false"
                    )
                )
            )
        )
    }
}
