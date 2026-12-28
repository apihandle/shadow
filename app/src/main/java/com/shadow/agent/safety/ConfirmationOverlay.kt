package com.shadow.agent.safety

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Touchable confirmation card shown over other apps when [SafetyGate]
 * returns [RiskLevel.CONFIRM_REQUIRED].
 *
 * The card states the exact planned action and the gate's reason, in the
 * matte monochrome style of the rest of Shadow. [requestApproval]
 * suspends until the user taps Approve or Cancel, and auto-cancels after
 * [TIMEOUT_MS] so an unattended phone never approves by default.
 */
class ConfirmationOverlay(context: Context) {

    private val appContext: Context = context
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    @Volatile
    private var cardView: View? = null

    @Volatile
    private var pendingDecision: CompletableDeferred<Boolean>? = null

    suspend fun requestApproval(
        actionDescription: String,
        targetLabel: String,
        verdict: SafetyVerdict
    ): Boolean {
        dismiss()
        val decision = CompletableDeferred<Boolean>()
        pendingDecision = decision
        withContext(Dispatchers.Main) {
            showCard(actionDescription, targetLabel, verdict, decision)
        }
        val approved = withTimeoutOrNull(TIMEOUT_MS) { decision.await() } ?: false
        withContext(Dispatchers.Main) {
            removeCard()
        }
        pendingDecision = null
        return approved
    }

    /** Removes the card and resolves any pending request as cancelled. */
    fun dismiss() {
        pendingDecision?.complete(false)
        pendingDecision = null
        removeCard()
    }

    private fun showCard(
        actionDescription: String,
        targetLabel: String,
        verdict: SafetyVerdict,
        decision: CompletableDeferred<Boolean>
    ) {
        val density = appContext.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val card = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(COLOR_SURFACE)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), COLOR_BORDER)
            }
        }
        card.addView(TextView(appContext).apply {
            text = "Nova needs your approval"
            setTextColor(COLOR_TEXT)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(appContext).apply {
            text = buildString {
                append(actionDescription)
                if (targetLabel.isNotBlank()) {
                    append("\nTarget: $targetLabel")
                }
                append("\n${verdict.reason}.")
            }
            setTextColor(COLOR_SECONDARY)
            textSize = 14f
            setPadding(0, dp(8), 0, dp(16))
        })

        val buttons = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        buttons.addView(Button(appContext).apply {
            text = "Cancel"
            setTextColor(COLOR_TEXT)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), COLOR_BORDER)
            }
            setOnClickListener { decision.complete(false) }
        })
        buttons.addView(Button(appContext).apply {
            text = "Approve"
            setTextColor(Color.BLACK)
            background = GradientDrawable().apply {
                setColor(COLOR_TEXT)
                cornerRadius = dp(10).toFloat()
            }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.marginStart = dp(12)
            layoutParams = params
            setOnClickListener { decision.complete(true) }
        })
        card.addView(buttons)

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            width = (appContext.resources.displayMetrics.widthPixels * 0.86f).toInt()
        }
        windowManager.addView(card, layoutParams)
        // Tier-2 prompt cue (v1.5.12): permission-free semantic
        // haptic so the user notices the confirmation card.
        com.shadow.agent.core.NovaHapticsController
            .tier2Prompt(card)
        cardView = card
    }

    private fun removeCard() {
        val view = cardView ?: return
        cardView = null
        runCatching { windowManager.removeView(view) }
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        }

    companion object {
        private const val TIMEOUT_MS = 60_000L
        private const val COLOR_SURFACE = 0xFF141416.toInt()
        private const val COLOR_BORDER = 0xFF26262A.toInt()
        private const val COLOR_TEXT = 0xFFFAFAFA.toInt()
        private const val COLOR_SECONDARY = 0xFF8E8E93.toInt()
    }
}
