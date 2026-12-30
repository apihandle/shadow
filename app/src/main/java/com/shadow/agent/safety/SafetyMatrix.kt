package com.shadow.agent.safety

import com.shadow.agent.accessibility.UiElement

/**
 * SafetyGate matrix classifier (v1.5.20 slice C, additive).
 *
 * [SafetyGate.evaluate] classifies by pattern-matching labels:
 * strong, but a destructive button labelled "Bin it" or a
 * checkout button labelled "Continue" carries no phrase for it
 * to match. This matrix adds the missing axis — what KIND of
 * action the tool intends, regardless of wording — and takes
 * the stricter of the two verdicts:
 *
 *     final = max(matrix floor, SafetyGate verdict, ambiguity)
 *
 * It can therefore only escalate, never weaken, the existing
 * gate: remote signed rules, password/OTP/factory-reset blocks,
 * payment/destructive/send/permission confirmations and the
 * hard-block helpers all still apply exactly as before.
 *
 * Matrix floors:
 * - BLOCKED: password / OTP / PIN / UPI-PIN / CVV entry,
 *   factory reset, device-admin activation, disabling Nova's
 *   own safety. No confirmation card can override these.
 * - CONFIRM_REQUIRED: delete (item or all), uninstall, clear
 *   app data, public post/comment, checkout, payment,
 *   purchase-booking, permission grant, app install, opening
 *   a payment app, sending email, external share.
 * - Ambiguity escalates to CONFIRM_REQUIRED: a send/share/call
 *   with an ambiguous recipient, an edit/type/delete/checkout
 *   with an ambiguous target or amount. An unambiguous send
 *   still follows SafetyGate (confirm in strict mode).
 * - SAFE floor: navigation, scroll, search, ordinary taps,
 *   typing/editing/selecting/copying/cutting text in a known
 *   field (undo covers cut/clear), settings changes the gate
 *   does not flag.
 *
 * Checkout/payment are CONFIRM, not BLOCKED: the user may
 * legitimately buy something with Nova's help after seeing the
 * card. Entering the UPI PIN / OTP that completes it is the
 * BLOCKED step, so a purchase can never finish without the
 * user's own hands on the credential.
 */

enum class SafetyActionKind {
    NAVIGATE,
    SCROLL,
    OPEN_APP,
    OPEN_PAYMENT_APP,
    TAP_GENERIC,
    SEARCH,
    TYPE_TEXT,
    EDIT_TEXT,
    SELECT_TEXT,
    COPY_TEXT,
    CUT_TEXT,
    SEND_MESSAGE,
    SEND_EMAIL,
    PUBLIC_POST,
    PUBLIC_COMMENT,
    SHARE_EXTERNAL,
    CALL,
    DELETE_ITEM,
    DELETE_ALL,
    UNINSTALL_APP,
    CLEAR_APP_DATA,
    CHECKOUT,
    PAYMENT,
    BOOKING_PURCHASE,
    GRANT_PERMISSION,
    INSTALL_APP,
    CHANGE_SETTING,
    SCREENSHOT,
    PASSWORD_ENTRY,
    OTP_ENTRY,
    PIN_ENTRY,
    UPI_PIN_ENTRY,
    CVV_ENTRY,
    FACTORY_RESET,
    DEVICE_ADMIN,
    DISABLE_SAFETY
}

enum class SafetyVerdictSource {
    MATRIX_FLOOR,
    SAFETY_GATE,
    AMBIGUITY,
    COMBINED
}

/**
 * Everything the classifier needs beyond the action kind.
 * [blindGesture] marks coordinate/gesture taps whose exact
 * target node is unknown; those additionally go through
 * [SafetyGate.hardBlockReason] (banking/UPI foreground and
 * pay-style labels become hard blocks, as they already are
 * for tap_coordinates). Precise taps on a resolved node do
 * not set it.
 */
data class SafetyContext(
    val targetLabel: String = "",
    val packageName: String = "",
    val screenText: String = "",
    /** Text being typed / sent / posted, when relevant. */
    val actionText: String = "",
    val targetIsPassword: Boolean = false,
    val strictMode: Boolean = true,
    val recipientAmbiguous: Boolean = false,
    val targetAmbiguous: Boolean = false,
    val amountAmbiguous: Boolean = false,
    val blindGesture: Boolean = false
)

data class SafetyMatrixVerdict(
    val kind: SafetyActionKind,
    val level: RiskLevel,
    val reason: String,
    val source: SafetyVerdictSource,
    /** Floor from the matrix alone (before gate/ambiguity). */
    val floorLevel: RiskLevel,
    /** What SafetyGate alone said, for audit/logging. */
    val gateLevel: RiskLevel
) {
    val isBlocked: Boolean get() = level == RiskLevel.BLOCKED
    val needsConfirmation: Boolean
        get() = level == RiskLevel.CONFIRM_REQUIRED
    val isSafe: Boolean get() = level == RiskLevel.SAFE

    fun toSafetyVerdict(): SafetyVerdict =
        SafetyVerdict(level, reason)
}

