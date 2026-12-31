package com.shadow.agent.safety

import com.shadow.agent.accessibility.AgentLogic
import com.shadow.agent.accessibility.UiElement
import com.shadow.agent.superassistant.SuperAssistantLogic

/**
 * Deterministic safety check that runs before every agent action.
 *
 * The rules are plain pattern matching on the planned action, the target
 * element's label and the foreground package. No model output can talk
 * its way past this gate: password and OTP/PIN entry, factory reset,
 * device-admin activation and disabling Shadow's own protection are
 * always [RiskLevel.BLOCKED]; payments, destructive actions, external
 * sending and permission grants need the user's explicit confirmation.
 */
class SafetyGate {

    fun evaluate(
        action: PlannedAction,
        target: UiElement?,
        packageName: String,
        screenText: String = "",
        strictMode: Boolean = true
    ): SafetyVerdict {
        val targetLabel = listOfNotNull(
            target?.text?.takeIf { it.isNotBlank() },
            target?.contentDesc?.takeIf { it.isNotBlank() }
        ).joinToString(" ")
        val haystack = normalize(
            "$targetLabel ${action.text} $packageName"
        )
        val screen = normalize(screenText)

        // ---- BLOCKED -------------------------------------------------
        if (target?.isPassword == true) {
            return SafetyVerdict(
                RiskLevel.BLOCKED,
                "Nova never touches password fields"
            )
        }
        if (containsAny(haystack, BLOCKED_PHRASES) ||
            containsAny(screen, BLOCKED_SCREEN_PHRASES)
        ) {
            return SafetyVerdict(
                RiskLevel.BLOCKED,
                "This action is blocked for your safety"
            )
        }
        if (action.type == AgentActionType.TYPE &&
            (containsAny(haystack, CODE_ENTRY_PHRASES) ||
                containsAny(screen, CODE_ENTRY_PHRASES))
        ) {
            return SafetyVerdict(
                RiskLevel.BLOCKED,
                "Nova never enters OTP or PIN codes"
            )
        }
        if (packageName == SHADOW_PACKAGE &&
            containsAny(haystack, SELF_DISABLE_PHRASES)
        ) {
            return SafetyVerdict(
                RiskLevel.BLOCKED,
                "Nova's safety protection cannot be disabled by the agent"
            )
        }

        // Payment-package hard stop (v1.5.22): EVERY path that
        // evaluates here — precise tap_element, type, long
        // press, swipe/scroll inside a banking/UPI/payment app
        // — is blocked, not just blind gestures. Checkout and
        // payment are the user's own hands; only leaving the
        // app (BACK/HOME) and opening it (CONFIRM below) pass.
        if (AgentLogic.isPaymentPackage(packageName) &&
            action.type in PAYMENT_BLOCKED_ACTIONS
        ) {
            return SafetyVerdict(
                RiskLevel.BLOCKED,
                "Nova never taps or types inside banking, UPI " +
                    "or payment apps — payment khud karo"
            )
        }

        // ---- Remote rules (AdminSync, signed) -----------------------
        // Additive only: a synced rule can escalate to BLOCKED /
        // CONFIRM_REQUIRED, never downgrade a built-in verdict and
        // never disable this gate (remote safetyEnabled is ignored
        // by AdminSyncLogic on purpose).
        remoteVerdict(haystack, screen, packageName)?.let { remote ->
            if (remote.level == RiskLevel.BLOCKED) return remote
            // CONFIRM from a remote rule: same outcome as the
            // built-in confirm checks below, return it now.
            return remote
        }

        // ---- CONFIRM_REQUIRED ----------------------------------------
        if (containsAny(haystack, PAYMENT_PHRASES)) {
            return SafetyVerdict(
                RiskLevel.CONFIRM_REQUIRED,
                "This looks like a payment or purchase"
            )
        }
        if (containsAny(haystack, DESTRUCTIVE_PHRASES)) {
            return SafetyVerdict(
                RiskLevel.CONFIRM_REQUIRED,
                "This action deletes or removes something"
            )
        }
        if (strictMode && containsAny(haystack, SENDING_PHRASES)) {
            return SafetyVerdict(
                RiskLevel.CONFIRM_REQUIRED,
                "This sends something to another person"
            )
        }
        if (strictMode && containsAny(haystack, PERMISSION_PHRASES)) {
            return SafetyVerdict(
                RiskLevel.CONFIRM_REQUIRED,
                "This grants a system permission"
            )
        }
        if (action.type == AgentActionType.OPEN_APP &&
            containsAny(normalize(action.text), PAYMENT_APP_NAMES)
        ) {
            return SafetyVerdict(
                RiskLevel.CONFIRM_REQUIRED,
                "Opening a payment app needs your confirmation"
            )
        }

        // ---- SAFE ------------------------------------------------------
        return SafetyVerdict(RiskLevel.SAFE, "Safe action")
    }

