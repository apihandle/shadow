package com.shadow.agent

import android.view.HapticFeedbackConstants
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import com.shadow.agent.core.HapticLogic
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import com.shadow.agent.offline.LocalCommandRouter
import com.shadow.agent.study.NovaPomodoroController
import com.shadow.agent.study.PomodoroLogic
import com.shadow.agent.study.PomodoroNotifier
import com.shadow.agent.ui.theme.AdaptiveLogic
import com.shadow.agent.ui.theme.ShadowDangerRed
import com.shadow.agent.ui.theme.ShadowWarnAmber
import com.shadow.agent.ui.theme.dynamicPalette
import com.shadow.agent.ui.theme.paletteFor
import com.shadow.agent.ui.theme.withFixedSafetyColors
import com.shadow.agent.ui.theme.AppearanceMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.12: Material You/adaptive branching, zero-WakeLock
 * Pomodoro math/state/notification discipline, permission-free
 * semantic haptic mapping, pomodoro local commands, 46 tools.
 */
class V1512LogicTest {

    // ---- Adaptive layout -------------------------------------

    @Test
    fun `width classes follow material breakpoints`() {
        assertEquals(
            AdaptiveLogic.WidthClass.COMPACT,
            AdaptiveLogic.widthClass(599)
        )
        assertEquals(
            AdaptiveLogic.WidthClass.MEDIUM,
            AdaptiveLogic.widthClass(600)
        )
        assertEquals(
            AdaptiveLogic.WidthClass.MEDIUM,
            AdaptiveLogic.widthClass(839)
        )
        assertEquals(
            AdaptiveLogic.WidthClass.EXPANDED,
            AdaptiveLogic.widthClass(840)
        )
        assertFalse(AdaptiveLogic.useNavigationRail(400))
        assertTrue(AdaptiveLogic.useNavigationRail(600))
        assertTrue(AdaptiveLogic.useNavigationRail(1280))
        assertFalse(AdaptiveLogic.useTwoPane(800))
        assertTrue(AdaptiveLogic.useTwoPane(840))
    }

    @Test
    fun `compact height is split screen`() {
        assertTrue(AdaptiveLogic.isCompactSplitScreen(360))
        assertTrue(AdaptiveLogic.isCompactSplitScreen(479))
        assertFalse(AdaptiveLogic.isCompactSplitScreen(480))
        assertFalse(AdaptiveLogic.isCompactSplitScreen(800))
    }

    // ---- Material You -----------------------------------------

    @Test
    fun `dynamic color opt in and api 31 only`() {
        // Default OFF preserves the brand palette.
        assertFalse(
            AdaptiveLogic.dynamicColorAllowed(35, optIn = false)
        )
        // API 26-30 always falls back, even when opted in.
        assertFalse(
            AdaptiveLogic.dynamicColorAllowed(26, optIn = true)
        )
        assertFalse(
            AdaptiveLogic.dynamicColorAllowed(30, optIn = true)
        )
        assertTrue(
            AdaptiveLogic.dynamicColorAllowed(31, optIn = true)
        )
        assertTrue(
            AdaptiveLogic.dynamicColorAllowed(35, optIn = true)
        )
        assertFalse(AdaptiveLogic.dynamicColorToggleVisible(30))
        assertTrue(AdaptiveLogic.dynamicColorToggleVisible(31))
    }

    @Test
    fun `safety colors stay fixed under dynamic color`() {
        val wallpaper = lightColorScheme(
            primary = Color(0xFF336699),
            error = Color(0xFF00FF00),
            onError = Color(0xFF000000)
        )
        val fixed = withFixedSafetyColors(wallpaper)
        assertEquals(ShadowDangerRed, fixed.error)
        assertEquals(Color.White, fixed.onError)
        // Surfaces still follow the wallpaper scheme.
        assertEquals(Color(0xFF336699), fixed.primary)

        val palette = dynamicPalette(fixed, isDark = false)
        assertEquals(ShadowDangerRed, palette.safetyError)
        assertEquals(ShadowWarnAmber, palette.safetyWarn)
        assertEquals(fixed.primary, palette.accent)

        // Fixed brand palettes carry the same safety colors.
        assertEquals(
            ShadowDangerRed,
            paletteFor(AppearanceMode.LIGHT).safetyError
        )
        assertEquals(
            ShadowWarnAmber,
            paletteFor(AppearanceMode.DARK).safetyWarn
        )
    }

    // ---- Pomodoro logic ---------------------------------------

    @Test
    fun `pomodoro presets and clamps`() {
        assertEquals(
            listOf(25 to 5, 50 to 10),
            PomodoroLogic.PRESETS.map {
                it.focusMinutes to it.breakMinutes
            }
        )
        assertEquals(1, PomodoroLogic.clampFocus(0))
        assertEquals(180, PomodoroLogic.clampFocus(999))
        assertEquals(1, PomodoroLogic.clampBreak(0))
        assertEquals(60, PomodoroLogic.clampBreak(999))
        assertEquals(
            25 * 60_000L,
            PomodoroLogic.phaseDurationMs(
                PomodoroLogic.Phase.FOCUS, 25, 5
            )
        )
        assertEquals(
            10 * 60_000L,
            PomodoroLogic.phaseDurationMs(
                PomodoroLogic.Phase.BREAK, 50, 10
            )
        )
    }

