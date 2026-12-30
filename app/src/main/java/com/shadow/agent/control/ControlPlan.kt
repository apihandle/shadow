package com.shadow.agent.control

import com.shadow.agent.accessibility.ReliabilityLogic

/**
 * Shared pure plan types for the v1.5.20 slice-B controllers
 * (contacts/comms, notifications, social, browser, everyday apps).
 *
 * A plan is data only: it never touches Android. The parent
 * integration (ToolExecutor) executes steps through the existing
 * accessibility / intent machinery, honouring [ActionPlan.blockedReason]
 * (hard stop, execute nothing), [ActionPlan.requiresConfirmation]
 * (ask the user first) and [ActionPlan.verification] (what must be
 * observed on screen before the tool may report success).
 */
enum class ControlStepKind {
    OPEN_APP,
    OPEN_INTENT,
    TAP_LABEL,
    TYPE_TEXT,
    PRESS_ENTER,
    SCROLL,
    WAIT_FOR,
    VERIFY,
    READ_SCREEN,
    SYSTEM_ACTION,
    STOP
}

/**
 * One planned step. [target] is a package, label, URL or field hint
 * depending on [kind]; [text] carries typed text (already checked by
 * the producing logic — never a password/OTP, see browser/social
 * guards). [intent] is set only for [ControlStepKind.OPEN_INTENT].
 */
data class ControlStep(
    val kind: ControlStepKind,
    val label: String,
    val target: String = "",
    val text: String = "",
    val intent: ReliabilityLogic.IntentSpec? = null
)

/**
 * Result of planning one user request.
 *
 * Invariants enforced by producers and asserted in tests:
 * - blocked plan  -> [steps] is empty or a single STOP step, and
 *   [blockedReason] is a user-facing explanation;
 * - ambiguous plan -> [requiresConfirmation] is true and [choices]
 *   lists the options the user must pick from (name + last-4 etc.);
 * - otherwise [steps] is the ordered work and [verification]
 *   describes the post-condition to check before claiming success.
 */
data class ActionPlan(
    val steps: List<ControlStep> = emptyList(),
    val blockedReason: String? = null,
    val requiresConfirmation: Boolean = false,
    val choices: List<String> = emptyList(),
    val verification: String = "",
    val summary: String = ""
) {
    val isBlocked: Boolean get() = blockedReason != null
    val isExecutable: Boolean
        get() = blockedReason == null && !requiresConfirmation &&
            steps.isNotEmpty()

    companion object {
        fun blocked(reason: String, summary: String = ""): ActionPlan =
            ActionPlan(
                steps = listOf(
                    ControlStep(ControlStepKind.STOP, reason)
                ),
                blockedReason = reason,
                summary = summary
            )

        fun needsChoice(
            question: String,
            choices: List<String>
        ): ActionPlan = ActionPlan(
            steps = listOf(
                ControlStep(ControlStepKind.STOP, question)
            ),
            requiresConfirmation = true,
            choices = choices,
            summary = question
        )

        fun of(
            steps: List<ControlStep>,
            verification: String,
            summary: String = "",
            requiresConfirmation: Boolean = false
        ): ActionPlan = ActionPlan(
            steps = steps,
            requiresConfirmation = requiresConfirmation,
            verification = verification,
            summary = summary
        )
    }
}
