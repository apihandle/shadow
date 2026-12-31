package com.shadow.agent

import android.graphics.Rect
import com.shadow.agent.accessibility.ClickTier
import com.shadow.agent.accessibility.ClickTierLogic
import com.shadow.agent.accessibility.DoublePressDetector
import com.shadow.agent.accessibility.EventSettleLogic
import com.shadow.agent.accessibility.PxRect
import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.accessibility.ScrollLogic
import com.shadow.agent.accessibility.TapResult
import com.shadow.agent.accessibility.TextInjectionLogic
import com.shadow.agent.accessibility.UiElement
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.16 control reliability: event-driven settle decisions,
 * 3-tier verified click planning + gesture-point occlusion,
 * text-injection verification, scroll_and_find duplicate-hash
 * stop, Volume-Down x2 detector, and SafetyGate hard blocks
 * (password/OTP/UPI/banking/payment tap, type, vision).
 */
class ReliabilityV1516Test {

    // ---- Event-driven settle ------------------------------------

    @Test
    fun `settle waits one full debounce even if screen was quiet`() {
        // Last event long before the wait started: an event that
        // is merely late must not fake a settle.
        assertEquals(
            "WAITING",
            EventSettleLogic.decision(
                startedAtMs = 10_000, lastEventAtMs = 1_000,
                nowMs = 10_100
            )
        )
        assertEquals(
            "SETTLED",
            EventSettleLogic.decision(
                startedAtMs = 10_000, lastEventAtMs = 1_000,
                nowMs = 10_180
            )
        )
    }

    @Test
    fun `each new event restarts the debounce window`() {
        // Event at 10_500: quiet only from there.
        assertEquals(
            "WAITING",
            EventSettleLogic.decision(10_000, 10_500, 10_600)
        )
        assertEquals(
            "SETTLED",
            EventSettleLogic.decision(10_000, 10_500, 10_680)
        )
    }

    @Test
    fun `settle caps at 1000 ms however busy the screen is`() {
        assertEquals(
            "TIMEOUT",
            EventSettleLogic.decision(10_000, 10_990, 11_000)
        )
        assertEquals(180L, EventSettleLogic.DEBOUNCE_MS)
        assertEquals(1_000L, EventSettleLogic.MAX_WAIT_MS)
    }

    @Test
    fun `settle waitMs sleeps to the next decision point`() {
        // Debounce expiry sooner than the cap.
        assertEquals(
            80L,
            EventSettleLogic.waitMs(10_000, 10_000, 10_100)
        )
        // Cap sooner than debounce expiry.
        assertEquals(
            50L,
            EventSettleLogic.waitMs(10_000, 10_900, 10_950)
        )
        // Already decided.
        assertEquals(
            0L,
            EventSettleLogic.waitMs(10_000, 10_000, 10_500)
        )
    }

    // ---- 3-tier verified click ----------------------------------

    @Test
    fun `click plan is node then ancestor then gesture`() {
        assertEquals(
            listOf(
                ClickTier.NODE, ClickTier.ANCESTOR,
                ClickTier.GESTURE
            ),
            ClickTierLogic.plan(
                hasClickableAncestor = true,
                ancestorIsTarget = false,
                gesturePointAllowed = true
            )
        )
    }

    @Test
    fun `click plan dedupes ancestor that is the node itself`() {
        assertEquals(
            listOf(ClickTier.NODE, ClickTier.GESTURE),
            ClickTierLogic.plan(
                hasClickableAncestor = true,
                ancestorIsTarget = true,
                gesturePointAllowed = true
            )
        )
        assertEquals(
            listOf(ClickTier.NODE, ClickTier.GESTURE),
            ClickTierLogic.plan(
                hasClickableAncestor = false,
                ancestorIsTarget = false,
                gesturePointAllowed = true
            )
        )
    }

    @Test
    fun `click plan drops gesture when point is not verified`() {
        assertEquals(
            listOf(ClickTier.NODE, ClickTier.ANCESTOR),
            ClickTierLogic.plan(
                hasClickableAncestor = true,
                ancestorIsTarget = false,
                gesturePointAllowed = false
            )
        )
    }

