package com.shadow.agent

import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.orchestrator.AgentOrchestrator
import com.shadow.agent.orchestrator.ChainContext
import com.shadow.agent.orchestrator.Decision
import com.shadow.agent.orchestrator.FailureKind
import com.shadow.agent.orchestrator.Goal
import com.shadow.agent.orchestrator.ImeRemedy
import com.shadow.agent.orchestrator.Observation
import com.shadow.agent.orchestrator.OrchestratorSession
import com.shadow.agent.orchestrator.Phase
import com.shadow.agent.orchestrator.PopupKind
import com.shadow.agent.orchestrator.ReceiptStatus
import com.shadow.agent.orchestrator.RecoveryAction
import com.shadow.agent.orchestrator.Route
import com.shadow.agent.orchestrator.RoutineId
import com.shadow.agent.safety.RiskLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.5.20 slice A: orchestrator loop, router, recovery, receipts. */
class AgentOrchestratorTest {

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        clickable: Boolean = false,
        editable: Boolean = false,
        top: Int = id * 100,
        bottom: Int = top + 80
    ) = RawNode(
        id = id, text = text, contentDescription = desc,
        isClickable = clickable, isEditable = editable,
        boundsLeft = 10, boundsTop = top,
        boundsRight = 400, boundsBottom = bottom
    )

    private fun goal(
        risk: RiskLevel = RiskLevel.SAFE,
        needsVisual: Boolean = false,
        hasIntent: Boolean = false,
        accessibility: Boolean = true
    ) = Goal(
        tool = "toggle_connectivity",
        description = "Turn Wi-Fi on",
        desiredState = "wifi=on",
        risk = risk,
        needsVisual = needsVisual,
        hasIntentFastPath = hasIntent,
        accessibilityAvailable = accessibility
    )

    @Test
    fun `router prefers intent then accessibility then see_screen`() {
        assertEquals(
            Route.INTENT,
            AgentOrchestrator.route(goal(hasIntent = true))
        )
        assertEquals(
            Route.ACCESSIBILITY,
            AgentOrchestrator.route(goal())
        )
        assertEquals(
            Route.SEE_SCREEN,
            AgentOrchestrator.route(goal(accessibility = false))
        )
        // Visual goals cannot be answered by an intent.
        assertEquals(
            Route.SEE_SCREEN,
            AgentOrchestrator.route(
                goal(hasIntent = true, needsVisual = true)
            )
        )
    }

    @Test
    fun `plan includes read-before and verify for state goals`() {
        val plan = AgentOrchestrator.plan(goal(hasIntent = true))
        assertEquals(
            listOf("observe", "read_before", "act", "verify"),
            plan.steps.map { it.id }
        )
        assertEquals(Route.INTENT, plan.route)
    }

    @Test
    fun `decide order safety confirm permission already popup act`() {
        val obs = Observation("com.example", emptyList())
        assertTrue(
            AgentOrchestrator.decide(
                goal(risk = RiskLevel.BLOCKED), obs
            ) is Decision.Blocked
        )
        assertTrue(
            AgentOrchestrator.decide(
                goal(risk = RiskLevel.CONFIRM_REQUIRED), obs
            ) is Decision.AskUser
        )
        assertTrue(
            AgentOrchestrator.decide(
                goal(),
                obs.copy(
                    permissionSettingsAction =
                        "android.settings.ACCESSIBILITY_SETTINGS"
                )
            ) is Decision.PermissionMissing
        )
        assertTrue(
            AgentOrchestrator.decide(
                goal(), obs, alreadyInDesiredState = true
            ) is Decision.AlreadyDone
        )
        val popupObs = Observation(
            "com.example",
            listOf(node(1, text = "Not now", clickable = true))
        )
        assertTrue(
            AgentOrchestrator.decide(goal(), popupObs)
                is Decision.DismissPopup
        )
        assertTrue(
            AgentOrchestrator.decide(goal(), obs)
                is Decision.Act
        )
    }

    @Test
    fun `popup detection kinds and never-auto labels`() {
        fun hit(label: String) = AgentOrchestrator.detectPopup(
            "com.example",
            listOf(node(1, text = label, clickable = true))
        )
        assertEquals(PopupKind.NOT_NOW, hit("Not now")?.kind)
        assertEquals(PopupKind.SKIP, hit("Skip ad")?.kind)
        assertEquals(
            PopupKind.MAYBE_LATER, hit("Maybe later")?.kind
        )
        assertEquals(PopupKind.CLOSE, hit("Close")?.kind)
        assertTrue(hit("Not now")!!.safeToAutoDismiss)
        // Destructive / consent-to-act labels are never auto.
        assertNull(hit("Delete"))
        assertNull(hit("Pay"))
        // Non-clickable text is not a popup control.
        assertNull(
            AgentOrchestrator.detectPopup(
                "com.example", listOf(node(1, text = "Not now"))
            )
        )
    }

    @Test
    fun `permission dialog is never auto dismissed`() {
        val nodes = listOf(
            node(1, text = "Allow", clickable = true),
            node(2, text = "Not now", clickable = true)
        )
        assertNull(
            AgentOrchestrator.detectPopup(
                "com.android.permissioncontroller", nodes
            )
        )
    }

    @Test
    fun `cookie consent prefers reject and accept needs user`() {
        val both = listOf(
            node(1, text = "We use cookies to improve"),
            node(2, text = "Accept all", clickable = true),
            node(3, text = "Reject all", clickable = true)
        )
        val hit = AgentOrchestrator.detectPopup(
            "com.example", both
        )
        assertEquals(PopupKind.COOKIE_REJECT, hit?.kind)
        assertTrue(hit!!.safeToAutoDismiss)

        val acceptOnly = listOf(
            node(1, text = "Cookie consent"),
            node(2, text = "Accept all", clickable = true)
        )
        val acceptHit = AgentOrchestrator.detectPopup(
            "com.example", acceptOnly
        )
        assertEquals(PopupKind.COOKIE_ACCEPT, acceptHit?.kind)
        assertFalse(acceptHit!!.safeToAutoDismiss)
        assertTrue(
            AgentOrchestrator.decide(
                goal(), Observation("com.example", acceptOnly)
            ) is Decision.AskUser
        )
    }

    @Test
    fun `ime cover remedies for button editable and partial`() {
        val button = node(
            1, text = "Send", clickable = true,
            top = 1800, bottom = 1900
        )
        val covered = AgentOrchestrator.imeCover(
            button, keyboardTopPx = 1600
        )
        assertTrue(covered.covered)
        assertEquals(ImeRemedy.HIDE_KEYBOARD, covered.remedy)

        val field = node(
            2, text = "Message", editable = true,
            top = 1800, bottom = 1900
        )
        assertEquals(
            ImeRemedy.SCROLL_TARGET_UP,
            AgentOrchestrator.imeCover(field, 1600).remedy
        )

        val partial = node(
            3, text = "Next", clickable = true,
            top = 1500, bottom = 1700
        )
        val partialCover = AgentOrchestrator.imeCover(
            partial, keyboardTopPx = 1650
        )
        assertFalse(partialCover.covered)
        assertTrue(partialCover.partiallyCovered)
        assertEquals(
            ImeRemedy.SCROLL_TARGET_UP, partialCover.remedy
        )

        val visible = node(4, text = "Top", top = 100)
        assertEquals(
            ImeRemedy.NONE,
            AgentOrchestrator.imeCover(visible, 1600).remedy
        )
        // Keyboard closed: never suggest Back.
        assertEquals(
            ImeRemedy.NONE,
            AgentOrchestrator.imeCover(
                button, keyboardTopPx = null,
                keyboardOpen = false
            ).remedy
        )
    }

    @Test
    fun `verify receipts success already and no effect`() {
        val before = Observation(
            "com.example", emptyList(), screenHash = "a"
        )
        val changed = before.copy(screenHash = "b")
        assertEquals(
            ReceiptStatus.VERIFIED_SUCCESS,
            AgentOrchestrator.verify(
                goal(), before, changed, performed = true
            ).status
        )
        assertEquals(
            ReceiptStatus.FAILED_NO_EFFECT,
            AgentOrchestrator.verify(
                goal(), before, before, performed = true
            ).status
        )
        assertEquals(
            ReceiptStatus.ALREADY_IN_DESIRED_STATE,
            AgentOrchestrator.verify(
                goal(), before, before, performed = false,
                wasAlreadyInDesiredState = true
            ).status
        )
        // Read-back state outranks hash movement.
        assertEquals(
            ReceiptStatus.FAILED_NO_EFFECT,
            AgentOrchestrator.verify(
                goal(), before, changed, performed = true,
                desiredStateReached = false
            ).status
        )
    }

    @Test
    fun `recovery is capped at two changed strategies`() {
        val session = OrchestratorSession(goal())
        val first = session.recover(FailureKind.NO_EFFECT)
        assertTrue(first is RecoveryAction.Retry)
        assertEquals(
            1, (first as RecoveryAction.Retry).attempt
        )
        val second = session.recover(FailureKind.NO_EFFECT)
        assertTrue(second is RecoveryAction.Retry)
        assertEquals(
            Route.SEE_SCREEN,
            (second as RecoveryAction.Retry).route
        )
        val third = session.recover(FailureKind.NO_EFFECT)
        assertTrue(third is RecoveryAction.GiveUp)
        val receipt = (third as RecoveryAction.GiveUp).receipt
        assertEquals(
            ReceiptStatus.FAILED_NO_EFFECT, receipt.status
        )
        assertEquals(2, receipt.recoveryAttempts)
        assertEquals(Phase.DONE, session.phase)
    }

    @Test
    fun `permission failure does not burn recovery retries`() {
        val session = OrchestratorSession(goal())
        val action = session.recover(
            FailureKind.PERMISSION_MISSING,
            Observation(
                "com.example", emptyList(),
                permissionSettingsAction =
                    "android.settings.ACCESSIBILITY_SETTINGS"
            )
        )
        assertTrue(action is RecoveryAction.GiveUp)
        val receipt = (action as RecoveryAction.GiveUp).receipt
        assertEquals(
            ReceiptStatus.PERMISSION_MISSING, receipt.status
        )
        assertEquals(
            "android.settings.ACCESSIBILITY_SETTINGS",
            receipt.permissionSettingsAction
        )
    }

    @Test
    fun `phase transitions are enforced`() {
        val session = OrchestratorSession(goal())
        assertFalse(session.advance(Phase.ACT))
        assertTrue(session.advance(Phase.OBSERVE))
        assertTrue(session.advance(Phase.DECIDE))
        assertTrue(session.advance(Phase.ACT))
        assertTrue(session.advance(Phase.VERIFY))
        assertTrue(session.advance(Phase.RECOVER))
        assertTrue(session.advance(Phase.OBSERVE))
    }

    @Test
    fun `chain context carries payload but refuses secrets`() {
        val chain = ChainContext(
            goalDescription = "Copy address to Maps",
            originPackage = "com.whatsapp",
            totalSteps = 2
        ).carry("address", "Gorakhpur station")!!
            .advance("com.google.android.apps.maps")
        assertTrue(chain.isCrossApp)
        assertEquals("Gorakhpur station", chain.carried["address"])
        assertFalse(
            chain.summaryForModel().contains("Gorakhpur")
        )
        assertNull(chain.carry("otp_code", "123456"))
        assertNull(chain.carry("password", "hunter2"))
    }

    @Test
    fun `routine plans parse aliases and mark confirmations`() {
        assertEquals(
            RoutineId.GOOD_NIGHT,
            AgentOrchestrator.parseRoutineId("good night")
        )
        assertEquals(
            RoutineId.DRIVING,
            AgentOrchestrator.parseRoutineId("driving")
        )
        assertEquals(
            RoutineId.BATTERY_BACHAO,
            AgentOrchestrator.parseRoutineId("battery bachao")
        )
        assertNull(AgentOrchestrator.parseRoutineId("party"))

        val night = AgentOrchestrator.routinePlan(
            "good_night",
            mapOf("wakeHour" to "5", "wakeMinute" to "30")
        )!!
        assertTrue(
            night.steps.any {
                it.tool == "alarm_control" &&
                    it.args["hour"] == "5"
            }
        )
        assertTrue(night.steps.all { it.verifyHint.isNotBlank() })

        val driving = AgentOrchestrator.routinePlan(
            RoutineId.DRIVING
        )
        assertFalse(
            driving.steps.any { it.tool == "maps_navigate" }
        )
        val drivingTo = AgentOrchestrator.routinePlan(
            RoutineId.DRIVING,
            mapOf("destination" to "Gorakhpur")
        )
        assertTrue(
            drivingTo.steps.any {
                it.tool == "maps_navigate" &&
                    it.needsConfirmation
            }
        )

        val bachao = AgentOrchestrator.routinePlan(
            RoutineId.BATTERY_BACHAO
        )
        val wifiStep = bachao.steps.first {
            it.args["kind"] == "wifi"
        }
        assertTrue(wifiStep.needsConfirmation)
        assertTrue(
            bachao.steps.any {
                it.args["kind"] == "battery_saver"
            }
        )
    }

    @Test
    fun `receipt json keeps exact status and contract mapping`() {
        val session = OrchestratorSession(goal())
        val receipt = session.finish(
            ReceiptStatus.ALREADY_IN_DESIRED_STATE,
            "Wi-Fi already on"
        )
        val json = receipt.toJson()
        assertTrue(json.contains("\"receiptStatus\":" +
            "\"ALREADY_IN_DESIRED_STATE\""))
        assertTrue(json.contains("\"status\":" +
            "\"VERIFIED_SUCCESS\""))

        val confirm = OrchestratorSession(goal()).finish(
            ReceiptStatus.NEEDS_USER_CONFIRMATION, "Confirm?"
        )
        assertTrue(confirm.confirmationRequired)
        assertTrue(
            confirm.toJson().contains(
                "\"confirmationRequired\":true"
            )
        )
        assertFalse(confirm.status.isSuccess)
    }
}
