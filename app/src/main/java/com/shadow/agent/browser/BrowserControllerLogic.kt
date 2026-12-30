package com.shadow.agent.browser

import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.control.ActionPlan
import com.shadow.agent.control.ControlStep
import com.shadow.agent.control.ControlStepKind
import com.shadow.agent.superassistant.SuperAssistantLogic
import java.net.URI
import java.net.URLEncoder

/**
 * Browser control logic (v1.5.20 slice B). Pure planning over the
 * user's real browser via accessibility/intents — no WebView, no
 * scraping, no credential handling.
 *
 * Hard guards:
 * - Only http/https URLs open; javascript:, data:, file:, intent:
 *   and credential-bearing URLs (user:pass@host) are blocked.
 * - Password / OTP / PIN / CVV fields are never filled, read or
 *   submitted by Nova — the plan stops and hands over to the user.
 * - Navigation is verified by URL host + page title before any
 *   click/fill step may run ([verifyPage]).
 * - Form fills never include secrets; a fill value that looks
 *   like an OTP/card/password blocks the whole plan.
 */

object BrowserControllerLogic {

    /** Known browser packages, preference order for the parent. */
    val BROWSER_PACKAGES: List<String> = listOf(
        "com.android.chrome",
        "com.chrome.beta",
        "org.mozilla.firefox",
        "com.microsoft.emmx",
        "com.opera.browser",
        "com.brave.browser",
        "com.sec.android.app.sbrowser"
    )

    const val SEARCH_ENGINE = "https://www.google.com/search?q="

    private val BLOCKED_SCHEMES = setOf(
        "javascript", "data", "file", "intent", "content",
        "about", "chrome", "view-source", "blob", "ftp"
    )

    private val DOMAIN_LIKE = Regex(
        """(?i)^(?:[a-z0-9-]+\.)+[a-z]{2,}(?:/[^\s]*)?$"""
    )

    /**
     * Normalise user input into a safe https URL, or null when it
     * is not a plausible/safe address (caller then treats it as a
     * search query via [searchUrl]). Bare domains get https://;
     * plain http is upgraded except for localhost.
     */
    fun normalizeUrl(raw: String): String? {
        val input = raw.trim()
        if (input.isEmpty() || input.contains(' ')) return null
        val scheme = input.substringBefore("://", "")
            .lowercase()
        if (scheme in BLOCKED_SCHEMES) return null
        if (input.lowercase().startsWith("javascript:") ||
            input.lowercase().startsWith("data:") ||
            input.lowercase().startsWith("file:")
        ) {
            return null
        }
        val candidate = when {
            scheme == "https" -> input
            scheme == "http" -> {
                val host = hostOf(input) ?: return null
                if (host == "localhost" ||
                    host.startsWith("127.")
                ) {
                    input
                } else {
                    "https://" + input.substringAfter("://")
                }
            }
            scheme.isNotEmpty() -> return null
            DOMAIN_LIKE.matches(input) -> "https://$input"
            else -> return null
        }
        val uri = runCatching { URI(candidate) }.getOrNull()
            ?: return null
        // Credential-bearing URLs leak secrets into history/logs.
        if (!uri.userInfo.isNullOrEmpty()) return null
        val host = uri.host?.lowercase() ?: return null
        if (!host.contains('.') && host != "localhost") return null
        return candidate
    }

    fun hostOf(url: String): String? =
        runCatching { URI(url.trim()).host?.lowercase() }
            .getOrNull()

