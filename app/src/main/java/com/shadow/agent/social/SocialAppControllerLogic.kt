package com.shadow.agent.social

import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.contacts.ContactsAndCommsEngine
import com.shadow.agent.control.ActionPlan
import com.shadow.agent.control.ControlStep
import com.shadow.agent.control.ControlStepKind
import com.shadow.agent.superassistant.SuperAssistantLogic
import java.net.URLEncoder

/**
 * Social app control logic (v1.5.20 slice B): WhatsApp, Telegram,
 * Instagram, Facebook, Messenger. Pure planning — the parent
 * executes steps through accessibility and MUST verify the chat
 * header ([verifyChatHeader]) before typing/sending anything.
 *
 * Hard guards:
 * - like / comment / follow / share / post happen only on an
 *   explicit user request naming that action; a vague "kuch karo"
 *   or a model-invented engagement step is blocked.
 * - A message is typed only after the open chat's header matches
 *   the intended person (fuzzy/phonetic, same engine as contacts);
 *   a mismatch or an unreadable header stops the flow.
 * - Draft-first: plans end at the composer; sending is its own
 *   explicit step ([sendStep]) the parent gates with SafetyGate.
 */

enum class SocialApp(
    val displayName: String,
    val packageName: String,
    val aliases: Set<String>
) {
    WHATSAPP(
        "WhatsApp", "com.whatsapp",
        setOf("whatsapp", "whats app", "wa", "watsapp")
    ),
    WHATSAPP_BUSINESS(
        "WhatsApp Business", "com.whatsapp.w4b",
        setOf("whatsapp business", "wa business")
    ),
    TELEGRAM(
        "Telegram", "org.telegram.messenger",
        setOf("telegram", "tg")
    ),
    INSTAGRAM(
        "Instagram", "com.instagram.android",
        setOf("instagram", "insta", "ig")
    ),
    FACEBOOK(
        "Facebook", "com.facebook.katana",
        setOf("facebook", "fb")
    ),
    MESSENGER(
        "Messenger", "com.facebook.orca",
        setOf("messenger", "fb messenger", "facebook messenger")
    );

    /** Bottom-tab / section labels, best-known first per app. */
    val tabs: Map<String, List<String>>
        get() = when (this) {
            WHATSAPP, WHATSAPP_BUSINESS -> mapOf(
                "chats" to listOf("Chats"),
                "status" to listOf("Status", "Updates"),
                "calls" to listOf("Calls"),
                "communities" to listOf("Communities")
            )
            TELEGRAM -> mapOf(
                "chats" to listOf("Chats"),
                "contacts" to listOf("Contacts"),
                "calls" to listOf("Calls"),
                "settings" to listOf("Settings")
            )
            INSTAGRAM -> mapOf(
                "home" to listOf("Home"),
                "search" to listOf("Search", "Explore"),
                "reels" to listOf("Reels"),
                "messages" to listOf("Direct", "Messages", "Messenger"),
                "profile" to listOf("Profile")
            )
            FACEBOOK -> mapOf(
                "home" to listOf("Home", "Feed"),
                "friends" to listOf("Friends"),
                "watch" to listOf("Watch", "Video"),
                "notifications" to listOf("Notifications"),
                "profile" to listOf("Profile", "Menu")
            )
            MESSENGER -> mapOf(
                "chats" to listOf("Chats"),
                "calls" to listOf("Calls"),
                "people" to listOf("People")
            )
        }

    /** Search-field hint labels to tap before typing a query. */
    val searchHints: List<String>
        get() = when (this) {
            WHATSAPP, WHATSAPP_BUSINESS -> listOf(
                "Search", "Search…", "Ask Meta AI or Search"
            )
            TELEGRAM -> listOf("Search")
            INSTAGRAM -> listOf("Search")
            FACEBOOK -> listOf("Search Facebook", "Search")
            MESSENGER -> listOf("Search", "Search Messenger")
        }
}

enum class SocialEngagement { LIKE, COMMENT, FOLLOW, SHARE, POST, REACT }

object SocialAppControllerLogic {