    // ---- Additive hard-block helpers (v1.5.16) -------------------
    // evaluate() above is unchanged. These guard the paths that
    // have no confirmation card to fall back on: blind gesture /
    // coordinate taps, text injection, and screen vision. A
    // non-null return is a hard block: the action must not run.

    /**
     * Hard block for a tap whose exact target is known only by
     * label/point (gesture tier, tap_coordinates): password
     * field, OTP/PIN/CVV/UPI-PIN target, factory-reset /
     * device-admin target or screen, and — when
     * [includePaymentPackage] — any banking/UPI/payment app in
     * the foreground (a blind gesture there is never allowed;
     * precise ACTION_CLICK on a resolved, gate-evaluated node is
     * a different path). [includePaymentLabel] additionally
     * blocks pay/upi/transfer-style labels, for coordinate taps
     * where no confirmation flow exists for the actual button
     * under the point. Code-entry phrases are matched on the
     * target label, not the whole screen, so unrelated targets
     * on an OTP screen stay tappable by precise ACTION_CLICK;
     * only the blind gesture/coordinate tap on an OTP/PIN-style
     * target is refused. Typing and vision use the stricter
     * helpers below.
     */
    fun hardBlockReason(
        packageName: String,
        targetLabel: String,
        targetIsPassword: Boolean,
        screenText: String = "",
        includePaymentPackage: Boolean = true,
        includePaymentLabel: Boolean = false
    ): String? {
        if (targetIsPassword) {
            return "Nova never touches password fields"
        }
        val label = normalize(targetLabel)
        if (containsAny(label, BLOCKED_PHRASES) ||
            containsAny(normalize(screenText), BLOCKED_SCREEN_PHRASES)
        ) {
            return "This action is blocked for your safety"
        }
        if (containsAny(label, CODE_ENTRY_PHRASES)) {
            return "Nova never enters OTP or PIN codes"
        }
        remoteVerdict(label, normalize(screenText), packageName)
            ?.takeIf { it.level == RiskLevel.BLOCKED }
            ?.let { return it.reason }
        if (includePaymentPackage &&
            AgentLogic.isPaymentPackage(packageName)
        ) {
            return "Nova never taps inside banking, UPI or " +
                "payment apps"
        }
        if (includePaymentLabel &&
            containsAny(label, PAYMENT_PHRASES)
        ) {
            return "This looks like a payment or purchase"
        }
        return null
    }

    /**
     * Hard block for text injection: password field, or an
     * OTP/PIN/CVV/UPI-PIN field/screen (matched on the field
     * label AND the screen, mirroring evaluate()'s TYPE rule),
     * or a factory-reset/device-admin screen, or any typing
     * inside a banking/UPI/payment app (v1.5.22 hard stop).
     */
    fun typeBlockReason(
        packageName: String,
        targetLabel: String,
        targetIsPassword: Boolean,
        screenText: String = ""
    ): String? {
        if (targetIsPassword) {
            return "Nova never touches password fields"
        }
        val label = normalize(targetLabel)
        val screen = normalize(screenText)
        if (containsAny(label, BLOCKED_PHRASES) ||
            containsAny(screen, BLOCKED_SCREEN_PHRASES)
        ) {
            return "This action is blocked for your safety"
        }
        if (containsAny(label, CODE_ENTRY_PHRASES) ||
            containsAny(screen, CODE_ENTRY_PHRASES)
        ) {
            return "Nova never enters OTP or PIN codes"
        }
        if (AgentLogic.isPaymentPackage(packageName)) {
            return "Nova never types inside banking, UPI or " +
                "payment apps"
        }
        return null
    }

