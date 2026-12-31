package com.shadow.agent

import android.graphics.Rect
import com.shadow.agent.accessibility.UiElement
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyActionKind
import com.shadow.agent.safety.SafetyContext
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.safety.SafetyMatrix
import com.shadow.agent.safety.SafetyVerdictSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.20 slice C: SafetyGate matrix classifier. The matrix
 * adds an action-kind floor on top of SafetyGate and must
 * never weaken it: final = max(floor, gate, ambiguity).
 */
class SafetyMatrixTest {

    private val gate = SafetyGate()
    private val matrix = SafetyMatrix(gate)

    private fun level(
        kind: SafetyActionKind,
        context: SafetyContext = SafetyContext()
    ): RiskLevel = matrix.classify(kind, context).level

    // ---- Blocked kinds, whatever the label says -------------------

    @Test
    fun `credential entry kinds are always blocked`() {
        val kinds = listOf(
            SafetyActionKind.PASSWORD_ENTRY,
            SafetyActionKind.OTP_ENTRY,
            SafetyActionKind.PIN_ENTRY,
            SafetyActionKind.UPI_PIN_ENTRY,
            SafetyActionKind.CVV_ENTRY
        )
        for (kind in kinds) {
            // Innocuous label, strict mode off: still blocked.
            assertEquals(
                kind.name, RiskLevel.BLOCKED,
                level(
                    kind,
                    SafetyContext(
                        targetLabel = "Continue",
                        actionText = "1234",
                        strictMode = false
                    )
                )
            )
        }
    }

    @Test
    fun `factory reset device admin disable safety blocked`() {
        for (kind in listOf(
            SafetyActionKind.FACTORY_RESET,
            SafetyActionKind.DEVICE_ADMIN,
            SafetyActionKind.DISABLE_SAFETY
        )) {
            assertEquals(
                kind.name, RiskLevel.BLOCKED,
                level(
                    kind,
                    SafetyContext(
                        targetLabel = "OK", strictMode = false
                    )
                )
            )
        }
    }

    @Test
    fun `password target blocks even a safe kind`() {
        assertEquals(
            RiskLevel.BLOCKED,
            level(
                SafetyActionKind.TYPE_TEXT,
                SafetyContext(
                    targetLabel = "Message",
                    actionText = "hello",
                    targetIsPassword = true
                )
            )
        )
    }

    @Test
    fun `typing into otp labelled field blocked by gate`() {
        val verdict = matrix.classify(
            SafetyActionKind.TYPE_TEXT,
            SafetyContext(
                targetLabel = "Enter OTP",
                actionText = "482910"
            )
        )
        assertEquals(RiskLevel.BLOCKED, verdict.level)
        assertEquals(RiskLevel.SAFE, verdict.floorLevel)
    }

    // ---- Confirm kinds, whatever the label says ---------------------

    @Test
    fun `delete uninstall public post checkout confirm`() {
        val cases = mapOf(
            SafetyActionKind.DELETE_ITEM to "Bin it",
            SafetyActionKind.DELETE_ALL to "Empty",
            SafetyActionKind.UNINSTALL_APP to "Remove app",
            SafetyActionKind.PUBLIC_POST to "Share",
            SafetyActionKind.PUBLIC_COMMENT to "Reply",
            SafetyActionKind.CHECKOUT to "Continue",
            SafetyActionKind.PAYMENT to "Proceed",
            SafetyActionKind.BOOKING_PURCHASE to "Reserve",
            SafetyActionKind.CLEAR_APP_DATA to "Reset",
            SafetyActionKind.GRANT_PERMISSION to "Allow",
            SafetyActionKind.INSTALL_APP to "Get",
            SafetyActionKind.OPEN_PAYMENT_APP to "PhonePe"
        )
        for ((kind, label) in cases) {
            assertEquals(
                kind.name, RiskLevel.CONFIRM_REQUIRED,
                level(
                    kind,
                    SafetyContext(
                        targetLabel = label, strictMode = false
                    )
                )
            )
        }
    }