    /** Search URL for a free-text query (never a raw URL). */
    fun searchUrl(query: String): String? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        return SEARCH_ENGINE +
            URLEncoder.encode(clean, "UTF-8")
    }

    /**
     * Open plan: a URL opens directly, anything else becomes a
     * web search. Blocked schemes / credential URLs stop here.
     */
    fun openPlan(rawInput: String): ActionPlan {
        val input = rawInput.trim()
        if (input.isEmpty()) {
            return ActionPlan.blocked("Kya kholna hai — URL ya " +
                "search batao.")
        }
        val lower = input.lowercase()
        if (BLOCKED_SCHEMES.any { lower.startsWith("$it:") }) {
            return ActionPlan.blocked(
                "Ye link type browser me nahi kholungi " +
                    "(unsafe scheme)."
            )
        }
        val url = normalizeUrl(input)
        if (url == null && input.contains("://")) {
            return ActionPlan.blocked(
                "Ye URL sahi/safe nahi lag raha — nahi khola."
            )
        }
        val target = url ?: searchUrl(input)
            ?: return ActionPlan.blocked("Search query khaali hai.")
        val isSearch = url == null
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_INTENT,
                    if (isSearch) {
                        "Search the web"
                    } else {
                        "Open ${hostOf(target)}"
                    },
                    target = target,
                    intent = ReliabilityLogic.IntentSpec(
                        action = "android.intent.action.VIEW",
                        uri = target
                    )
                ),
                ControlStep(
                    ControlStepKind.WAIT_FOR,
                    "Wait for page load",
                    target = "page_load"
                ),
                ControlStep(
                    ControlStepKind.VERIFY,
                    "Verify URL/title",
                    target = target
                )
            ),
            verification = "Address bar host = " +
                "${hostOf(target)} aur page title load hua hai.",
            summary = if (isSearch) {
                "Web search: $input"
            } else {
                "Open $target"
            }
        )
    }

    /** Explicit search plan (query always searched, never opened). */
    fun searchPlan(query: String): ActionPlan {
        val url = searchUrl(query)
            ?: return ActionPlan.blocked("Search query khaali hai.")
        if (SuperAssistantLogic.clipboardGuard(query) != null &&
            query.trim().length > 40
        ) {
            return ActionPlan.blocked(
                "Query me secret jaisa kuch hai — search nahi kiya."
            )
        }
        return openPlan(url)
    }

    // ---- Tabs / navigation -------------------------------------------

    enum class BrowserNav {
        NEW_TAB, CLOSE_TAB, NEXT_TAB, PREVIOUS_TAB,
        BACK, FORWARD, RELOAD, ADDRESS_BAR
    }

    /**
     * Tab/navigation plan via accessibility labels + system back.
     * Labels are best-known Chrome strings; parent falls back to
     * the tab-switcher button by content description.
     */
    fun navPlan(nav: BrowserNav): ActionPlan {
        val (label, target, kind) = when (nav) {
            BrowserNav.NEW_TAB -> Triple(
                "Tap New tab", "New tab|New Tab",
                ControlStepKind.TAP_LABEL
            )
            BrowserNav.CLOSE_TAB -> Triple(
                "Tap Close tab", "Close tab|Close",
                ControlStepKind.TAP_LABEL
            )
            BrowserNav.NEXT_TAB -> Triple(
                "Open tab switcher, pick next",
                "Switch or close tabs|Tabs",
                ControlStepKind.TAP_LABEL
            )
            BrowserNav.PREVIOUS_TAB -> Triple(
                "Open tab switcher, pick previous",
                "Switch or close tabs|Tabs",
                ControlStepKind.TAP_LABEL
            )
            BrowserNav.BACK -> Triple(
                "Browser back", "back",
                ControlStepKind.SYSTEM_ACTION
            )
            BrowserNav.FORWARD -> Triple(
                "Tap Forward", "Forward",
                ControlStepKind.TAP_LABEL
            )
            BrowserNav.RELOAD -> Triple(
                "Tap Reload", "Reload|Refresh",
                ControlStepKind.TAP_LABEL
            )
            BrowserNav.ADDRESS_BAR -> Triple(
                "Tap address bar", "address_bar",
                ControlStepKind.TAP_LABEL
            )
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(kind, label, target = target),
                ControlStep(
                    ControlStepKind.WAIT_FOR,
                    "Wait for page settle",
                    target = "page_load"
                ),
                ControlStep(
                    ControlStepKind.READ_SCREEN,
                    "Read URL/title after navigation",
                    target = "address_bar"
                )
            ),
            verification = "URL/title navigation ke baad " +
                "padh kar confirm kiya gaya.",
            summary = label,
            requiresConfirmation = nav == BrowserNav.CLOSE_TAB
        )
    }

    /** Find-in-page plan (menu -> Find in page -> type -> read). */
    fun findInPagePlan(term: String): ActionPlan {
        val clean = term.trim()
        if (clean.isEmpty()) {
            return ActionPlan.blocked("Page me kya dhundhna hai?")
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Open browser menu",
                    target = "More options|Menu"
                ),
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Tap Find in page",
                    target = "Find in page"
                ),
                ControlStep(
                    ControlStepKind.TYPE_TEXT,
                    "Type find term",
                    target = "find_field",
                    text = clean
                ),
                ControlStep(
                    ControlStepKind.READ_SCREEN,
                    "Read match count",
                    target = "find_results"
                )
            ),
            verification = "Find bar match count dikha raha hai " +
                "(\"$clean\").",
            summary = "Find in page: $clean"
        )
    }

    /** Read-page plan: snapshot visible text, redacted by parent. */
    fun readPagePlan(maxChars: Int = 4000): ActionPlan =
        ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.VERIFY,
                    "Verify URL/title before reading",
                    target = "current_page"
                ),
                ControlStep(
                    ControlStepKind.READ_SCREEN,
                    "Read visible page text",
                    target = "page_text:${maxChars.coerceIn(500, 8000)}"
                )
            ),
            verification = "Page text URL/title ke saath " +
                "report hua; password field values kabhi nahi.",
            summary = "Read page"
        )

    // ---- Page verification ---------------------------------------------

    enum class PageVerdict { MATCH, MISMATCH, UNREADABLE }

    data class PageCheck(
        val verdict: PageVerdict,
        val reason: String
    ) {
        val mayInteract: Boolean get() = verdict == PageVerdict.MATCH
    }

    /**
     * Verify the live page is the intended one before clicking or
     * filling: host must match the expected host (subdomains of
     * it allowed), and when [expectedTitleFragment] is given the
     * title must contain it (case-insensitive). An unreadable
     * address bar is UNREADABLE — interaction stops, never guesses.
     */
    fun verifyPage(
        expectedUrl: String,
        actualUrl: String,
        actualTitle: String = "",
        expectedTitleFragment: String = ""
    ): PageCheck {
        val expectedHost = hostOf(
            normalizeUrl(expectedUrl) ?: expectedUrl
        ) ?: return PageCheck(
            PageVerdict.UNREADABLE,
            "Expected URL samajh nahi aaya — ruk gayi."
        )
        val actualHost = hostOf(actualUrl)
            ?: return PageCheck(
                PageVerdict.UNREADABLE,
                "Address bar padh nahi payi — click/fill roka."
            )
        val hostMatches = actualHost == expectedHost ||
            actualHost.endsWith(".$expectedHost") ||
            expectedHost.endsWith(".$actualHost")
        if (!hostMatches) {
            return PageCheck(
                PageVerdict.MISMATCH,
                "Page $actualHost par hai, $expectedHost " +
                    "par nahi — interaction roka."
            )
        }
        if (expectedTitleFragment.isNotBlank() &&
            !actualTitle.lowercase()
                .contains(expectedTitleFragment.lowercase())
        ) {
            return PageCheck(
                PageVerdict.MISMATCH,
                "Page title \"$actualTitle\" expected " +
                    "\"$expectedTitleFragment\" se match nahi — roka."
            )
        }
        return PageCheck(
            PageVerdict.MATCH,
            "Page verified: $actualHost" +
                if (actualTitle.isNotBlank()) {
                    " — $actualTitle"
                } else {
                    ""
                }
        )
    }

    // ---- Click / fill ---------------------------------------------------

    private val PASSWORD_FIELD_HINTS = listOf(
        "password", "passwd", "passcode", "pin", "otp",
        "one-time", "one time", "verification code", "cvv",
        "cvc", "mpin", "upi pin", "secret"
    )

    /** True when a field label/hint marks a credential field. */
    fun isPasswordField(
        label: String,
        isPasswordInputType: Boolean = false
    ): Boolean {
        if (isPasswordInputType) return true
        val lower = " " + label.lowercase() + " "
        return PASSWORD_FIELD_HINTS.any { hint ->
            lower.contains(" $hint ") || lower.contains(hint)
        }
    }

    /**
     * Click plan for a labelled link/button on a verified page.
     * Checkout/payment labels are refused here too (shopping
     * hard-stop lives in EverydayAppsLogic; this is defence in
     * depth so a generic browser click cannot place an order).
     */
    fun clickPlan(
        label: String,
        expectedUrl: String
    ): ActionPlan {
        val clean = label.trim()
        if (clean.isEmpty()) {
            return ActionPlan.blocked("Kya click karna hai?")
        }
        val lower = clean.lowercase()
        val paymentLabels = listOf(
            "place order", "pay now", "buy now", "checkout",
            "confirm order", "make payment", "complete purchase"
        )
        if (paymentLabels.any { lower.contains(it) }) {
            return ActionPlan.blocked(
                "\"$clean\" payment/order button hai — ye tap " +
                    "user khud karega. Main yahi rukti hu."
            )
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.VERIFY,
                    "Verify page before click",
                    target = expectedUrl
                ),
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Tap \"$clean\"",
                    target = clean
                ),
                ControlStep(
                    ControlStepKind.WAIT_FOR,
                    "Wait for page settle",
                    target = "page_load"
                ),
                ControlStep(
                    ControlStepKind.READ_SCREEN,
                    "Read URL/title after click",
                    target = "address_bar"
                )
            ),
            verification = "Click ke baad URL/title badla ya " +
                "expected section khula.",
            summary = "Click \"$clean\""
        )
    }

    /** One form field to fill: visible label + value. */
    data class FormField(val label: String, val value: String)

    /**
     * Fill plan for a web form. Hard blocks: any password/OTP/PIN
     * field, any value that looks like a secret, empty field list.
     * Submit is never included — the user reviews and submits, or
     * asks explicitly and SafetyGate decides in the parent.
     */
    fun fillFormPlan(
        fields: List<FormField>,
        expectedUrl: String
    ): ActionPlan {
        if (fields.isEmpty()) {
            return ActionPlan.blocked("Fill karne ke liye " +
                "koi field nahi diya.")
        }
        for (field in fields) {
            if (isPasswordField(field.label)) {
                return ActionPlan.blocked(
                    "\"${field.label}\" password/OTP field hai — " +
                        "ye user khud bharega, main nahi."
                )
            }
            if (field.value.isNotBlank() &&
                SuperAssistantLogic
                    .redactNotificationText(field.value) !=
                field.value
            ) {
                return ActionPlan.blocked(
                    "\"${field.label}\" ki value me secret jaisa " +
                        "kuch hai — form roka."
                )
            }
        }
        val steps = mutableListOf(
            ControlStep(
                ControlStepKind.VERIFY,
                "Verify page before filling",
                target = expectedUrl
            )
        )
        for (field in fields) {
            steps += ControlStep(
                ControlStepKind.TAP_LABEL,
                "Tap field \"${field.label}\"",
                target = field.label
            )
            steps += ControlStep(
                ControlStepKind.TYPE_TEXT,
                "Type into \"${field.label}\"",
                target = field.label,
                text = field.value
            )
        }
        steps += ControlStep(
            ControlStepKind.READ_SCREEN,
            "Read filled form for review",
            target = "form_review"
        )
        return ActionPlan.of(
            steps = steps,
            verification = "Fields bhare hue dikh rahe hain; " +
                "submit nahi kiya — user review karega.",
            summary = "Fill ${fields.size} field(s)",
            requiresConfirmation = true
        )
    }
}