    @Test
    fun `gesture point inside IME window is refused`() {
        val ime = PxRect(0, 1400, 1080, 2400)
        assertEquals(
            "IN_IME",
            ClickTierLogic.gesturePointVerdict(
                540, 1800, ime, safetyBlocked = false,
                screenWidthPx = 1080, screenHeightPx = 2400
            )
        )
        // Just above the keyboard is fine; IME top edge is inside.
        assertEquals(
            "OK",
            ClickTierLogic.gesturePointVerdict(
                540, 1399, ime, safetyBlocked = false,
                screenWidthPx = 1080, screenHeightPx = 2400
            )
        )
        assertEquals(
            "IN_IME",
            ClickTierLogic.gesturePointVerdict(
                540, 1400, ime, safetyBlocked = false,
                screenWidthPx = 1080, screenHeightPx = 2400
            )
        )
        // No keyboard open.
        assertEquals(
            "OK",
            ClickTierLogic.gesturePointVerdict(
                540, 1800, null, safetyBlocked = false,
                screenWidthPx = 1080, screenHeightPx = 2400
            )
        )
    }

    @Test
    fun `gesture point blocked region and off screen refused`() {
        assertEquals(
            "BLOCKED_REGION",
            ClickTierLogic.gesturePointVerdict(
                100, 100, null, safetyBlocked = true,
                screenWidthPx = 1080, screenHeightPx = 2400
            )
        )
        assertEquals(
            "OFF_SCREEN",
            ClickTierLogic.gesturePointVerdict(
                1080, 100, null, safetyBlocked = false,
                screenWidthPx = 1080, screenHeightPx = 2400
            )
        )
        assertEquals(
            "OFF_SCREEN",
            ClickTierLogic.gesturePointVerdict(
                100, -1, null, safetyBlocked = false,
                screenWidthPx = 1080, screenHeightPx = 2400
            )
        )
    }

    @Test
    fun `screen hash verdict tokens and tier statuses`() {
        assertEquals(
            "SCREEN_CHANGED",
            ClickTierLogic.screenChangeToken("a:1", "a:2")
        )
        assertEquals(
            ReliabilityLogic.NO_EFFECT,
            ClickTierLogic.screenChangeToken("a:1", "a:1")
        )
        assertEquals(
            "NO_EFFECT_SCREEN_UNCHANGED", ReliabilityLogic.NO_EFFECT
        )
        assertEquals(
            "CLICK_OK_CHANGED",
            ClickTierLogic.successStatus(ClickTier.NODE)
        )
        assertEquals(
            "CLICK_OK_CHANGED",
            ClickTierLogic.successStatus(ClickTier.ANCESTOR)
        )
        assertEquals(
            "GESTURE_OK_CHANGED",
            ClickTierLogic.successStatus(ClickTier.GESTURE)
        )
    }

    @Test
    fun `tap result carries screenChanged and tier additively`() {
        val changed = TapResult(
            "CLICK_OK_CHANGED", "SCREEN_CHANGED via NODE tier",
            screenChanged = true, tier = "NODE"
        )
        assertTrue(changed.succeeded)
        assertEquals(true, changed.screenChanged)
        val unchanged = TapResult(
            ReliabilityLogic.NO_EFFECT,
            ReliabilityLogic.NO_EFFECT_GUIDANCE,
            screenChanged = false, tier = "GESTURE"
        )
        assertFalse(unchanged.succeeded)
        assertEquals(false, unchanged.screenChanged)
        // Old constructions still compile/work with defaults.
        assertNull(TapResult("LONG_PRESS_OK").screenChanged)
        assertTrue(TapResult("LONG_PRESS_OK").succeeded)
    }

    // ---- Text injection ------------------------------------------

    @Test
    fun `text verification needs exact field content`() {
        assertTrue(
            TextInjectionLogic.isVerified("hello", "hello")
        )
        assertTrue(
            TextInjectionLogic.isVerified(" hello ", "hello")
        )
        // Contains is not verification: pre-existing text would
        // fake success when injection failed.
        assertFalse(
            TextInjectionLogic.isVerified("hello world", "hello")
        )
        assertFalse(TextInjectionLogic.isVerified("", "hello"))
        assertFalse(TextInjectionLogic.isVerified(null, "hello"))
    }

