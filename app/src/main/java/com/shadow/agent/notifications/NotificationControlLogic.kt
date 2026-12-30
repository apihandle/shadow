package com.shadow.agent.notifications

import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.control.ActionPlan
import com.shadow.agent.control.ControlStep
import com.shadow.agent.control.ControlStepKind
import com.shadow.agent.superassistant.SuperAssistantLogic

/**
 * Notification control + clipboard/share safety (v1.5.20 slice B).
 * Pure logic over plain input rows; the parent maps
 * NovaNotificationService.NotificationSummary into [NotificationItem]
 * and executes plans via the listener service (open = content
 * intent, reply = RemoteInput, dismiss = cancelNotification).
 *
 * Privacy contract (same as SuperAssistantLogic, enforced again
 * here so no caller can bypass it):
 * - OTP / banking / UPI / password notifications are grouped and
 *   counted, but their bodies are withheld entirely.
 * - Clipboard text that looks like a secret is refused, never
 *   redacted-and-shared; share text is redacted before planning.
 */

/** One active notification, as plain data (pre-redaction input). */
data class NotificationItem(
    val key: String,
    val packageName: String,
    val appLabel: String = "",
    val title: String = "",
    val text: String = "",
    val postTimeMs: Long = 0L,
    val isClearable: Boolean = true,
    val hasReplyAction: Boolean = false,
    val hasContentIntent: Boolean = true
)

/** Notifications of one app, newest first, bodies already safe. */
data class NotificationGroup(
    val packageName: String,
    val appLabel: String,
    val items: List<NotificationItem>,
    val sensitiveCount: Int
) {
    val count: Int get() = items.size
    val latestPostTimeMs: Long
        get() = items.maxOfOrNull { it.postTimeMs } ?: 0L
}

enum class NotificationAction { OPEN, REPLY, MARK_READ, DISMISS }

object NotificationControlLogic {

    const val SENSITIVE_WITHHELD =
        "[sensitive notification - content withheld]"

    /** Friendly app labels for packages Nova sees often. */
    val KNOWN_APP_LABELS: Map<String, String> = mapOf(
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "org.telegram.messenger" to "Telegram",
        "com.instagram.android" to "Instagram",
        "com.facebook.katana" to "Facebook",
        "com.facebook.orca" to "Messenger",
        "com.google.android.gm" to "Gmail",
        "com.google.android.youtube" to "YouTube",
        "com.google.android.apps.messaging" to "Messages",
        "com.android.mms" to "Messages",
        "com.phonepe.app" to "PhonePe",
        "net.one97.paytm" to "Paytm",
        "com.google.android.apps.nbu.paisa.user" to "Google Pay"
    )

    fun appLabel(item: NotificationItem): String =
        item.appLabel.trim().ifEmpty {
            KNOWN_APP_LABELS[item.packageName]
                ?: item.packageName.substringAfterLast('.')
                    .replaceFirstChar { it.uppercase() }
        }

    fun isSensitive(item: NotificationItem): Boolean =
        SuperAssistantLogic.isSensitiveNotification(
            item.title, item.text, item.packageName
        )

    /**
     * A copy safe to show the model: sensitive bodies withheld,
     * everything else redacted. Title is redacted too (OTP
     * notifications often put the code in the title).
     */
    fun sanitized(item: NotificationItem): NotificationItem {
        val sensitive = isSensitive(item)
        return item.copy(
            appLabel = appLabel(item),
            title = SuperAssistantLogic
                .redactNotificationText(item.title),
            text = if (sensitive) {
                SENSITIVE_WITHHELD
            } else {
                SuperAssistantLogic.redactNotificationText(item.text)
            }
        )
    }

    /**
     * Group by app (package), groups ordered by most recent
     * notification, items newest-first inside each group.
     * Duplicate keys (same notification re-posted) collapse to the
     * newest copy.
     */
    fun groupByApp(
        items: List<NotificationItem>
    ): List<NotificationGroup> {
        val deduped = items
            .groupBy { it.key }
            .values
            .map { copies -> copies.maxByOrNull { it.postTimeMs }!! }
        return deduped
            .groupBy { it.packageName }
            .map { (packageName, groupItems) ->
                val sorted = groupItems
                    .sortedByDescending { it.postTimeMs }
                NotificationGroup(
                    packageName = packageName,
                    appLabel = appLabel(sorted.first()),
                    items = sorted.map { sanitized(it) },
                    sensitiveCount = sorted.count { isSensitive(it) }
                )
            }
            .sortedByDescending { it.latestPostTimeMs }
    }

