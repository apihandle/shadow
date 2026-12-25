package com.shadow.agent

import android.graphics.Rect
import com.shadow.agent.accessibility.UiElement
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.safety.ScrollDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class SafetyGateTest {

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

    private fun verdict(
        action: PlannedAction,
        target: UiElement?,
        packageName: String = "com.example.app",
        screenText: String = "",
        strictMode: Boolean = true
    ): RiskLevel = gate.evaluate(
        action = action,
        target = target,
        packageName = packageName,
        screenText = screenText,
        strictMode = strictMode
    ).level

    @Test
    fun `password target is blocked`() {
        val level = verdict(
            PlannedAction(AgentActionType.TAP, targetId = 1),
            element("[REDACTED_PASSWORD]", isPassword = true)
        )
        assertEquals(RiskLevel.BLOCKED, level)
    }

    @Test
    fun `typing otp or pin is blocked`() {
        assertEquals(
            RiskLevel.BLOCKED,
            verdict(
                PlannedAction(
                    AgentActionType.TYPE,
                    targetId = 1,
                    text = "482910"
                ),
                element("Enter OTP")
            )
        )
        assertEquals(
            RiskLevel.BLOCKED,
            verdict(
                PlannedAction(
                    AgentActionType.TYPE,
                    targetId = 1,
                    text = "1234"
                ),
                element("UPI PIN")
            )
        )
    }

    @Test
    fun `factory reset and device admin are blocked`() {
        assertEquals(
            RiskLevel.BLOCKED,
            verdict(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Factory reset")
            )
        )
        assertEquals(
            RiskLevel.BLOCKED,
            verdict(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Erase all data")
            )
        )
        assertEquals(
            RiskLevel.BLOCKED,
            verdict(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Activate device admin")
            )
        )
    }

    @Test
    fun `payments and destructive actions need confirmation`() {
        val labels = listOf(
            "Pay now",
            "Pay with UPI",
            "Transfer money",
            "Buy now",
            "Checkout",
            "Place order",
            "Delete account",
            "Uninstall",
            "Remove photo",
            "Clear data"
        )
        for (label in labels) {
            assertEquals(
                label,
                RiskLevel.CONFIRM_REQUIRED,
                verdict(
                    PlannedAction(AgentActionType.TAP, targetId = 1),
                    element(label)
                )
            )
        }
    }

    @Test
    fun `sending and permission grants need confirmation in strict mode`() {
        for (label in listOf("Send", "Post", "Publish", "Call", "Allow", "Grant")) {
            assertEquals(
                label,
                RiskLevel.CONFIRM_REQUIRED,
                verdict(
                    PlannedAction(AgentActionType.TAP, targetId = 1),
                    element(label)
                )
            )
        }
    }

    @Test
    fun `sending is safe when strict mode is off but payment still confirms`() {
        assertEquals(
            RiskLevel.SAFE,
            verdict(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Send"),
                strictMode = false
            )
        )
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            verdict(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Pay now"),
                strictMode = false
            )
        )
    }

    @Test
    fun `ordinary navigation is safe`() {
        assertEquals(
            RiskLevel.SAFE,
            verdict(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Search")
            )
        )
        assertEquals(
            RiskLevel.SAFE,
            verdict(
                PlannedAction(
                    AgentActionType.SCROLL,
                    direction = ScrollDirection.DOWN
                ),
                null
            )
        )
        assertEquals(
            RiskLevel.SAFE,
            verdict(
                PlannedAction(AgentActionType.OPEN_APP, text = "YouTube"),
                null
            )
        )
        assertEquals(
            RiskLevel.SAFE,
            verdict(PlannedAction(AgentActionType.BACK), null)
        )
    }

    @Test
    fun `opening a payment app needs confirmation`() {
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            verdict(
                PlannedAction(AgentActionType.OPEN_APP, text = "PhonePe"),
                null
            )
        )
    }

    @Test
    fun `word boundaries prevent false positives`() {
        // "Payment" contains "pay" but is not a payment action.
        assertEquals(
            RiskLevel.SAFE,
            verdict(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Payment settings")
            )
        )
        // "Sender" contains "send" but is not a send button.
        assertEquals(
            RiskLevel.SAFE,
            verdict(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Sender name")
            )
        )
    }

    @Test
    fun `disabling shadow protection is blocked`() {
        assertEquals(
            RiskLevel.BLOCKED,
            verdict(
                PlannedAction(AgentActionType.TAP, targetId = 1),
                element("Disable safety"),
                packageName = "com.shadow.agent"
            )
        )
    }
}