    @Test
    fun `pomodoro monotonic remaining and phase flow`() {
        // Anchored to elapsedRealtime: remaining is pure
        // end-minus-now, clamped at zero, wall clock irrelevant.
        assertEquals(
            60_000L,
            PomodoroLogic.remainingMs(1_060_000L, 1_000_000L)
        )
        assertEquals(
            0L, PomodoroLogic.remainingMs(1_000L, 2_000L)
        )
        assertEquals(
            PomodoroLogic.Phase.BREAK,
            PomodoroLogic.nextPhase(PomodoroLogic.Phase.FOCUS)
        )
        assertEquals(
            PomodoroLogic.Phase.DONE,
            PomodoroLogic.nextPhase(PomodoroLogic.Phase.BREAK)
        )
        assertEquals(
            1, PomodoroLogic.NOTIFICATION_POSTS_PER_PHASE
        )
        assertEquals(
            1_500_000L,
            PomodoroLogic.chronometerWhenWallMs(
                1_000_000L, 500_000L
            )
        )
    }

    @Test
    fun `pomodoro countdown format`() {
        assertEquals("25:00", PomodoroLogic.formatRemaining(
            25 * 60_000L
        ))
        assertEquals("24:59", PomodoroLogic.formatRemaining(
            24 * 60_000L + 59_000L
        ))
        assertEquals("0:01", PomodoroLogic.formatRemaining(1L))
        assertEquals("0:00", PomodoroLogic.formatRemaining(0L))
        assertEquals("1:05:00", PomodoroLogic.formatRemaining(
            65 * 60_000L
        ))
    }

