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
import android.util.Log
import android.widget.TextView
import com.shadow.agent.overlay.OverlaySheetLogic
import com.shadow.agent.overlay.OverlayVisibility
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
 *
 * v1.5.18: the external sheet is NEVER shown while MainActivity
 * is in the foreground (in-app UI owns the interaction there;
 * an external sheet over Nova herself stacked/looped), and a
 * single-instance lock ([OverlayVisibility]) means a second
 * concurrent request can never stack another sheet. Both
 * blocks fail closed (return false = not approved), never
 * approve by default. While the sheet is visible the wake
 * word is hard-paused via [OverlayVisibility.visible].
 */
class ConfirmationOverlay(context: Context) {

    private val appContext: Context = context
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    @Volatile
    private var cardView: View? = null

    @Volatile
    private var pendingDecision: CompletableDeferred<Boolean>? = null

    private val lock = Any()

    suspend fun requestApproval(
        actionDescription: String,
        targetLabel: String,
        verdict: SafetyVerdict
    ): Boolean {
        // Single-instance + foreground gate, fail closed.
        val gate = OverlaySheetLogic.decide(
            mainActivityForeground =
                OverlayVisibility.mainActivityForeground.value,
            sheetAlreadyVisible = OverlayVisibility.isHeld(
                OverlayVisibility.TOKEN_CONFIRMATION
            )
        )
        if (gate != OverlaySheetLogic.Decision.SHOW ||
            !OverlayVisibility.acquire(
                OverlayVisibility.TOKEN_CONFIRMATION
            )
        ) {
            Log.w(TAG, "confirmation sheet blocked: $gate")
            return false
        }
        val decision = CompletableDeferred<Boolean>()
        pendingDecision = decision
        try {
            withContext(Dispatchers.Main) {
                showCard(
                    actionDescription, targetLabel, verdict, decision
                )
            }
            return withTimeoutOrNull(TIMEOUT_MS) {
                decision.await()
            } ?: false
        } finally {
            // Only the still-current request cleans up: if
            // dismiss() already resolved this one and a newer
            // sheet took the lock, never remove/release theirs.
            val stillCurrent = synchronized(lock) {
                if (pendingDecision === decision) {
                    pendingDecision = null
                    true
                } else {
                    false
                }
            }
            if (stillCurrent) {
                // Bug #12 (v1.5.22): cleanup in NonCancellable.
                // A cancelled requestApproval coroutine made
                // withContext(Main) throw CancellationException
                // here, skipping release() below — the token
                // leaked, OverlayVisibility.visible stayed true
                // forever, and wake word stayed hard-paused.
                withContext(NonCancellable + Dispatchers.Main) {
                    removeCard()
                }
                OverlayVisibility.release(
                    OverlayVisibility.TOKEN_CONFIRMATION
                )
            }
        }
    }

    /**
     * Removes the card and resolves any pending request as
     * cancelled. Ownership-guarded (v1.5.24): a dismiss with
     * nothing pending and no card showing is a NO-OP — the
     * old unconditional release could steal a NEWER sheet's
     * token (wake resuming over a visible confirmation), and
     * symmetrically a leaked token now expires via its
     * OverlayVisibility lease instead of pausing forever.
     */
    fun dismiss() {
        val pending = synchronized(lock) {
            val current = pendingDecision
            pendingDecision = null
            current
        }
        if (pending == null && cardView == null) return
        pending?.complete(false)
        removeCard()
        OverlayVisibility.release(
            OverlayVisibility.TOKEN_CONFIRMATION
        )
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
        val added = runCatching {
            windowManager.addView(card, layoutParams)
            true
        }.onFailure {
            Log.e(TAG, "confirmation sheet addView failed", it)
        }.getOrDefault(false)
        if (!added) {
            // No overlay route: fail closed, never hang/approve.
            decision.complete(false)
            return
        }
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
        private const val TAG = "ConfirmationOverlay"
        private const val TIMEOUT_MS = 60_000L
        private const val COLOR_SURFACE = 0xFF141416.toInt()
        private const val COLOR_BORDER = 0xFF26262A.toInt()
        private const val COLOR_TEXT = 0xFFFAFAFA.toInt()
        private const val COLOR_SECONDARY = 0xFF8E8E93.toInt()
    }
}