    @Test
    fun `injection step set-text then paste then fail`() {
        assertEquals(
            "VERIFIED",
            TextInjectionLogic.step("hello", "hello", false)
        )
        assertEquals(
            "TRY_PASTE",
            TextInjectionLogic.step("", "hello", false)
        )
        assertEquals(
            "VERIFIED",
            TextInjectionLogic.step(
                "", "hello", pasteTried = true,
                observedAfterPaste = "hello"
            )
        )
        assertEquals(
            "FAILED",
            TextInjectionLogic.step(
                "", "hello", pasteTried = true,
                observedAfterPaste = "hell"
            )
        )
    }

    // ---- scroll_and_find duplicate hash --------------------------

    @Test
    fun `find step stops on duplicate hash cycle`() {
        assertEquals(
            "STOP_DUPLICATE",
            ScrollLogic.findStep(
                found = false, scrollsDone = 2, maxScrolls = 6,
                lastContentChanged = true, duplicateHash = true
            )
        )
        // Found still wins over the duplicate stop.
        assertEquals(
            "FOUND",
            ScrollLogic.findStep(
                found = true, scrollsDone = 2, maxScrolls = 6,
                lastContentChanged = true, duplicateHash = true
            )
        )
        // Step budget still applies and clamps.
        assertEquals(
            "STOP_MAX",
            ScrollLogic.findStep(
                found = false, scrollsDone = 6, maxScrolls = 6,
                lastContentChanged = true, duplicateHash = false
            )
        )
        assertEquals(
            "STOP_END",
            ScrollLogic.findStep(
                found = false, scrollsDone = 1, maxScrolls = 6,
                lastContentChanged = false, duplicateHash = false
            )
        )
        // Original 4-arg decision unchanged.
        assertEquals(
            "SCROLL_AGAIN",
            ScrollLogic.findStep(false, 1, 6, true)
        )
    }

    // ---- Volume-Down x2 emergency stop ---------------------------

    @Test
    fun `volume down twice within window fires once`() {
        val detector = DoublePressDetector()
        assertFalse(detector.onPress(1_000))
        assertTrue(detector.onPress(1_400))
        // Third press starts a fresh pair; fourth fires again.
        assertFalse(detector.onPress(1_500))
        assertTrue(detector.onPress(1_900))
    }

    @Test
    fun `volume down slow presses and auto-repeat never fire`() {
        val detector = DoublePressDetector()
        assertFalse(detector.onPress(1_000))
        // 601 ms later: outside the 600 ms window, new first press.
        assertFalse(detector.onPress(1_601))
        // Auto-repeat of the held key does not count.
        assertFalse(detector.onPress(1_700, repeatCount = 3))
        assertTrue(detector.onPress(1_800))
        // Exactly at the window edge still counts.
        val edge = DoublePressDetector()
        assertFalse(edge.onPress(5_000))
        assertTrue(edge.onPress(5_600))
        assertEquals(600L, DoublePressDetector.DEFAULT_WINDOW_MS)
    }

    // ---- SafetyGate hard blocks ----------------------------------

    private val gate = SafetyGate()

    private fun element(
        text: String,
        isPassword: Boolean = false
    ): UiElement = UiElement(
        id = 1,
        className = "Button",
        text = text,
        contentDesc = "",
        bounds = Rect(0, 0, 200, 80),
        centerX = 100,
        centerY = 40,
        isClickable = true,
        isEditable = false,
        isScrollable = false,
        isCheckable = false,
        isPassword = isPassword
    )

    @Test
    fun `hard block password and otp pin targets`() {
        assertNotNull(
            gate.hardBlockReason(
                "com.example.app", "Password",
                targetIsPassword = true
            )
        )
        assertNotNull(
            gate.hardBlockReason(
                "com.example.app", "Enter OTP",
                targetIsPassword = false
            )
        )
        assertNotNull(
            gate.hardBlockReason(
                "com.example.app", "UPI PIN",
                targetIsPassword = false
            )
        )
        assertNotNull(
            gate.hardBlockReason(
                "com.example.app", "CVV",
                targetIsPassword = false
            )
        )
    }

