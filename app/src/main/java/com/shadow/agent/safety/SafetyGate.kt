package com.shadow.agent.safety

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

    private fun normalize(value: String): String =
        " " + value.lowercase()
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim() + " "

    private fun containsAny(haystack: String, phrases: List<String>): Boolean =
        phrases.any { phrase -> haystack.contains(" $phrase ") }

    companion object {
        private const val SHADOW_PACKAGE = "com.shadow.agent"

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