    /** Resolve a spoken app name; null = not a known social app. */
    fun resolveApp(raw: String): SocialApp? {
        val key = raw.trim().lowercase()
            .replace(Regex("""\s+"""), " ")
        if (key.isEmpty()) return null
        SocialApp.entries.firstOrNull {
            it.packageName == key || key in it.aliases ||
                it.displayName.lowercase() == key
        }?.let { return it }
        // Contained alias ("whatsapp kholo") — longest alias wins
        // so "whatsapp business" beats "whatsapp".
        return SocialApp.entries
            .flatMap { app -> app.aliases.map { it to app } }
            .filter { (alias, _) ->
                Regex("""\b""" + Regex.escape(alias) + """\b""")
                    .containsMatchIn(key)
            }
            .maxByOrNull { it.first.length }
            ?.second
    }

    fun appForPackage(packageName: String): SocialApp? =
        SocialApp.entries.firstOrNull {
            it.packageName == packageName
        }

    /** Open-app step (parent resolves launcher / fallback). */
    fun openAppPlan(app: SocialApp): ActionPlan = ActionPlan.of(
        steps = listOf(
            ControlStep(
                ControlStepKind.OPEN_APP,
                "Open ${app.displayName}",
                target = app.packageName
            )
        ),
        verification = "${app.displayName} foreground me hai " +
            "(${app.packageName}).",
        summary = "Open ${app.displayName}"
    )