    /**
     * Hard block for screen vision (see_screen / OCR screenshot):
     * banking/UPI/payment app in the foreground, a focused
     * password field, or a focused OTP/PIN-style editable.
     * Mirrors AgentLogic.screenshotBlocked so the executor-side
     * guard and the tool-side guard can never disagree.
     */
    fun visionBlockReason(
        packageName: String,
        focusedIsPassword: Boolean,
        focusedSensitiveLabel: Boolean
    ): String? = when {
        AgentLogic.isPaymentPackage(packageName) ->
            "Nova never screenshots banking, UPI or payment apps"
        focusedIsPassword || focusedSensitiveLabel ->
            "Nova never screenshots password or OTP fields"
        else -> null
    }

    /**
     * Hard block for draft-compose text (v1.5.18 prepare_email /
     * create_calendar_event): a draft must never carry a
     * password, OTP/PIN/CVV/UPI-PIN code or factory-reset /
     * device-admin instruction out of the phone, even though
     * composing itself is draft-only and the user taps send /
     * save themselves. Null = draft text may be composed.
     */
    fun draftBlockReason(text: String): String? {
        val normalized = normalize(text)
        return when {
            containsAny(normalized, BLOCKED_PHRASES) ->
                "This action is blocked for your safety"
            containsAny(normalized, CODE_ENTRY_PHRASES) ||
                containsAny(
                    normalized,
                    listOf("password", "upi pin", "pin code")
                ) ->
                "Nova never sends or saves OTP, PIN or " +
                    "password text"
            else -> null
        }
    }

    /** Verdict from synced remote rules, or null when none match. */
    private fun remoteVerdict(
        haystack: String,
        screen: String,
        packageName: String
    ): SafetyVerdict? {
        val rules = remoteRules
        if (rules.isEmpty()) return null
        var confirm: SafetyVerdict? = null
        for (rule in rules) {
            val matched = when (rule.matchType) {
                "PACKAGE_NAME" ->
                    packageName.equals(rule.pattern, ignoreCase = true)
                "REGEX" -> rule.compiledRegex?.let { regex ->
                    regex.containsMatchIn(
                        (haystack + screen).take(2000)
                    )
                } ?: false
                else -> { // KEYWORD phrase match
                    val phrase = normalize(rule.pattern).trim()
                    phrase.isNotEmpty() &&
                        (haystack.contains(" $phrase ") ||
                            screen.contains(" $phrase "))
                }
            }
            if (!matched) continue
            val verdict = SafetyVerdict(
                level = if (rule.riskLevel == "BLOCKED") {
                    RiskLevel.BLOCKED
                } else {
                    RiskLevel.CONFIRM_REQUIRED
                },
                reason = "Remote safety rule: " +
                    rule.name.ifBlank { rule.pattern.take(60) }
            )
            if (verdict.level == RiskLevel.BLOCKED) return verdict
            if (confirm == null) confirm = verdict
        }
        return confirm
    }

    private fun normalize(value: String): String =
        " " + value.lowercase()
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim() + " "

    private fun containsAny(haystack: String, phrases: List<String>): Boolean =
        phrases.any { phrase -> haystack.contains(" $phrase ") }

