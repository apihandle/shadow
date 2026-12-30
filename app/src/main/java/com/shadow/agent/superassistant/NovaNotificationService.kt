package com.shadow.agent.superassistant

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat

/**
 * Notification listener for Nova's super-assistant features.
 *
 * Privacy contract: notifications are read on demand from the system's
 * active set and summarised in RAM only. Nothing is persisted, logged
 * or cached beyond the live [instance] reference, and title/text are
 * passed through [SuperAssistantLogic.redactNotificationText] before
 * they leave this class. The user grants access in system Settings
 * (Notification access); without that grant [instance] stays null.
 */
class NovaNotificationService : NotificationListenerService() {

    /**
     * RAM-only summary of one active notification. [title] and [text]
     * are already redacted. [key] is the system notification key and
     * [index] is the position in the most-recent-first summary list;
     * either can be used to reply.
     */
    data class NotificationSummary(
        val key: String,
        val index: Int,
        val packageName: String,
        val title: String,
        val text: String,
        val postTimeMs: Long,
        val isClearable: Boolean,
        val hasReplyAction: Boolean,
        val isSensitive: Boolean,
        val hasContentIntent: Boolean = true
    )

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    // Posted/removed notifications are intentionally not stored; the
    // system active set is the single source of truth, read on demand.
    override fun onNotificationPosted(sbn: StatusBarNotification?) = Unit

    override fun onNotificationRemoved(sbn: StatusBarNotification?) = Unit

    /**
     * Active notifications, most recent first, excluding Nova's own
     * and group-summary placeholders. Titles/text are redacted.
     */
    fun activeNotificationSummaries(
        limit: Int = DEFAULT_LIMIT
    ): List<NotificationSummary> {
        val active = runCatching { activeNotifications }
            .getOrNull().orEmpty()
        return active
            .filter { sbn ->
                sbn.packageName != packageName &&
                    (sbn.notification.flags and
                        Notification.FLAG_GROUP_SUMMARY) == 0
            }
            .sortedByDescending { it.postTime }
            .take(limit.coerceIn(1, MAX_LIMIT))
            .mapIndexed { index, sbn -> sbn.toSummary(index) }
    }

    private fun StatusBarNotification.toSummary(
        index: Int
    ): NotificationSummary {
        val extras = notification.extras
        val rawTitle = extras
            ?.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString().orEmpty()
        val rawText = (
            extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras?.getCharSequence(Notification.EXTRA_TEXT)
            )?.toString().orEmpty()
        val sensitive = SuperAssistantLogic.isSensitiveNotification(
            rawTitle, rawText, packageName
        )
        return NotificationSummary(
            key = key,
            index = index,
            packageName = packageName,
            title = SuperAssistantLogic.redactNotificationText(rawTitle),
            // Sensitive (OTP/banking/UPI/password) bodies are
            // withheld entirely, not just secret-redacted: the
            // surrounding text can still leak amounts/parties.
            text = if (sensitive) {
                "[sensitive notification - content withheld]"
            } else {
                SuperAssistantLogic.redactNotificationText(rawText)
            },
            postTimeMs = postTime,
            isClearable = isClearable,
            hasReplyAction = replyAction(notification) != null,
            isSensitive = sensitive,
            hasContentIntent = notification.contentIntent != null
        )
    }

    private fun replyAction(
        notification: Notification
    ): Notification.Action? =
        notification.actions?.firstOrNull { action ->
            !action.remoteInputs.isNullOrEmpty() &&
                action.actionIntent != null
        }

    /**
     * Sends an inline reply to the notification with system [key] via
     * its RemoteInput action. Returns false when the notification is
     * gone, has no reply action, or [replyText] is blank / looks like
     * a secret (OTP, card, password — see clipboard guard).
     */
    fun replyByKey(key: String, replyText: String): Boolean {
        if (replyText.isBlank()) return false
        // Never send a secret as a reply: anything redaction would
        // change (OTP, card, UPI id, password) or a bare short code.
        if (SuperAssistantLogic.redactNotificationText(replyText) !=
            replyText ||
            replyText.trim().matches(Regex("""\d{4,8}"""))
        ) {
            return false
        }
        val sbn = runCatching { activeNotifications }
            .getOrNull().orEmpty()
            .firstOrNull { it.key == key } ?: return false
        return sendReply(sbn.notification, replyText)
    }

    /**
     * Sends an inline reply to the notification at [index] in the
     * most-recent-first summary list (same order as
     * [activeNotificationSummaries]).
     */
    fun replyByIndex(index: Int, replyText: String): Boolean {
        val summary = activeNotificationSummaries(MAX_LIMIT)
            .getOrNull(index) ?: return false
        return replyByKey(summary.key, replyText)
    }

    private fun sendReply(
        notification: Notification,
        replyText: String
    ): Boolean {
        val action = replyAction(notification) ?: return false
        val remoteInput = action.remoteInputs.firstOrNull() ?: return false
        return runCatching {
            val results = Bundle().apply {
                putCharSequence(remoteInput.resultKey, replyText)
            }
            val intent = Intent().apply {
                RemoteInput.addResultsToIntent(
                    arrayOf(remoteInput), this, results
                )
            }
            action.actionIntent.send(this, 0, intent)
            true
        }.getOrDefault(false)
    }

    /**
     * Opens one notification by system [key] via its content
     * intent (v1.5.20 notification_control). True only when the
     * PendingIntent was sent; the caller foreground-verifies.
     */
    fun openByKey(key: String): Boolean {
        val target = runCatching { activeNotifications }
            .getOrNull().orEmpty()
            .firstOrNull { it.key == key } ?: return false
        val pending = target.notification.contentIntent
            ?: return false
        return runCatching {
            pending.send()
            true
        }.getOrDefault(false)
    }

    /**
     * Dismisses one notification by system [key], verified: only
     * clearable notifications, and true only when the key is gone
     * from the active set afterwards (ongoing/OS-protected
     * notifications honestly report false).
     */
    fun dismissByKey(key: String): Boolean {
        val target = runCatching { activeNotifications }
            .getOrNull().orEmpty()
            .firstOrNull { it.key == key } ?: return false
        if (!target.isClearable) return false
        val cancelled = runCatching {
            cancelNotification(key)
            true
        }.getOrDefault(false)
        if (!cancelled) return false
        return runCatching { activeNotifications }
            .getOrNull().orEmpty()
            .none { it.key == key }
    }

    /** Dismisses the notification at summary [index], verified. */
    fun dismissByIndex(index: Int): Boolean {
        val summary = activeNotificationSummaries(MAX_LIMIT)
            .getOrNull(index) ?: return false
        if (!summary.isClearable) return false
        return dismissByKey(summary.key)
    }

    companion object {
        const val DEFAULT_LIMIT = 20
        const val MAX_LIMIT = 50

        /** Live service while notification access is granted. */
        @Volatile
        var instance: NovaNotificationService? = null
            private set

        /** True when the user has granted notification access. */
        fun isEnabled(context: Context): Boolean =
            NotificationManagerCompat
                .getEnabledListenerPackages(context)
                .contains(context.packageName)
    }
}
