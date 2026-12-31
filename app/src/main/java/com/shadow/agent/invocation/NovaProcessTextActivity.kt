package com.shadow.agent.invocation

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.shadow.agent.ShadowApplication
import com.shadow.agent.ui.theme.AppearanceMode
import com.shadow.agent.ui.theme.ShadowTheme
import kotlinx.coroutines.launch

/**
 * "Ask Nova" text-selection action (v1.5.4): appears beside
 * Copy/Paste whenever the user highlights text in any app
 * (ACTION_PROCESS_TEXT, text/plain). Translucent Mini Orb sheet,
 * singleTop + excludeFromRecents, zero Accessibility/clipboard.
 *
 * Input is capped at 4,000 chars and OTP/card-redacted before it
 * can reach Gemini. Read-only selections get Explain / Translate /
 * Fact-check chips; editable selections also get Rewrite, whose
 * result is returned via setResult only after the user explicitly
 * taps "Use this text".
 */
class NovaProcessTextActivity : androidx.appcompat.app.AppCompatActivity() {

    private var sanitized by mutableStateOf(
        TextShareLogic.Sanitized("", false, false)
    )
    private var readonly by mutableStateOf(true)
    private var status by mutableStateOf<String?>(null)
    private var replyBaseline by mutableStateOf<Int?>(null)
    private var rewriteMode by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        val container = (application as ShadowApplication).container
        setContent {
            val messages by container.geminiLiveClient.messages
                .collectAsState()
            val baseline = replyBaseline
            val reply = if (baseline == null) {
                null
            } else {
                // Recompute on every transcript update.
                messages.size
                latestReplyAfter(container, baseline)
            }
            val approveLabel = if (rewriteMode &&
                TextShareLogic.rewriteResult(
                    readonly, userApproved = true, reply
                ) != null
            ) {
                "Use this text"
            } else {
                null
            }
            ShadowTheme(appearance = AppearanceMode.DARK) {
                TextShareSheet(
                    title = "Ask Nova",
                    preview = sanitized.text,
                    status = status,
                    reply = reply,
                    chips = if (sanitized.isUsable) {
                        TextShareLogic.actionsFor(readonly).map {
                            action ->
                            action.label to { onAction(action) }
                        }
                    } else {
                        emptyList()
                    },
                    approveLabel = approveLabel,
                    onApprove = { approveRewrite(reply) },
                    onDismiss = { finish() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        // Exported activity: only the real PROCESS_TEXT
        // action carries text, and nothing is sent to Gemini
        // until the user taps an action chip below.
        val raw = if (
            intent?.action == Intent.ACTION_PROCESS_TEXT
        ) {
            intent.getCharSequenceExtra(
                Intent.EXTRA_PROCESS_TEXT
            )?.toString()
        } else {
            null
        }
        readonly = intent?.getBooleanExtra(
            Intent.EXTRA_PROCESS_TEXT_READONLY, true
        ) ?: true
        sanitized = TextShareLogic.sanitize(raw)
        replyBaseline = null
        rewriteMode = false
        status = when {
            !sanitized.isUsable ->
                "Koi text select nahi hua."
            sanitized.redacted ->
                "Sensitive hissa (OTP/card) hata diya gaya hai."
            sanitized.truncated ->
                "Text lamba tha, pehle 4,000 characters liye."
            else ->
                "Gemini ko bhejne ke liye ek action chuno."
        }
    }

    private fun onAction(action: TextShareLogic.ProcessTextAction) {
        val container = (application as ShadowApplication).container
        if (!container.apiKeyStore.hasApiKey()) {
            status = "Pehle Nova me apni Gemini API key add karo."
            return
        }
        rewriteMode =
            action == TextShareLogic.ProcessTextAction.REWRITE
        status = "Nova soch raha hai..."
        replyBaseline = container.geminiLiveClient.messages.value.size
        val prompt = TextShareLogic.promptFor(action, sanitized.text)
        lifecycleScope.launch {
            if (ensureLiveConnected(container, studyMode = false)) {
                status = null
                container.geminiLiveClient.sendText(prompt)
            } else {
                status = "Connect nahi ho paya. Internet check " +
                    "karke dobara try karo."
            }
        }
    }

    private fun approveRewrite(reply: String?) {
        val result = TextShareLogic.rewriteResult(
            readonly, userApproved = true, reply
        ) ?: return
        setResult(
            Activity.RESULT_OK,
            Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, result)
        )
        finish()
    }
}