    /** Go to a named tab/section; unknown tab = blocked + options. */
    fun tabPlan(app: SocialApp, tab: String): ActionPlan {
        val key = tab.trim().lowercase().replace(' ', '_')
        val labels = app.tabs[key]
            ?: return ActionPlan.blocked(
                "${app.displayName} me '$tab' tab nahi hai. " +
                    "Options: ${app.tabs.keys.joinToString(", ")}."
            )
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_APP,
                    "Open ${app.displayName}",
                    target = app.packageName
                ),
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Tap ${labels.first()} tab",
                    target = labels.joinToString("|")
                )
            ),
            verification = "${labels.first()} tab selected hai.",
            summary = "${app.displayName} ${labels.first()}"
        )
    }

    /**
     * Search inside the app for a person/query: open, tap search,
     * type, wait, read results. Never taps a result by itself —
     * the parent verifies the result name, then [openChatPlan].
     */
    fun searchPlan(app: SocialApp, query: String): ActionPlan {
        val clean = query.trim()
        if (clean.isEmpty()) {
            return ActionPlan.blocked("Search query khaali hai.")
        }
        if (SuperAssistantLogic.clipboardGuard(clean) != null &&
            clean.length > 40
        ) {
            return ActionPlan.blocked(
                "Search query me secret jaisa kuch hai — " +
                    "search nahi kiya."
            )
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_APP,
                    "Open ${app.displayName}",
                    target = app.packageName
                ),
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Tap search",
                    target = app.searchHints.joinToString("|")
                ),
                ControlStep(
                    ControlStepKind.TYPE_TEXT,
                    "Type search query",
                    target = "search_field",
                    text = clean
                ),
                ControlStep(
                    ControlStepKind.WAIT_FOR,
                    "Wait for results",
                    target = "search_results"
                ),
                ControlStep(
                    ControlStepKind.READ_SCREEN,
                    "Read search results",
                    target = "search_results"
                )
            ),
            verification = "Search results me \"$clean\" se " +
                "milta naam dikh raha hai; koi chat khuli nahi.",
            summary = "Search ${app.displayName}: $clean"
        )
    }

    /**
     * WhatsApp deep-link draft (wa.me) — reuses the existing
     * draft-only builder; opens the chat with text pre-filled,
     * user taps send. Null for an implausible number.
     */
    fun whatsAppDraftIntent(
        phone: String,
        message: String
    ): ReliabilityLogic.IntentSpec? =
        ReliabilityLogic.prepareWhatsapp(phone, message)

    /** Telegram public-username draft link (t.me), draft only. */
    fun telegramDraftIntent(
        username: String,
        message: String = ""
    ): ReliabilityLogic.IntentSpec? {
        val clean = username.trim().removePrefix("@")
        if (!clean.matches(Regex("""[A-Za-z][A-Za-z0-9_]{3,31}"""))) {
            return null
        }
        val uri = "https://t.me/$clean" + if (message.isNotBlank()) {
            "?text=" + URLEncoder.encode(message, "UTF-8")
        } else {
            ""
        }
        return ReliabilityLogic.IntentSpec(
            action = "android.intent.action.VIEW",
            uri = uri,
            packageName = SocialApp.TELEGRAM.packageName
        )
    }

    // ---- Chat header verification ------------------------------------

    enum class HeaderVerdict { MATCH, MISMATCH, UNREADABLE }

    data class HeaderCheck(
        val verdict: HeaderVerdict,
        val score: Double,
        val reason: String
    ) {
        val mayType: Boolean get() = verdict == HeaderVerdict.MATCH
    }

    /**
     * Verify the open chat really is [expectedName] before typing.
     * [headerTexts] are the visible top-bar texts (title, subtitle)
     * from the accessibility tree. Match = exact/phonetic/fuzzy
     * score >= 85 against the best header line, or the header is
     * the expected phone's last-4. Anything else stops the flow —
     * typing into the wrong chat is the failure this prevents.
     */
    fun verifyChatHeader(
        expectedName: String,
        headerTexts: List<String>,
        expectedPhoneLast4: String = ""
    ): HeaderCheck {
        val lines = headerTexts.map { it.trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) {
            return HeaderCheck(
                HeaderVerdict.UNREADABLE, 0.0,
                "Chat header padh nahi payi — message nahi " +
                    "likhungi. Screen par chat khuli hai?"
            )
        }
        if (expectedPhoneLast4.isNotBlank()) {
            val wanted = expectedPhoneLast4
                .filter { it.isDigit() }.takeLast(4)
            if (wanted.length == 4 && lines.any {
                    it.filter { c -> c.isDigit() }
                        .takeLast(4) == wanted &&
                        it.count { c -> c.isDigit() } >= 4
                }
            ) {
                return HeaderCheck(
                    HeaderVerdict.MATCH, 95.0,
                    "Header number last-4 match ($wanted)."
                )
            }
        }
        var bestScore = 0.0
        var bestLine = ""
        for (line in lines) {
            val (score, _) = ContactsAndCommsEngine.scoreName(
                expectedName, line
            )
            // Also score first-token vs a single-token header
            // ("Rahul" header for expected "Rahul Sharma" is a
            // real WhatsApp case). A multi-token header must match
            // in full, so "Rahul Verma" never passes for
            // "Rahul Sharma".
            val firstToken = expectedName.trim()
                .substringBefore(' ')
            val tokenScore = if (
                line.trim().contains(' ')
            ) {
                0.0
            } else {
                ContactsAndCommsEngine
                    .scoreName(firstToken, line).first
            }
            val combined = maxOf(score, tokenScore)
            if (combined > bestScore) {
                bestScore = combined
                bestLine = line
            }
        }
        return if (bestScore >= HEADER_MATCH_THRESHOLD) {
            HeaderCheck(
                HeaderVerdict.MATCH, bestScore,
                "Header \"$bestLine\" matches \"$expectedName\"."
            )
        } else {
            HeaderCheck(
                HeaderVerdict.MISMATCH, bestScore,
                "Khuli chat \"$bestLine\" hai, \"$expectedName\" " +
                    "nahi — message roka. Sahi chat kholo."
            )
        }
    }

    const val HEADER_MATCH_THRESHOLD = 85.0

    /**
     * Draft-message plan for an already-open chat. The plan's
     * first step is VERIFY header; the parent must run
     * [verifyChatHeader] on the live header and abort on anything
     * but MATCH before the TYPE_TEXT step. Ends at the composer —
     * sending needs [sendStep] + explicit user request.
     */
    fun draftMessagePlan(
        app: SocialApp,
        expectedName: String,
        message: String
    ): ActionPlan {
        val clean = message.trim()
        if (clean.isEmpty()) {
            return ActionPlan.blocked("Message khaali hai.")
        }
        if (SuperAssistantLogic.redactNotificationText(clean) !=
            clean
        ) {
            return ActionPlan.blocked(
                "Message me OTP/secret jaisa kuch hai — " +
                    "draft nahi banaya."
            )
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.VERIFY,
                    "Verify chat header is $expectedName",
                    target = expectedName
                ),
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Tap message box",
                    target = composerHints(app).joinToString("|")
                ),
                ControlStep(
                    ControlStepKind.TYPE_TEXT,
                    "Type draft message",
                    target = "composer",
                    text = clean
                )
            ),
            verification = "Composer me draft hai, header " +
                "\"$expectedName\" verified; bheja nahi gaya.",
            summary = "Draft to $expectedName on " +
                app.displayName,
            requiresConfirmation = true
        )
    }

    /** Composer placeholder labels per app. */
    fun composerHints(app: SocialApp): List<String> = when (app) {
        SocialApp.WHATSAPP, SocialApp.WHATSAPP_BUSINESS ->
            listOf("Message", "Type a message")
        SocialApp.TELEGRAM -> listOf("Message")
        SocialApp.INSTAGRAM -> listOf("Message...", "Message")
        SocialApp.FACEBOOK, SocialApp.MESSENGER ->
            listOf("Aa", "Message", "Write a message")
    }

    /**
     * The send step, separate from drafting. Blocked unless the
     * user explicitly asked to send in this request — "message
     * likho" drafts, only "bhej do" sends.
     */
    fun sendStep(
        app: SocialApp,
        explicitSendRequest: Boolean
    ): ActionPlan {
        if (!explicitSendRequest) {
            return ActionPlan.blocked(
                "Bhejne ke liye user ka saaf 'bhej do' chahiye — " +
                    "draft composer me hai."
            )
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Tap send",
                    target = "Send"
                )
            ),
            verification = "Message chat me sent dikh raha hai " +
                "(${app.displayName}).",
            summary = "Send on ${app.displayName}"
        )
    }

    // ---- Explicit-only engagement guard -------------------------------

    /**
     * like/comment/follow/share/post/react planning. Every one of
     * these is blocked unless [explicitUserRequest] is true AND
     * [userWording] actually names the action (Hinglish included),
     * so a model cannot invent engagement from a vague request.
     * Comment/post text additionally passes the secret check.
     */
    fun engagementPlan(
        app: SocialApp,
        action: SocialEngagement,
        userWording: String,
        explicitUserRequest: Boolean,
        text: String = ""
    ): ActionPlan {
        val wording = userWording.lowercase()
        val named = when (action) {
            SocialEngagement.LIKE -> listOf(
                "like", "pasand"
            ).any { wording.contains(it) }
            SocialEngagement.COMMENT -> listOf(
                "comment", "koment"
            ).any { wording.contains(it) }
            SocialEngagement.FOLLOW -> listOf(
                "follow"
            ).any { wording.contains(it) }
            SocialEngagement.SHARE -> listOf(
                "share"
            ).any { wording.contains(it) }
            SocialEngagement.POST -> listOf(
                "post", "upload", "daal", "dal do"
            ).any { wording.contains(it) }
            SocialEngagement.REACT -> listOf(
                "react", "reaction", "emoji"
            ).any { wording.contains(it) }
        }
        if (!explicitUserRequest || !named) {
            return ActionPlan.blocked(
                "${action.name.lowercase()} sirf tab karungi jab " +
                    "user saaf bole — khud se engagement nahi."
            )
        }
        val cleanText = text.trim()
        if ((action == SocialEngagement.COMMENT ||
                action == SocialEngagement.POST) &&
            cleanText.isEmpty()
        ) {
            return ActionPlan.blocked(
                "${action.name.lowercase()} ke liye text batao."
            )
        }
        if (cleanText.isNotEmpty() &&
            SuperAssistantLogic.redactNotificationText(cleanText) !=
            cleanText
        ) {
            return ActionPlan.blocked(
                "Text me OTP/secret jaisa kuch hai — roka."
            )
        }
        val tapLabel = when (action) {
            SocialEngagement.LIKE -> "Like"
            SocialEngagement.COMMENT -> "Comment"
            SocialEngagement.FOLLOW -> "Follow"
            SocialEngagement.SHARE -> "Share"
            SocialEngagement.POST -> "Post"
            SocialEngagement.REACT -> "React"
        }
        val steps = mutableListOf(
            ControlStep(
                ControlStepKind.VERIFY,
                "Verify target post/profile on screen",
                target = app.packageName
            )
        )
        if (cleanText.isNotEmpty()) {
            steps += ControlStep(
                ControlStepKind.TYPE_TEXT,
                "Type ${action.name.lowercase()} text",
                target = "composer",
                text = cleanText
            )
        }
        steps += ControlStep(
            ControlStepKind.TAP_LABEL,
            "Tap $tapLabel",
            target = tapLabel
        )
        return ActionPlan.of(
            steps = steps,
            verification = "$tapLabel state screen par badla " +
                "hua dikh raha hai (${app.displayName}).",
            summary = "$tapLabel on ${app.displayName}",
            requiresConfirmation = true
        )
    }
}
