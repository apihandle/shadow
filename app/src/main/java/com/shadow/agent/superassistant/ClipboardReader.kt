package com.shadow.agent.superassistant

import android.content.ClipboardManager
import android.content.Context

/**
 * Explicit clipboard reads only. Nothing in this class observes the
 * clipboard or runs in the background: [readExplicit] is called only
 * when the user asks Nova to use what they copied, and the content is
 * passed through [SuperAssistantLogic.clipboardGuard] so OTPs, card
 * numbers and passwords are refused instead of read aloud or sent to
 * the model. Clipboard content is never persisted.
 */
class ClipboardReader(context: Context) {

    private val appContext = context.applicationContext

    /**
     * Result of an explicit read. Exactly one of [text] /
     * [blockedReason] is non-null.
     */
    data class ClipboardRead(
        val text: String?,
        val blockedReason: String?
    ) {
        val allowed: Boolean get() = text != null
    }

    fun readExplicit(): ClipboardRead {
        val manager = appContext.getSystemService(
            Context.CLIPBOARD_SERVICE
        ) as? ClipboardManager
            ?: return ClipboardRead(null, "Clipboard is unavailable.")
        val raw = runCatching {
            manager.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(appContext)
                ?.toString()
        }.getOrNull()
        if (raw.isNullOrEmpty()) {
            return ClipboardRead(null, "Clipboard is empty.")
        }
        val reason = SuperAssistantLogic.clipboardGuard(raw)
        if (reason != null) return ClipboardRead(null, reason)
        val capped = raw.take(MAX_CLIPBOARD_CHARS)
        // Defence in depth: redact anything the guard let through.
        return ClipboardRead(
            text = SuperAssistantLogic.redactNotificationText(capped),
            blockedReason = null
        )
    }

    companion object {
        const val MAX_CLIPBOARD_CHARS = 4_000
    }
}