    /**
     * One-line-per-group summary for voice/model, e.g.
     * "WhatsApp: 3 notifications (latest: Rahul: kal milte hain)".
     * Sensitive groups never quote a body.
     */
    fun summarize(
        items: List<NotificationItem>,
        maxGroups: Int = 10
    ): String {
        if (items.isEmpty()) return "Koi notification nahi hai."
        return groupByApp(items).take(maxGroups.coerceIn(1, 30))
            .joinToString("\n") { group ->
                val latest = group.items.first()
                val preview = when {
                    group.sensitiveCount == group.count ->
                        "sensitive alert (content withheld)"
                    latest.title.isNotBlank() &&
                        latest.text.isNotBlank() &&
                        latest.text != SENSITIVE_WITHHELD ->
                        "${latest.title}: ${latest.text.take(80)}"
                    latest.title.isNotBlank() -> latest.title
                    else -> latest.text.take(80)
                }
                "${group.appLabel}: ${group.count} " +
                    "notification(s), latest: $preview"
            }
    }

    /** Find items by app name/package fragment ("whatsapp"). */
    fun filterByApp(
        items: List<NotificationItem>,
        appQuery: String
    ): List<NotificationItem> {
        val query = appQuery.trim().lowercase()
        if (query.isEmpty()) return items
        return items.filter { item ->
            item.packageName.lowercase().contains(query) ||
                appLabel(item).lowercase().contains(query)
        }
    }

    /**
     * Plan one interaction. Guards:
     * - REPLY needs a reply action, non-blank text, and text that
     *   is not itself a secret (OTP/card/password never sent);
     * - DISMISS / MARK_READ only on clearable notifications
     *   (ongoing call/music notifications honestly refuse);
     * - OPEN needs a content intent;
     * - replying to a sensitive (banking/OTP) notification is
     *   blocked outright — there is nothing safe to reply there.
     * [explicitUserRequest] gates reply/dismiss confirmation.
     */
    fun planAction(
        item: NotificationItem,
        action: NotificationAction,
        replyText: String = "",
        explicitUserRequest: Boolean = false
    ): ActionPlan {
        val label = appLabel(item)
        return when (action) {
            NotificationAction.OPEN -> {
                if (!item.hasContentIntent) {
                    ActionPlan.blocked(
                        "$label notification khul nahi sakti " +
                            "(no open action)."
                    )
                } else {
                    ActionPlan.of(
                        steps = listOf(
                            ControlStep(
                                ControlStepKind.SYSTEM_ACTION,
                                "Open $label notification",
                                target = "notification_open:${item.key}"
                            )
                        ),
                        verification = "$label app foreground me hai.",
                        summary = "Open $label notification"
                    )
                }
            }
            NotificationAction.REPLY -> {
                val text = replyText.trim()
                when {
                    isSensitive(item) -> ActionPlan.blocked(
                        "Ye sensitive (banking/OTP) notification " +
                            "hai — is par reply nahi bhejungi."
                    )
                    !item.hasReplyAction -> ActionPlan.blocked(
                        "$label notification par reply ka option " +
                            "nahi hai. App khol kar bheju?"
                    )
                    text.isEmpty() -> ActionPlan.blocked(
                        "Reply khaali hai — kya bhejna hai batao."
                    )
                    SuperAssistantLogic.clipboardGuard(text) != null ||
                        SuperAssistantLogic
                            .redactNotificationText(text) != text ->
                        ActionPlan.blocked(
                            "Reply me OTP/secret jaisa kuch hai — " +
                                "ye nahi bhejungi."
                        )
                    else -> ActionPlan.of(
                        steps = listOf(
                            ControlStep(
                                ControlStepKind.SYSTEM_ACTION,
                                "Reply on $label notification",
                                target =
                                    "notification_reply:${item.key}",
                                text = text
                            )
                        ),
                        verification = "Reply bhej diya gaya; " +
                            "notification update/clear hui.",
                        summary = "Reply to $label: " +
                            text.take(80),
                        requiresConfirmation = !explicitUserRequest
                    )
                }
            }
            NotificationAction.MARK_READ,
            NotificationAction.DISMISS -> {
                if (!item.isClearable) {
                    ActionPlan.blocked(
                        "$label notification ongoing hai — " +
                            "dismiss nahi ho sakti."
                    )
                } else {
                    val verb = if (
                        action == NotificationAction.MARK_READ
                    ) {
                        "mark_read"
                    } else {
                        "dismiss"
                    }
                    ActionPlan.of(
                        steps = listOf(
                            ControlStep(
                                ControlStepKind.SYSTEM_ACTION,
                                "$verb $label notification",
                                target = "notification_$verb:${item.key}"
                            )
                        ),
                        verification = "Notification active list " +
                            "se hat gayi.",
                        summary = "$verb $label notification",
                        requiresConfirmation = !explicitUserRequest
                    )
                }
            }
        }
    }