    @Test
    fun `checkout is confirm not blocked, upi pin step blocks`() {
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            level(
                SafetyActionKind.CHECKOUT,
                SafetyContext(targetLabel = "Place order")
            )
        )
        assertEquals(
            RiskLevel.BLOCKED,
            level(
                SafetyActionKind.UPI_PIN_ENTRY,
                SafetyContext(targetLabel = "Enter UPI PIN")
            )
        )
    }

    // ---- Send ambiguity ----------------------------------------------

    @Test
    fun `ambiguous send confirms even with strict mode off`() {
        val verdict = matrix.classify(
            SafetyActionKind.SEND_MESSAGE,
            SafetyContext(
                targetLabel = "Send",
                actionText = "hello",
                strictMode = false,
                recipientAmbiguous = true
            )
        )
        assertEquals(RiskLevel.CONFIRM_REQUIRED, verdict.level)
        assertEquals(
            SafetyVerdictSource.AMBIGUITY, verdict.source
        )
    }

    @Test
    fun `send follows strict mode when recipient is clear`() {
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            level(
                SafetyActionKind.SEND_MESSAGE,
                SafetyContext(
                    targetLabel = "Send", actionText = "hello",
                    strictMode = true
                )
            )
        )
        assertEquals(
            RiskLevel.SAFE,
            level(
                SafetyActionKind.SEND_MESSAGE,
                SafetyContext(
                    targetLabel = "Send", actionText = "hello",
                    strictMode = false
                )
            )
        )
        // No label at all: strict mode still confirms a send.
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            level(
                SafetyActionKind.SEND_MESSAGE,
                SafetyContext(actionText = "hello")
            )
        )
    }

    @Test
    fun `ambiguous target or amount confirms`() {
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            level(
                SafetyActionKind.EDIT_TEXT,
                SafetyContext(
                    targetLabel = "Message",
                    targetAmbiguous = true
                )
            )
        )
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            level(
                SafetyActionKind.CHECKOUT,
                SafetyContext(
                    targetLabel = "Continue",
                    amountAmbiguous = true
                )
            )
        )
        // Read-only kinds stay safe despite target ambiguity.
        assertEquals(
            RiskLevel.SAFE,
            level(
                SafetyActionKind.SELECT_TEXT,
                SafetyContext(
                    targetLabel = "Message",
                    targetAmbiguous = true
                )
            )
        )
    }

    // ---- Safe kinds -----------------------------------------------------

    @Test
    fun `ordinary actions are safe`() {
        for (kind in listOf(
            SafetyActionKind.NAVIGATE,
            SafetyActionKind.SCROLL,
            SafetyActionKind.SEARCH,
            SafetyActionKind.SELECT_TEXT,
            SafetyActionKind.COPY_TEXT,
            SafetyActionKind.CUT_TEXT
        )) {
            assertEquals(
                kind.name, RiskLevel.SAFE,
                level(kind, SafetyContext(targetLabel = "Search"))
            )
        }
        assertEquals(
            RiskLevel.SAFE,
            level(
                SafetyActionKind.TYPE_TEXT,
                SafetyContext(
                    targetLabel = "Message",
                    actionText = "hello there"
                )
            )
        )
        assertEquals(
            RiskLevel.SAFE,
            level(
                SafetyActionKind.OPEN_APP,
                SafetyContext(
                    targetLabel = "YouTube",
                    actionText = "YouTube"
                )
            )
        )
    }

    // ---- Never weaker than SafetyGate ------------------------------------

    @Test
    fun `matrix never downgrades a gate verdict`() {
        val labels = listOf(
            "Pay now", "Delete account", "Uninstall",
            "Factory reset", "Activate device admin",
            "Send", "Post", "Allow", "Checkout",
            "Erase all data", "Search", "Continue"
        )
        for (label in labels) {
            val gateLevel = gate.evaluate(
                PlannedAction(AgentActionType.TAP, text = label),
                target = null,
                packageName = "com.example.app"
            ).level
            for (kind in SafetyActionKind.entries) {
                val matrixLevel = level(
                    kind, SafetyContext(targetLabel = label)
                )
                assertTrue(
                    "$kind on '$label': matrix $matrixLevel " +
                        "weaker than gate $gateLevel",
                    matrixLevel.ordinal >= gateLevel.ordinal
                )
            }
        }
    }

    @Test
    fun `gate phrase blocks a safe kind by label`() {
        // Kind says navigate; the label says factory reset.
        assertEquals(
            RiskLevel.BLOCKED,
            level(
                SafetyActionKind.TAP_GENERIC,
                SafetyContext(targetLabel = "Factory reset")
            )
        )
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            level(
                SafetyActionKind.TAP_GENERIC,
                SafetyContext(targetLabel = "Pay now")
            )
        )
    }

    @Test
    fun `resolved password node blocks through the gate`() {
        val node = UiElement(
            id = 1, className = "EditText", text = "",
            contentDesc = "Password",
            bounds = Rect(0, 0, 200, 80),
            centerX = 100, centerY = 40,
            isClickable = true, isEditable = true,
            isScrollable = false, isCheckable = false,
            isPassword = true
        )
        val verdict = matrix.classify(
            SafetyActionKind.TYPE_TEXT,
            SafetyContext(actionText = "hello"),
            target = node
        )
        assertEquals(RiskLevel.BLOCKED, verdict.level)
        assertEquals(RiskLevel.BLOCKED, verdict.gateLevel)
    }

    // ---- Hard-block integration -------------------------------------------

    @Test
    fun `blind and precise tap in payment app block`() {
        val blind = matrix.classify(
            SafetyActionKind.TAP_GENERIC,
            SafetyContext(
                targetLabel = "Continue",
                packageName = "com.phonepe.app",
                blindGesture = true
            )
        )
        assertEquals(RiskLevel.BLOCKED, blind.level)
        val precise = matrix.classify(
            SafetyActionKind.CHECKOUT,
            SafetyContext(
                targetLabel = "Continue",
                packageName = "com.phonepe.app",
                blindGesture = false
            )
        )
        // v1.5.22 hard stop: ANY tap inside a payment app
        // blocks, precise or blind.
        assertEquals(RiskLevel.BLOCKED, precise.level)
    }

    @Test
    fun `screenshot of payment app or otp field blocks`() {
        assertEquals(
            RiskLevel.BLOCKED,
            level(
                SafetyActionKind.SCREENSHOT,
                SafetyContext(packageName = "com.phonepe.app")
            )
        )
        assertEquals(
            RiskLevel.BLOCKED,
            level(
                SafetyActionKind.SCREENSHOT,
                SafetyContext(targetLabel = "Enter OTP")
            )
        )
        assertEquals(
            RiskLevel.SAFE,
            level(
                SafetyActionKind.SCREENSHOT,
                SafetyContext(
                    targetLabel = "Home",
                    packageName = "com.example.app"
                )
            )
        )
    }

    @Test
    fun `email carrying otp text blocks, ordinary email confirms`() {
        assertEquals(
            RiskLevel.BLOCKED,
            level(
                SafetyActionKind.SEND_EMAIL,
                SafetyContext(
                    targetLabel = "Send",
                    actionText = "my otp is 482910"
                )
            )
        )
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            level(
                SafetyActionKind.SEND_EMAIL,
                SafetyContext(
                    targetLabel = "Send",
                    actionText = "meeting at five"
                )
            )
        )
        // A chat message merely mentioning OTP is not blocked;
        // entering a code is the blocked step.
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            level(
                SafetyActionKind.SEND_MESSAGE,
                SafetyContext(
                    targetLabel = "Send",
                    actionText = "otp scam se bacho"
                )
            )
        )
    }

    @Test
    fun `floors table matches spec`() {
        assertEquals(
            RiskLevel.BLOCKED,
            SafetyMatrix.FLOORS[SafetyActionKind.UPI_PIN_ENTRY]
        )
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            SafetyMatrix.FLOORS[SafetyActionKind.CHECKOUT]
        )
        assertEquals(
            RiskLevel.SAFE,
            matrix.floorFor(SafetyActionKind.SCROLL)
        )
        assertEquals(
            RiskLevel.BLOCKED,
            SafetyMatrix.escalate(
                RiskLevel.SAFE, RiskLevel.BLOCKED
            )
        )
    }
}