    private class FakeNotifier : PomodoroNotifier {
        val posts = mutableListOf<Pair<PomodoroLogic.Phase, Long>>()
        var cancels = 0
        override fun post(
            phase: PomodoroLogic.Phase,
            remainingMs: Long
        ) {
            posts += phase to remainingMs
        }
        override fun cancel() {
            cancels++
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `controller one post per phase and full cycle`() =
        runTest {
            var now = 1_000_000L
            val notifier = FakeNotifier()
            val events =
                mutableListOf<NovaPomodoroController.Event>()
            val controller = NovaPomodoroController(
                scope = TestScope(testScheduler),
                notifier = notifier,
                clock = { now },
                onEvent = { events += it }
            )
            controller.start(25, 5)
            assertEquals(
                PomodoroLogic.Phase.FOCUS,
                controller.state.value.phase
            )
            // Exactly one chronometer post for the focus phase.
            assertEquals(1, notifier.posts.size)
            assertEquals(
                PomodoroLogic.Phase.FOCUS to 25 * 60_000L,
                notifier.posts[0]
            )
            now += 60_000L
            assertEquals(24 * 60_000L, controller.remainingMs())

            // Focus completes -> break, one more post.
            advanceTimeBy(25 * 60_000L)
            runCurrent()
            assertEquals(
                PomodoroLogic.Phase.BREAK,
                controller.state.value.phase
            )
            assertEquals(2, notifier.posts.size)
            assertEquals(
                PomodoroLogic.Phase.BREAK to 5 * 60_000L,
                notifier.posts[1]
            )

            // Break completes -> done, notification cancelled.
            advanceTimeBy(5 * 60_000L)
            runCurrent()
            assertEquals(
                PomodoroLogic.Phase.DONE,
                controller.state.value.phase
            )
            assertEquals(2, notifier.posts.size)
            assertTrue(notifier.cancels >= 1)
            assertEquals(
                listOf(
                    NovaPomodoroController.Event.FOCUS_STARTED,
                    NovaPomodoroController.Event.FOCUS_COMPLETED,
                    NovaPomodoroController.Event.BREAK_STARTED,
                    NovaPomodoroController.Event.BREAK_COMPLETED
                ),
                events
            )
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `controller pause resume stop restores via event`() =
        runTest {
            var now = 0L
            val notifier = FakeNotifier()
            val events =
                mutableListOf<NovaPomodoroController.Event>()
            val controller = NovaPomodoroController(
                scope = TestScope(testScheduler),
                notifier = notifier,
                clock = { now },
                onEvent = { events += it }
            )
            controller.start(50, 10)
            now += 10 * 60_000L
            controller.pause()
            assertEquals(
                PomodoroLogic.Phase.PAUSED_FOCUS,
                controller.state.value.phase
            )
            assertEquals(40 * 60_000L, controller.remainingMs())
            // Paused: time passing changes nothing.
            now += 5 * 60_000L
            advanceTimeBy(5 * 60_000L)
            runCurrent()
            assertEquals(40 * 60_000L, controller.remainingMs())

            controller.resume()
            assertEquals(
                PomodoroLogic.Phase.FOCUS,
                controller.state.value.phase
            )
            assertEquals(40 * 60_000L, controller.remainingMs())

            controller.stop()
            assertEquals(
                PomodoroLogic.Phase.IDLE,
                controller.state.value.phase
            )
            assertEquals(
                NovaPomodoroController.Event.STOPPED,
                events.last()
            )
            // Stop when idle: no duplicate restore event.
            val eventCount = events.size
            controller.stop()
            assertEquals(eventCount, events.size)
        }

    // ---- Haptics ----------------------------------------------

    @Test
    fun `haptic constant mapping per api level`() {
        // API 34+: full semantic set.
        assertEquals(
            HapticFeedbackConstants.CONFIRM,
            HapticLogic.constantFor(HapticLogic.Cue.CONFIRM, 34)
        )
        assertEquals(
            HapticFeedbackConstants.REJECT,
            HapticLogic.constantFor(HapticLogic.Cue.REJECT, 34)
        )
        assertEquals(
            HapticFeedbackConstants.TOGGLE_ON,
            HapticLogic.constantFor(HapticLogic.Cue.TOGGLE_ON, 34)
        )
        assertEquals(
            HapticFeedbackConstants.TOGGLE_OFF,
            HapticLogic.constantFor(
                HapticLogic.Cue.TOGGLE_OFF, 35
            )
        )
        // API 30-33: confirm/reject semantic, toggle falls back.
        assertEquals(
            HapticFeedbackConstants.CONFIRM,
            HapticLogic.constantFor(HapticLogic.Cue.CONFIRM, 30)
        )
        assertEquals(
            HapticFeedbackConstants.REJECT,
            HapticLogic.constantFor(HapticLogic.Cue.REJECT, 33)
        )
        assertEquals(
            HapticFeedbackConstants.CLOCK_TICK,
            HapticLogic.constantFor(HapticLogic.Cue.TOGGLE_ON, 33)
        )
        // API 26-29: clock tick / long press fallbacks.
        assertEquals(
            HapticFeedbackConstants.CLOCK_TICK,
            HapticLogic.constantFor(HapticLogic.Cue.CONFIRM, 26)
        )
        assertEquals(
            HapticFeedbackConstants.LONG_PRESS,
            HapticLogic.constantFor(HapticLogic.Cue.REJECT, 29)
        )
        assertEquals(
            HapticFeedbackConstants.CLOCK_TICK,
            HapticLogic.constantFor(
                HapticLogic.Cue.TOGGLE_OFF, 26
            )
        )
    }

    @Test
    fun `haptic toggle off suppresses and grade cues`() {
        assertTrue(HapticLogic.shouldFire(enabled = true))
        assertFalse(HapticLogic.shouldFire(enabled = false))
        assertEquals(
            HapticLogic.Cue.CONFIRM,
            HapticLogic.cueForFlashcardGrade(5)
        )
        assertEquals(
            HapticLogic.Cue.CONFIRM,
            HapticLogic.cueForFlashcardGrade(3)
        )
        assertEquals(
            HapticLogic.Cue.REJECT,
            HapticLogic.cueForFlashcardGrade(2)
        )
        assertEquals(
            HapticLogic.Cue.REJECT,
            HapticLogic.cueForFlashcardGrade(0)
        )
    }

    // ---- Local router + tool set ------------------------------

    @Test
    fun `local router pomodoro hinglish`() {
        val start = LocalCommandRouter.parse(
            "25 minute pomodoro shuru karo"
        )
        assertEquals("pomodoro_timer", start?.toolName)
        assertEquals("start", start?.args?.get("action"))
        assertEquals("25", start?.args?.get("focusMinutes"))
        assertEquals("5", start?.args?.get("breakMinutes"))

        val pair = LocalCommandRouter.parse("50/10 pomodoro")
        assertEquals("50", pair?.args?.get("focusMinutes"))
        assertEquals("10", pair?.args?.get("breakMinutes"))

        val custom = LocalCommandRouter.parse(
            "pomodoro 40 minute focus 8 minute break"
        )
        assertEquals("40", custom?.args?.get("focusMinutes"))
        assertEquals("8", custom?.args?.get("breakMinutes"))

        assertEquals(
            "stop",
            LocalCommandRouter.parse("pomodoro band karo")
                ?.args?.get("action")
        )
        assertEquals(
            "status",
            LocalCommandRouter.parse("pomodoro kitna bacha")
                ?.args?.get("action")
        )
        // Generic timer still routes to set_timer, not pomodoro.
        assertEquals(
            "set_timer",
            LocalCommandRouter.parse("5 minute ka timer")
                ?.toolName
        )
    }

    @Test
    fun `46 tools including pomodoro mapped`() {
        val names = LiveProtocol.toolDeclarations().map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(46, names.size)
        assertTrue("pomodoro_timer" in names)
        assertTrue(
            LiveProtocol.plannedActionFor(
                ToolCall("1", "pomodoro_timer", emptyMap())
            ) != null
        )
        assertTrue(
            "pomodoro_timer" in
                LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS
        )
    }
}
