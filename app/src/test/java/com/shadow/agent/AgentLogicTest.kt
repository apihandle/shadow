package com.shadow.agent

import com.shadow.agent.accessibility.AgentLogic
import com.shadow.agent.accessibility.AppLauncherResolver
import com.shadow.agent.accessibility.IndexedElementCache
import com.shadow.agent.accessibility.LaunchableApp
import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.accessibility.ScreenLogic
import com.shadow.agent.accessibility.ScrollLogic
import com.shadow.agent.accessibility.StepBudget
import com.shadow.agent.accessibility.StuckLoopDetector
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.study.StudyPrompt
import com.shadow.agent.live.ToolCall
import com.shadow.agent.live.ToolDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.5.0 flagship control: indexes, vision guard, native tools. */
class AgentLogicTest {

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        hint: String = "",
        clickable: Boolean = false,
        editable: Boolean = false,
        focused: Boolean = false,
        password: Boolean = false,
        top: Int = id * 100
    ) = RawNode(
        id = id, text = text, contentDescription = desc,
        hintText = hint, isClickable = clickable,
        isEditable = editable, isFocused = focused,
        isPassword = password,
        boundsLeft = 10, boundsTop = top,
        boundsRight = 210, boundsBottom = top + 80
    )

    @Test
    fun `indexed map assigns sequential index and resolves bounds`() {
        val cache = IndexedElementCache()
        cache.update(
            "com.example",
            listOf(
                node(9, text = "Search", clickable = true, top = 100),
                node(7, text = "Home", clickable = true, top = 300)
            )
        )
        assertEquals(2, cache.size())
        val first = cache.resolve(1)
        assertEquals("Search", first?.label)
        assertEquals(110, first?.centerX)
        assertEquals(140, first?.centerY)
        assertNull(cache.resolve(3))
        assertNull(cache.resolve(null))
    }

    @Test
    fun `index preferred over query and parse handles brackets`() {
        val cache = IndexedElementCache()
        val nodes = listOf(
            node(1, text = "Search", clickable = true, top = 100),
            node(2, text = "Settings", clickable = true, top = 300)
        )
        cache.update("com.example", nodes)
        val byIndex = AgentLogic.resolveIndexedOrQuery(
            cache, nodes, index = 2, query = "Search"
        )
        assertEquals("Settings", byIndex?.label)
        val byQuery = AgentLogic.resolveIndexedOrQuery(
            cache, nodes, index = null, query = "Search"
        )
        assertEquals(1, byQuery?.index)
        assertEquals(3, AgentLogic.parseIndex("[3]"))
        assertEquals(3, AgentLogic.parseIndex("3.0"))
        assertNull(AgentLogic.parseIndex("0"))
        assertNull(AgentLogic.parseIndex("61"))
        assertNull(AgentLogic.parseIndex("abc"))
    }

    @Test
    fun `snapshot json carries index and caps at 60`() {
        val nodes = (1..80).map {
            node(it, text = "Item $it", clickable = true, top = it * 10)
        }
        assertEquals(60, ScreenLogic.filterElements(nodes).size)
        val json = ScreenLogic.snapshotJson("com.example", nodes)
        assertTrue(json.contains("\"index\":1"))
        assertTrue(json.contains("\"index\":60"))
    }

    @Test
    fun `normalized coordinates convert and clamp`() {
        assertEquals(0, AgentLogic.normToPx(0.0, 1080))
        assertEquals(540, AgentLogic.normToPx(500.0, 1080))
        assertEquals(1079, AgentLogic.normToPx(1000.0, 1080))
        assertEquals(1079, AgentLogic.normToPx(5000.0, 1080))
        assertEquals(0, AgentLogic.normToPx(-5.0, 1080))
        assertNull(AgentLogic.parseNorm("1001"))
        assertEquals(250.0, AgentLogic.parseNorm("250")!!, 0.0)
        val plan = AgentLogic.swipeGesturePlan(
            500.0, 800.0, 500.0, 200.0, 10_000L, 1080, 2400
        )
        assertEquals(540f, plan.startX, 0.01f)
        assertEquals(1920f, plan.startY, 0.01f)
        assertEquals(480f, plan.endY, 0.01f)
        assertEquals(3_000L, plan.durationMs)
    }

    @Test
    fun `screenshot blocked on payment apps and password focus`() {
        assertTrue(
            AgentLogic.screenshotBlocked(
                "net.one97.paytm", emptyList()
            )
        )
        assertTrue(
            AgentLogic.screenshotBlocked(
                "com.google.android.apps.nbu.paisa.user", emptyList()
            )
        )
        assertTrue(
            AgentLogic.screenshotBlocked(
                "com.example",
                listOf(
                    node(
                        1, editable = true, focused = true,
                        password = true
                    )
                )
            )
        )
        assertTrue(
            AgentLogic.screenshotBlocked(
                "com.example",
                listOf(
                    node(
                        1, hint = "Enter OTP",
                        editable = true, focused = true
                    )
                )
            )
        )
        assertFalse(
            AgentLogic.screenshotBlocked(
                "com.google.android.youtube",
                listOf(node(1, text = "Search", clickable = true))
            )
        )
        assertEquals(
            "Blocked by SafetyGate for privacy",
            AgentLogic.SCREENSHOT_BLOCKED_MESSAGE
        )
    }

    @Test
    fun `step budget caps at 12 and resets after gap`() {
        val budget = StepBudget()
        repeat(12) { step ->
            assertTrue(budget.tryStep(1_000L + step))
        }
        assertFalse(budget.tryStep(2_000L))
        // Fresh request window after a long idle gap.
        assertTrue(budget.tryStep(100_000L))
        assertEquals(1, budget.stepsUsed())
        budget.reset()
        assertEquals(0, budget.stepsUsed())
    }

    @Test
    fun `stuck detector fires on two identical hashes`() {
        val detector = StuckLoopDetector()
        assertFalse(detector.record("hash-a"))
        assertTrue(detector.record("hash-a"))
        assertFalse(detector.record("hash-b"))
        assertTrue(detector.record("hash-b"))
        detector.reset()
        assertFalse(detector.record("hash-b"))
    }

    @Test
    fun `fuzzy aliases and candidate ties`() {
        val apps = listOf(
            LaunchableApp("YouTube", "com.google.android.youtube", ".M"),
            LaunchableApp("WhatsApp", "com.whatsapp", ".M"),
            LaunchableApp("Instagram", "com.instagram.android", ".M"),
            LaunchableApp("Photos", "com.google.android.apps.photos", ".M"),
            LaunchableApp("Gallery", "com.example.gallery", ".M"),
            LaunchableApp("Calculator", "com.android.calculator", ".M"),
            LaunchableApp("Maps", "com.google.android.apps.maps", ".M"),
            LaunchableApp("Gmail", "com.google.android.gm", ".M")
        )
        fun match(q: String) =
            AppLauncherResolver.matchApp(q, apps)?.label
        assertEquals("YouTube", match("yt"))
        assertEquals("WhatsApp", match("wa"))
        assertEquals("Instagram", match("insta"))
        assertEquals("Calculator", match("calc"))
        assertEquals("Maps", match("maps"))
        assertEquals("Gmail", match("mail"))
        // "gallery" alias targets Photos, exact Gallery also exists:
        // both score 0, so candidates are returned, not a guess.
        val tied = AppLauncherResolver.rankedCandidates(
            "gallery", apps
        ).map { it.label }
        assertEquals(listOf("Gallery", "Photos"), tied)
        assertEquals(
            listOf("YouTube"),
            AppLauncherResolver.rankedCandidates("yt", apps)
                .map { it.label }
        )
        assertTrue(
            AppLauncherResolver.rankedCandidates("zzzzqq", apps)
                .isEmpty()
        )
    }

    @Test
    fun `native tool validation`() {
        assertEquals(
            "flashlight_on",
            AgentLogic.parseSystemAction("Flashlight On")
        )
        assertEquals(
            "lock_screen",
            AgentLogic.parseSystemAction("lock-screen")
        )
        assertNull(AgentLogic.parseSystemAction("reboot"))
        assertEquals(
            "https://example.com/x",
            AgentLogic.validHttpUrl("https://example.com/x")
        )
        assertNull(AgentLogic.validHttpUrl("file:///etc/passwd"))
        assertNull(AgentLogic.validHttpUrl("https://nodot"))
        assertEquals(7 to 30, AgentLogic.validAlarm("7", "30"))
        assertNull(AgentLogic.validAlarm("24", "00"))
        assertEquals(300, AgentLogic.validTimerSeconds("300"))
        assertNull(AgentLogic.validTimerSeconds("0"))
    }

    @Test
    fun `new tools planned and accessibility optional set`() {
        val names = listOf(
            "see_screen", "tap_coordinates", "long_press",
            "swipe_gesture", "system_action", "set_alarm",
            "set_timer", "open_url"
        )
        names.forEach { name ->
            assertTrue(
                name,
                LiveProtocol.plannedActionFor(
                    ToolCall("1", name, emptyMap())
                ) != null
            )
        }
        // Native tools run even with accessibility off.
        listOf("system_action", "set_alarm", "set_timer", "open_url")
            .forEach { name ->
                assertEquals(
                    ToolDecision.EXECUTE,
                    LiveProtocol.decideTool(
                        ToolCall("1", name, emptyMap()), null, false
                    ).decision
                )
            }
        // Vision/gesture tools still need accessibility.
        assertEquals(
            ToolDecision.ACCESSIBILITY_OFF,
            LiveProtocol.decideTool(
                ToolCall("1", "see_screen", emptyMap()), null, false
            ).decision
        )
    }

    @Test
    fun `image frame json is realtimeInput video jpeg`() {
        val json = LiveProtocol.buildImageJson(byteArrayOf(1, 2, 3))
        assertTrue(json.contains("\"realtimeInput\""))
        assertTrue(json.contains("\"video\""))
        assertTrue(json.contains("image/jpeg"))
    }

    @Test
    fun `scroll budget separate from 12 step action budget`() {
        assertEquals(30, AgentLogic.MAX_SCROLL_STEPS_PER_REQUEST)
        assertEquals(12, AgentLogic.MAX_STEPS_PER_REQUEST)
        assertTrue(AgentLogic.isScrollTool("scroll"))
        assertTrue(AgentLogic.isScrollTool("scroll_and_find"))
        assertFalse(AgentLogic.isScrollTool("tap_element"))
        assertEquals(30, AgentLogic.stepCapFor("scroll"))
        assertEquals(12, AgentLogic.stepCapFor("type_text"))
        val budget = StepBudget()
        // Batched scrolls charge cost=times to the scroll budget.
        repeat(3) { i ->
            assertTrue(
                budget.tryStepFor(
                    "scroll", 1_000L + i, cost = 10
                )
            )
        }
        assertEquals(30, budget.scrollStepsUsed())
        assertEquals(0, budget.remaining(isScroll = true))
        assertFalse(budget.tryStepFor("scroll", 2_000L))
        // Action budget untouched by scrolling.
        assertEquals(0, budget.stepsUsed())
        repeat(12) { i ->
            assertTrue(budget.tryStep(3_000L + i))
        }
        assertFalse(budget.tryStep(4_000L))
        // Idle gap resets both budgets; stuck guard untouched.
        assertTrue(budget.tryStepFor("scroll", 100_000L, cost = 5))
        assertEquals(5, budget.scrollStepsUsed())
        assertEquals(0, budget.stepsUsed())
        budget.reset()
        assertEquals(30, budget.remaining(isScroll = true))
        assertEquals(12, budget.remaining(isScroll = false))
    }

    @Test
    fun `scroll batch times clamp and early stop logic`() {
        assertEquals(1, ScrollLogic.clampScrollTimes(null as String?))
        assertEquals(3, ScrollLogic.clampScrollTimes("3"))
        assertEquals(3, ScrollLogic.clampScrollTimes("3.0"))
        assertEquals(30, ScrollLogic.clampScrollTimes("99"))
        assertEquals(1, ScrollLogic.clampScrollTimes("0"))
        assertEquals(5, ScrollLogic.clampScrollTimes(5))
        assertEquals(
            "CONTINUE", ScrollLogic.scrollBatchStep(0, 3, false)
        )
        assertEquals(
            "CONTINUE", ScrollLogic.scrollBatchStep(1, 3, true)
        )
        // Hash unchanged mid-batch = end of page, stop early.
        assertEquals(
            "STOP_END", ScrollLogic.scrollBatchStep(2, 3, false)
        )
        assertEquals(
            "STOP_DONE", ScrollLogic.scrollBatchStep(3, 3, true)
        )
        assertEquals(
            "STOP_FAILED",
            ScrollLogic.scrollBatchStep(
                1, 3, lastContentChanged = true,
                lastPerformed = false
            )
        )
    }

    @Test
    fun `study tutor screen prompt see_screen and weak logging`() {
        val profile = StudyProfile(
            classOrLevel = "Class 10",
            subjects = listOf("Maths"),
            currentTopic = "Trigonometry",
            weakAreas = listOf("Algebra"),
            language = "Hindi"
        )
        val prompt = StudyPrompt.tutorScreenPrompt(
            profile, weakTopicHint = "Trigonometry"
        )
        assertTrue(prompt.contains("ye sawal samjhao"))
        assertTrue(prompt.contains("see_screen()"))
        assertTrue(prompt.contains("step by step"))
        assertTrue(prompt.contains("save_study_profile"))
        assertTrue(prompt.contains("weak"))
        // Existing weak areas must be preserved on save.
        assertTrue(prompt.contains("Algebra"))
        assertTrue(prompt.contains("Trigonometry"))
        assertTrue(prompt.contains("Hindi"))
        // Wired into Study Mode; scroll budget in autonomy rules.
        val study = StudyPrompt.systemInstruction(
            profile, studyMode = true
        )
        assertTrue(study.contains("SCREEN-QUESTION TUTOR"))
        val normal = StudyPrompt.systemInstruction(
            profile, studyMode = false
        )
        assertTrue(normal.contains("scroll budget"))
        assertTrue(normal.contains("times=N"))
    }
}