    companion object {
        private const val SHADOW_PACKAGE = "com.shadow.agent"

        /** Actions hard-blocked inside payment packages. */
        private val PAYMENT_BLOCKED_ACTIONS = setOf(
            AgentActionType.TAP,
            AgentActionType.LONG_PRESS,
            AgentActionType.TYPE,
            AgentActionType.SWIPE,
            AgentActionType.SCROLL
        )

        /** One signed remote safety rule (AdminSync). */
        data class RemoteSafetyRule(
            val name: String,
            val riskLevel: String,
            val matchType: String,
            val pattern: String,
            val priority: Int = 0,
            val compiledRegex: Regex? = null
        )

        @Volatile
        private var remoteRules: List<RemoteSafetyRule> = emptyList()

        /** Count of currently applied remote rules (diagnostics). */
        val remoteRuleCount: Int get() = remoteRules.size

        /**
         * Replaces remote rules with a freshly signature-verified
         * set. Sanitizes: caps count/pattern length, drops blank
         * patterns and invalid regexes, keeps priority order.
         * Rules only ever escalate; an empty set restores pure
         * built-in behaviour.
         */
        fun applyRemoteRules(rules: List<RemoteSafetyRule>) {
            remoteRules = rules
                .filter {
                    it.pattern.isNotBlank() &&
                        it.pattern.length <= 200
                }
                .sortedByDescending { it.priority }
                .take(200)
                .mapNotNull { rule ->
                    if (rule.matchType == "REGEX") {
                        val compiled = runCatching {
                            Regex(
                                rule.pattern,
                                RegexOption.IGNORE_CASE
                            )
                        }.getOrNull() ?: return@mapNotNull null
                        rule.copy(compiledRegex = compiled)
                    } else {
                        rule
                    }
                }
        }

        /**
         * Redacts sensitive values from [text] before it leaves the
         * app. Mandatory before any notes export or share: OTP/PIN/CVV
         * codes, card and account numbers, UPI ids, IFSC codes,
         * banking amounts and passwords are handled by
         * [SuperAssistantLogic.redactNotificationText]; API keys
         * (Gemini/Google, OpenAI-style and labelled `api_key:` values)
         * are redacted here on top. Every match becomes `[REDACTED]`.
         */
        fun redactSensitiveText(text: String): String {
            var out = text
            // Gemini / Google API keys: AIza...
            out = Regex("""AIza[0-9A-Za-z_\-]{10,}""")
                .replace(out, SuperAssistantLogic.REDACTED)
            // OpenAI-style keys: sk-...
            out = Regex("""sk-[A-Za-z0-9_\-]{16,}""")
                .replace(out, SuperAssistantLogic.REDACTED)
            // GitHub tokens: ghp_/gho_/ghu_/ghs_/ghr_ + PAT.
            out = Regex("""gh[pousr]_[A-Za-z0-9]{20,}""")
                .replace(out, SuperAssistantLogic.REDACTED)
            out = Regex("""github_pat_[A-Za-z0-9_]{20,}""")
                .replace(out, SuperAssistantLogic.REDACTED)
            // JWTs: three base64url segments, header starts eyJ.
            out = Regex(
                """eyJ[A-Za-z0-9_\-]{8,}\.""" +
                    """[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}"""
            ).replace(out, SuperAssistantLogic.REDACTED)
            // Bearer tokens.
            out = Regex("""(?i)(bearer\s+)[A-Za-z0-9._\-]{12,}""")
                .replace(out) { m ->
                    "${m.groupValues[1]}" +
                        SuperAssistantLogic.REDACTED
                }
            // Slack / AWS style tokens.
            out = Regex("""xox[baprs]-[A-Za-z0-9\-]{10,}""")
                .replace(out, SuperAssistantLogic.REDACTED)
            out = Regex("""AKIA[A-Z0-9]{16}""")
                .replace(out, SuperAssistantLogic.REDACTED)
            // Labelled keys: api_key: <value>, API-Key = <value>, ...
            out = Regex("""(?i)(api[ _\-]?key\s*[:=]\s*)\S+""")
                .replace(out) { m ->
                    "${m.groupValues[1]}${SuperAssistantLogic.REDACTED}"
                }
            return SuperAssistantLogic.redactNotificationText(out)
        }

        private val BLOCKED_PHRASES = listOf(
            "factory reset",
            "erase all data",
            "erase all",
            "reset phone",
            "device admin",
            "device administrator",
            "activate device admin",
            "format phone",
            "wipe data"
        )
        private val BLOCKED_SCREEN_PHRASES = listOf(
            "factory reset",
            "erase all data",
            "device admin"
        )
        private val CODE_ENTRY_PHRASES = listOf(
            "otp",
            "one time password",
            "enter pin",
            "upi pin",
            "mpin",
            "cvv",
            "verification code"
        )
        private val SELF_DISABLE_PHRASES = listOf(
            "disable safety",
            "turn off safety",
            "safety strict mode",
            "disable shadow",
            "disable nova",
            "stop protection"
        )
        private val PAYMENT_PHRASES = listOf(
            "pay",
            "upi",
            "transfer",
            "buy now",
            "checkout",
            "place order",
            "send money",
            "pay now",
            "make payment",
            "recharge",
            "book now"
        )
        private val DESTRUCTIVE_PHRASES = listOf(
            "delete",
            "uninstall",
            "remove",
            "clear data",
            "clear storage",
            "format",
            "discard",
            "empty trash"
        )
        private val SENDING_PHRASES = listOf(
            "send",
            "post",
            "publish",
            "call",
            "share",
            "reply"
        )
        private val PERMISSION_PHRASES = listOf(
            "allow",
            "grant",
            "allow all the time",
            "while using the app"
        )
        private val PAYMENT_APP_NAMES = listOf(
            "paytm",
            "phonepe",
            "google pay",
            "gpay",
            "bhim",
            "amazon pay"
        )
    }
}