    @Test
    fun `hard block banking upi payment apps for blind taps`() {
        for (pkg in listOf(
            "com.phonepe.app",
            "net.one97.paytm",
            "com.google.android.apps.nbu.paisa.user",
            "com.hdfcbank.mobilebanking",
            "in.org.npci.upiapp"
        )) {
            assertNotNull(
                pkg,
                gate.hardBlockReason(
                    pkg, "Check balance",
                    targetIsPassword = false
                )
            )
        }
        // Ordinary app + ordinary label: allowed.
        assertNull(
            gate.hardBlockReason(
                "com.google.android.youtube", "Subscribe",
                targetIsPassword = false
            )
        )
    }

    @Test
    fun `payment label blocked only for coordinate taps`() {
        // Gesture tier of a gate-evaluated tap: payment label is
        // the confirmation flow's job, not a hard block.
        assertNull(
            gate.hardBlockReason(
                "com.example.shop", "Pay now",
                targetIsPassword = false,
                includePaymentLabel = false
            )
        )
        // Blind coordinate tap: no confirmation exists, hard block.
        assertNotNull(
            gate.hardBlockReason(
                "com.example.shop", "Pay now",
                targetIsPassword = false,
                includePaymentLabel = true
            )
        )
        assertNotNull(
            gate.hardBlockReason(
                "com.example.shop", "Send money",
                targetIsPassword = false,
                includePaymentLabel = true
            )
        )
    }

    @Test
    fun `type hard block otp and payment apps but not ordinary search`() {
        assertNotNull(
            gate.typeBlockReason(
                "com.example.app", "OTP",
                targetIsPassword = false,
                screenText = "Enter the OTP sent to you"
            )
        )
        assertNotNull(
            gate.typeBlockReason(
                "com.example.app", "",
                targetIsPassword = false,
                screenText = "Enter UPI PIN"
            )
        )
        assertNotNull(
            gate.typeBlockReason(
                "com.example.app", "Password",
                targetIsPassword = true
            )
        )
        // v1.5.22 payment hard stop: even a payment app's
        // search box is hard-blocked — Nova never types inside
        // banking/UPI/payment apps at all.
        assertNotNull(
            gate.typeBlockReason(
                "net.one97.paytm", "Search",
                targetIsPassword = false,
                screenText = "Search contacts"
            )
        )
        // Ordinary search outside payment apps stays allowed.
        assertNull(
            gate.typeBlockReason(
                "com.google.android.youtube", "Search",
                targetIsPassword = false,
                screenText = "Search YouTube"
            )
        )
    }

    @Test
    fun `vision hard block payment apps and secret fields`() {
        assertNotNull(
            gate.visionBlockReason(
                "com.phonepe.app",
                focusedIsPassword = false,
                focusedSensitiveLabel = false
            )
        )
        assertNotNull(
            gate.visionBlockReason(
                "com.example.app",
                focusedIsPassword = true,
                focusedSensitiveLabel = false
            )
        )
        assertNotNull(
            gate.visionBlockReason(
                "com.example.app",
                focusedIsPassword = false,
                focusedSensitiveLabel = true
            )
        )
        assertNull(
            gate.visionBlockReason(
                "com.google.android.youtube",
                focusedIsPassword = false,
                focusedSensitiveLabel = false
            )
        )
    }

    @Test
    fun `evaluate semantics preserved`() {
        // Password target: BLOCKED.
        assertEquals(
            RiskLevel.BLOCKED,
            gate.evaluate(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Password", isPassword = true),
                "com.example.app"
            ).level
        )
        // Typing on an OTP screen: BLOCKED.
        assertEquals(
            RiskLevel.BLOCKED,
            gate.evaluate(
                PlannedAction(
                    AgentActionType.TYPE, targetId = 1, text = "123456"
                ),
                element("Code"),
                "com.example.app",
                screenText = "Enter OTP"
            ).level
        )
        // Payment tap: still CONFIRM_REQUIRED, not hard-blocked.
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            gate.evaluate(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Pay now"),
                "com.example.shop"
            ).level
        )
        // Ordinary tap: SAFE.
        assertEquals(
            RiskLevel.SAFE,
            gate.evaluate(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Subscribe"),
                "com.google.android.youtube"
            ).level
        )
    }
}