    /**
     * Pick the single notification a request refers to ("WhatsApp
     * wala reply karo"). 0 or 2+ matches in the app = stop and
     * ask, mirroring contact disambiguation.
     */
    fun pickOne(
        items: List<NotificationItem>,
        appQuery: String
    ): Pair<NotificationItem?, String> {
        val matches = filterByApp(items, appQuery)
            .sortedByDescending { it.postTimeMs }
        return when {
            matches.isEmpty() -> null to
                "\"$appQuery\" ki koi notification nahi hai."
            matches.size == 1 -> matches[0] to ""
            else -> {
                val options = matches.take(5).joinToString(", ") {
                    val safe = sanitized(it)
                    safe.title.ifBlank { appLabel(it) }
                }
                null to "${matches.size} notifications hain " +
                    "($options). Kaun si wali?"
            }
        }
    }

    // ---- Clipboard safety -------------------------------------------

    /**
     * Clipboard verdict for read/share/paste flows. Reuses the
     * SuperAssistant guard and adds: API-key shapes and long
     * digit runs are refused; safe text comes back redacted and
     * capped. [ClipboardVerdict.text] is null when refused.
     */
    data class ClipboardVerdict(
        val allowed: Boolean,
        val text: String?,
        val reason: String?
    )

    private val API_KEY_SHAPE = Regex(
        """(AIza[0-9A-Za-z_\-]{10,}|sk-[A-Za-z0-9_\-]{16,}|""" +
            """gh[pousr]_[A-Za-z0-9]{20,})"""
    )

    fun clipboardVerdict(raw: String): ClipboardVerdict {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return ClipboardVerdict(
                false, null, "Clipboard khaali hai."
            )
        }
        if (API_KEY_SHAPE.containsMatchIn(trimmed)) {
            return ClipboardVerdict(
                false, null,
                "Clipboard me API key jaisa kuch hai — " +
                    "ye share/read nahi karungi."
            )
        }
        val guard = SuperAssistantLogic.clipboardGuard(trimmed)
        if (guard != null) {
            return ClipboardVerdict(false, null, guard)
        }
        val capped = trimmed.take(MAX_CLIPBOARD_CHARS)
        return ClipboardVerdict(
            allowed = true,
            text = SuperAssistantLogic
                .redactNotificationText(capped),
            reason = null
        )
    }

    const val MAX_CLIPBOARD_CHARS = 4_000

    // ---- Share intent ------------------------------------------------

    /**
     * Share-sheet intent for plain text, redacted first. Blocked
     * (null) when the text is a bare secret / API key — redaction
     * alone is not enough for something the user may not have
     * meant to share. Parent applies extras[MIME_EXTRA] as type
     * and wraps in Intent.createChooser.
     */
    fun shareTextIntent(
        rawText: String,
        subject: String = ""
    ): ReliabilityLogic.IntentSpec? {
        val verdict = clipboardVerdict(rawText)
        val safeText = verdict.text
        if (!verdict.allowed || safeText.isNullOrBlank()) {
            return null
        }
        val extras = mutableMapOf(
            "__mime_type" to "text/plain",
            "android.intent.extra.TEXT" to safeText
        )
        if (subject.isNotBlank()) {
            extras["android.intent.extra.SUBJECT"] =
                SuperAssistantLogic
                    .redactNotificationText(subject.trim())
        }
        return ReliabilityLogic.IntentSpec(
            action = "android.intent.action.SEND",
            extras = extras
        )
    }

    /** Share flow as a confirm-first plan. */
    fun sharePlan(rawText: String, subject: String = ""): ActionPlan {
        val intent = shareTextIntent(rawText, subject)
            ?: return ActionPlan.blocked(
                clipboardVerdict(rawText).reason
                    ?: "Ye text share nahi kar sakti."
            )
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_INTENT,
                    "Open share sheet",
                    intent = intent
                )
            ),
            verification = "Share sheet khuli hai; user app " +
                "chunta hai.",
            summary = "Share text",
            requiresConfirmation = true
        )
    }
}