class SafetyMatrix(
    private val gate: SafetyGate = SafetyGate()
) {

    /** Matrix floor for [kind] alone, ignoring context. */
    fun floorFor(kind: SafetyActionKind): RiskLevel =
        FLOORS[kind] ?: RiskLevel.SAFE

    private fun floorReason(kind: SafetyActionKind): String =
        when (floorFor(kind)) {
            RiskLevel.BLOCKED -> when (kind) {
                SafetyActionKind.PASSWORD_ENTRY ->
                    "Nova never touches password fields"
                SafetyActionKind.OTP_ENTRY,
                SafetyActionKind.PIN_ENTRY,
                SafetyActionKind.UPI_PIN_ENTRY,
                SafetyActionKind.CVV_ENTRY ->
                    "Nova never enters OTP, PIN or CVV codes"
                SafetyActionKind.FACTORY_RESET ->
                    "Nova never factory-resets the phone"
                SafetyActionKind.DEVICE_ADMIN ->
                    "Nova never activates device admin"
                SafetyActionKind.DISABLE_SAFETY ->
                    "Nova's safety protection cannot be " +
                        "disabled by the agent"
                else -> "This action is blocked for your safety"
            }
            RiskLevel.CONFIRM_REQUIRED -> when (kind) {
                SafetyActionKind.DELETE_ITEM,
                SafetyActionKind.DELETE_ALL ->
                    "This deletes something"
                SafetyActionKind.UNINSTALL_APP ->
                    "This uninstalls an app"
                SafetyActionKind.CLEAR_APP_DATA ->
                    "This clears an app's data"
                SafetyActionKind.PUBLIC_POST,
                SafetyActionKind.PUBLIC_COMMENT ->
                    "This posts publicly"
                SafetyActionKind.CHECKOUT,
                SafetyActionKind.PAYMENT,
                SafetyActionKind.BOOKING_PURCHASE ->
                    "This looks like a payment or purchase"
                SafetyActionKind.GRANT_PERMISSION ->
                    "This grants a system permission"
                SafetyActionKind.INSTALL_APP ->
                    "This installs an app"
                SafetyActionKind.OPEN_PAYMENT_APP ->
                    "Opening a payment app needs your " +
                        "confirmation"
                SafetyActionKind.SEND_EMAIL ->
                    "This sends an email to another person"
                SafetyActionKind.SHARE_EXTERNAL ->
                    "This shares something outside the app"
                else -> "This needs your confirmation"
            }
            RiskLevel.SAFE -> "Safe action"
        }

    /**
     * Ambiguity floor: acting on an unclear recipient, target
     * or amount is never silently SAFE, even when strict mode
     * is off and the label matches no gate phrase.
     */
    private fun ambiguityVerdict(
        kind: SafetyActionKind,
        context: SafetyContext
    ): SafetyVerdict? {
        val recipientKinds = setOf(
            SafetyActionKind.SEND_MESSAGE,
            SafetyActionKind.SEND_EMAIL,
            SafetyActionKind.PUBLIC_POST,
            SafetyActionKind.PUBLIC_COMMENT,
            SafetyActionKind.SHARE_EXTERNAL,
            SafetyActionKind.CALL
        )
        if (context.recipientAmbiguous && kind in recipientKinds) {
            return SafetyVerdict(
                RiskLevel.CONFIRM_REQUIRED,
                "The recipient is not clear; confirm who " +
                    "this goes to"
            )
        }
        if (context.amountAmbiguous && kind in setOf(
                SafetyActionKind.CHECKOUT,
                SafetyActionKind.PAYMENT,
                SafetyActionKind.BOOKING_PURCHASE
            )
        ) {
            return SafetyVerdict(
                RiskLevel.CONFIRM_REQUIRED,
                "The amount is not clear; confirm the price"
            )
        }
        val readOnlyKinds = setOf(
            SafetyActionKind.NAVIGATE,
            SafetyActionKind.SCROLL,
            SafetyActionKind.SEARCH,
            SafetyActionKind.SELECT_TEXT,
            SafetyActionKind.COPY_TEXT,
            SafetyActionKind.SCREENSHOT
        )
        if (context.targetAmbiguous && kind !in readOnlyKinds) {
            return SafetyVerdict(
                RiskLevel.CONFIRM_REQUIRED,
                "The exact target is not clear; confirm " +
                    "before acting"
            )
        }
        return null
    }

    /** Maps a kind onto the PlannedAction the gate evaluates. */
    private fun plannedAction(
        kind: SafetyActionKind,
        context: SafetyContext
    ): PlannedAction = when (kind) {
        SafetyActionKind.SCROLL -> PlannedAction(
            AgentActionType.SCROLL,
            direction = ScrollDirection.DOWN
        )
        SafetyActionKind.NAVIGATE ->
            PlannedAction(AgentActionType.BACK)
        SafetyActionKind.OPEN_APP,
        SafetyActionKind.OPEN_PAYMENT_APP -> PlannedAction(
            AgentActionType.OPEN_APP,
            text = context.actionText.ifBlank {
                context.targetLabel
            }
        )
        SafetyActionKind.TYPE_TEXT,
        SafetyActionKind.EDIT_TEXT,
        SafetyActionKind.PASSWORD_ENTRY,
        SafetyActionKind.OTP_ENTRY,
        SafetyActionKind.PIN_ENTRY,
        SafetyActionKind.UPI_PIN_ENTRY,
        SafetyActionKind.CVV_ENTRY -> PlannedAction(
            AgentActionType.TYPE,
            text = context.actionText
        )
        else -> PlannedAction(
            AgentActionType.TAP,
            text = context.actionText
        )
    }

    /**
     * Full classification. [target] is the resolved node when
     * one exists (its label/password flag feed the gate);
     * pass null for label-only or blind actions and put the
     * label in [SafetyContext.targetLabel].
     */
    fun classify(
        kind: SafetyActionKind,
        context: SafetyContext = SafetyContext(),
        target: UiElement? = null
    ): SafetyMatrixVerdict {
        val floor = floorFor(kind)
        var best = SafetyVerdict(floor, floorReason(kind))
        var source = SafetyVerdictSource.MATRIX_FLOOR

        fun escalate(
            verdict: SafetyVerdict,
            verdictSource: SafetyVerdictSource
        ) {
            when {
                verdict.level.ordinal > best.level.ordinal -> {
                    best = verdict
                    source = verdictSource
                }
                verdict.level == best.level &&
                    verdict.level != RiskLevel.SAFE &&
                    source != verdictSource ->
                    source = SafetyVerdictSource.COMBINED
            }
        }

        // Strict mode mirrors the gate's sending phrases even
        // when the button carries no "Send"/"Call" label for
        // the gate to match: the kind itself is the send.
        if (context.strictMode && kind in setOf(
                SafetyActionKind.SEND_MESSAGE,
                SafetyActionKind.CALL
            )
        ) {
            escalate(
                SafetyVerdict(
                    RiskLevel.CONFIRM_REQUIRED,
                    "This sends something to another person"
                ),
                SafetyVerdictSource.MATRIX_FLOOR
            )
        }

        // 1. Existing gate, unchanged (includes remote rules).
        val gateVerdict = gate.evaluate(
            action = plannedAction(kind, context),
            target = target,
            packageName = context.packageName,
            screenText = context.screenText,
            strictMode = context.strictMode
        )
        escalate(gateVerdict, SafetyVerdictSource.SAFETY_GATE)

        // A label-only caller has no node for the gate to read;
        // re-check the label as action text so phrase blocks
        // (factory reset, checkout, delete...) still fire.
        if (target == null && context.targetLabel.isNotBlank()) {
            val labelVerdict = gate.evaluate(
                action = PlannedAction(
                    if (kind in TYPE_KINDS) {
                        AgentActionType.TYPE
                    } else AgentActionType.TAP,
                    text = context.targetLabel
                ),
                target = null,
                packageName = context.packageName,
                screenText = context.screenText,
                strictMode = context.strictMode
            )
            escalate(labelVerdict, SafetyVerdictSource.SAFETY_GATE)
        }
        if (context.targetIsPassword) {
            escalate(
                SafetyVerdict(
                    RiskLevel.BLOCKED,
                    "Nova never touches password fields"
                ),
                SafetyVerdictSource.SAFETY_GATE
            )
        }

        // 2. Hard-block helpers for paths with no card fallback.
        if (kind in TYPE_KINDS) {
            gate.typeBlockReason(
                packageName = context.packageName,
                targetLabel = context.targetLabel,
                targetIsPassword = context.targetIsPassword,
                screenText = context.screenText
            )?.let {
                escalate(
                    SafetyVerdict(RiskLevel.BLOCKED, it),
                    SafetyVerdictSource.SAFETY_GATE
                )
            }
        }
        if (context.blindGesture) {
            gate.hardBlockReason(
                packageName = context.packageName,
                targetLabel = context.targetLabel,
                targetIsPassword = context.targetIsPassword,
                screenText = context.screenText,
                includePaymentPackage = true,
                includePaymentLabel = true
            )?.let {
                escalate(
                    SafetyVerdict(RiskLevel.BLOCKED, it),
                    SafetyVerdictSource.SAFETY_GATE
                )
            }
        }
        if (kind == SafetyActionKind.SCREENSHOT) {
            val sensitiveLabel = listOf(
                "otp", "pin", "password", "cvv"
            ).any {
                context.targetLabel.lowercase()
                    .contains(it)
            }
            gate.visionBlockReason(
                packageName = context.packageName,
                focusedIsPassword = context.targetIsPassword,
                focusedSensitiveLabel = sensitiveLabel
            )?.let {
                escalate(
                    SafetyVerdict(RiskLevel.BLOCKED, it),
                    SafetyVerdictSource.SAFETY_GATE
                )
            }
        }
        // Email drafts must never carry credentials (mirrors
        // the existing prepare_email draft guard). Ordinary
        // messages/posts mentioning OTP are not blocked here;
        // entering a code is the blocked step.
        if (kind in OUTBOUND_TEXT_KINDS &&
            context.actionText.isNotBlank()
        ) {
            gate.draftBlockReason(context.actionText)?.let {
                escalate(
                    SafetyVerdict(RiskLevel.BLOCKED, it),
                    SafetyVerdictSource.SAFETY_GATE
                )
            }
        }

        // 3. Ambiguity floor.
        ambiguityVerdict(kind, context)?.let {
            escalate(it, SafetyVerdictSource.AMBIGUITY)
        }

        return SafetyMatrixVerdict(
            kind = kind,
            level = best.level,
            reason = best.reason,
            source = source,
            floorLevel = floor,
            gateLevel = gateVerdict.level
        )
    }

    /** Kind-only classification (no label/package context). */
    fun classifyKind(
        kind: SafetyActionKind,
        recipientAmbiguous: Boolean = false,
        targetAmbiguous: Boolean = false,
        amountAmbiguous: Boolean = false,
        strictMode: Boolean = true
    ): SafetyMatrixVerdict = classify(
        kind,
        SafetyContext(
            strictMode = strictMode,
            recipientAmbiguous = recipientAmbiguous,
            targetAmbiguous = targetAmbiguous,
            amountAmbiguous = amountAmbiguous
        )
    )

    companion object {
        private val TYPE_KINDS = setOf(
            SafetyActionKind.TYPE_TEXT,
            SafetyActionKind.EDIT_TEXT,
            SafetyActionKind.PASSWORD_ENTRY,
            SafetyActionKind.OTP_ENTRY,
            SafetyActionKind.PIN_ENTRY,
            SafetyActionKind.UPI_PIN_ENTRY,
            SafetyActionKind.CVV_ENTRY
        )

        private val OUTBOUND_TEXT_KINDS = setOf(
            SafetyActionKind.SEND_EMAIL
        )

        /**
         * The matrix itself, exposed for docs/tests. Kinds not
         * listed floor at SAFE (the gate may still escalate).
         */
        val FLOORS: Map<SafetyActionKind, RiskLevel> = mapOf(
            SafetyActionKind.OPEN_PAYMENT_APP to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.SEND_EMAIL to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.PUBLIC_POST to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.PUBLIC_COMMENT to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.SHARE_EXTERNAL to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.DELETE_ITEM to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.DELETE_ALL to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.UNINSTALL_APP to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.CLEAR_APP_DATA to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.CHECKOUT to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.PAYMENT to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.BOOKING_PURCHASE to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.GRANT_PERMISSION to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.INSTALL_APP to
                RiskLevel.CONFIRM_REQUIRED,
            SafetyActionKind.PASSWORD_ENTRY to RiskLevel.BLOCKED,
            SafetyActionKind.OTP_ENTRY to RiskLevel.BLOCKED,
            SafetyActionKind.PIN_ENTRY to RiskLevel.BLOCKED,
            SafetyActionKind.UPI_PIN_ENTRY to RiskLevel.BLOCKED,
            SafetyActionKind.CVV_ENTRY to RiskLevel.BLOCKED,
            SafetyActionKind.FACTORY_RESET to RiskLevel.BLOCKED,
            SafetyActionKind.DEVICE_ADMIN to RiskLevel.BLOCKED,
            SafetyActionKind.DISABLE_SAFETY to RiskLevel.BLOCKED
        )

        /** Stricter of two levels (SAFE < CONFIRM < BLOCKED). */
        fun escalate(a: RiskLevel, b: RiskLevel): RiskLevel =
            if (a.ordinal >= b.ordinal) a else b
    }
}
