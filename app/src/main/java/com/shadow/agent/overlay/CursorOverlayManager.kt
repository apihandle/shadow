package com.shadow.agent.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.roundToInt

/**
 * Owns the cursor and Stop-pill overlay windows.
 *
 * The cursor window is `TYPE_ACCESSIBILITY_OVERLAY` with
 * `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN`, so
 * it can never block Shadow's own dispatched gestures. Movement is a
 * spring animation over the window position, frame-capped by the
 * hardware profile (30fps ECO, 60fps otherwise). The small Stop pill is
 * the only touchable overlay and exists only while the agent executes.
 *
 * [removeAll] detaches every view and cancels every animation; the
 * accessibility service calls it from both `onUnbind()` and `onDestroy()`.
 *
 * v1.5.18: cursor and Stop pill hold single-instance locks in
 * [OverlayVisibility] (never stacked, never re-shown in a
 * loop) and publish visibility there so the wake word
 * hard-pauses while an external overlay is on screen.
 * Transient tap pulses are not registered.
 */
class CursorOverlayManager(context: Context) {

    private val appContext: Context = context
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density

    /** Token ownership (v1.5.24): release only what we took. */
    private var ownsCursorToken = false
    private var ownsStopPillToken = false

    private var cursorView: CursorRendererView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var stopPillView: TextView? = null

    /** In-flight tap pulses, so [removeAll] can detach them too. */
    private val pulseViews = mutableSetOf<View>()
    private var springX: SpringAnimation? = null
    private var springY: SpringAnimation? = null

    /** Selected Cursor Style; styles the tap/swipe pulse too. */
    @Volatile
    private var currentTheme: CursorTheme = CursorTheme.MINIMAL_WHITE

    private var currentX: Int = 0
    private var currentY: Int = 0
    private var cursorFps: Int = 60

    /** Invoked when the user taps the floating Stop pill. */
    var onStopRequested: (() -> Unit)? = null

    fun show(theme: CursorTheme, fps: Int) {
        currentTheme = theme
        cursorFps = fps
        if (cursorView != null) {
            cursorView?.setTheme(theme)
            // Long agent run: keep the lease alive so the
            // token reaper never resumes wake over the cursor.
            if (ownsCursorToken) {
                OverlayVisibility.renew(
                    OverlayVisibility.TOKEN_CURSOR
                )
            }
            return
        }
        if (!OverlayVisibility.acquire(
                OverlayVisibility.TOKEN_CURSOR
            )
        ) {
            // Another cursor instance already holds the lock.
            return
        }
        ownsCursorToken = true
        val sizePx = (CursorRendererView.WINDOW_SIZE_DP * density).roundToInt()
        val view = CursorRendererView(appContext).apply {
            setTheme(theme)
        }
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = currentX - tipInsetPx()
            y = currentY - tipInsetPx()
        }
        val added = runCatching {
            windowManager.addView(view, params)
            true
        }.getOrDefault(false)
        if (!added) {
            ownsCursorToken = false
            OverlayVisibility.release(
                OverlayVisibility.TOKEN_CURSOR
            )
            return
        }
        cursorView = view
        cursorParams = params
    }

    fun setTheme(theme: CursorTheme) {
        currentTheme = theme
        cursorView?.setTheme(theme)
    }

    /**
     * 250 ms tap indicator at ([x], [y]) shown where a tap is
     * about to land (v1.5.16). Reuses [showPulse]: accessibility
     * overlay when available, application overlay when
     * SYSTEM_ALERT_WINDOW is granted, silently no-op when no
     * overlay route is permitted — the tap itself still lands.
     */
    fun showTapIndicator(x: Int, y: Int) {
        showPulse(x, y, TAP_INDICATOR_MS)
    }

    /**
     * Subtle non-blocking tap/swipe pulse at ([x], [y]), styled by
     * the selected Cursor Style. Uses the accessibility overlay
     * (no permission needed from the service); if that is refused
     * and SYSTEM_ALERT_WINDOW is granted, falls back to an
     * application overlay. No overlay permission at all = silently
     * skipped, the gesture itself still lands.
     */
    fun showPulse(x: Int, y: Int, durationMs: Long = PULSE_MS) {
        val sizePx = dp(56)
        val ring = View(appContext).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x00000000)
                setStroke(dp(2), currentTheme.ringColor)
            }
            alpha = 0.9f
            scaleX = 0.4f
            scaleY = 0.4f
        }
        fun params(type: Int) = WindowManager.LayoutParams(
            sizePx, sizePx, type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x - sizePx / 2
            this.y = y - sizePx / 2
        }
        val added = runCatching {
            windowManager.addView(ring, params(overlayWindowType()))
            true
        }.getOrDefault(false) || (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                Settings.canDrawOverlays(appContext) &&
                runCatching {
                    windowManager.addView(
                        ring,
                        params(
                            WindowManager.LayoutParams
                                .TYPE_APPLICATION_OVERLAY
                        )
                    )
                    true
                }.getOrDefault(false)
            )
        if (!added) return
        pulseViews += ring
        ring.animate()
            .scaleX(1.15f).scaleY(1.15f).alpha(0f)
            .setDuration(durationMs.coerceAtLeast(1L))
            .withEndAction {
                pulseViews -= ring
                runCatching { windowManager.removeView(ring) }
            }
            .start()
    }

    fun setThinking(thinking: Boolean) {
        if (ownsCursorToken) {
            OverlayVisibility.renew(
                OverlayVisibility.TOKEN_CURSOR
            )
        }
        cursorView?.setThinking(thinking, cursorFps)
    }

    fun triggerRipple() {
        cursorView?.triggerRipple()
    }

    /** Springs the pointer tip to screen coordinates ([x], [y]). */
    fun moveTo(x: Int, y: Int) {
        val view = cursorView ?: run {
            currentX = x
            currentY = y
            return
        }
        springX?.cancel()
        springY?.cancel()
        springX = SpringAnimation(view, windowXProperty(), x.toFloat()).apply {
            spring = SpringForce(x.toFloat()).apply {
                stiffness = SpringForce.STIFFNESS_MEDIUM
                dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY
            }
            start()
        }
        springY = SpringAnimation(view, windowYProperty(), y.toFloat()).apply {
            spring = SpringForce(y.toFloat()).apply {
                stiffness = SpringForce.STIFFNESS_MEDIUM
                dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY
            }
            start()
        }
        currentX = x
        currentY = y
    }

    fun showStopPill() {
        if (stopPillView != null) {
            if (ownsStopPillToken) {
                OverlayVisibility.renew(
                    OverlayVisibility.TOKEN_STOP_PILL
                )
            }
            return
        }
        if (!OverlayVisibility.acquire(
                OverlayVisibility.TOKEN_STOP_PILL
            )
        ) {
            return
        }
        ownsStopPillToken = true
        val pill = TextView(appContext).apply {
            text = "Stop"
            setTextColor(0xFFFAFAFA.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = GradientDrawable().apply {
                setColor(0xE6141416.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0xFF26262A.toInt())
            }
            setOnClickListener { onStopRequested?.invoke() }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        val added = runCatching {
            windowManager.addView(pill, params)
            true
        }.getOrDefault(false)
        if (!added) {
            ownsStopPillToken = false
            OverlayVisibility.release(
                OverlayVisibility.TOKEN_STOP_PILL
            )
            return
        }
        stopPillView = pill
    }

    fun hideStopPill() {
        val pill = stopPillView
        stopPillView = null
        if (pill != null) {
            runCatching { windowManager.removeView(pill) }
        }
        // Only release a token THIS manager acquired; an
        // unconditional release could steal another owner's
        // token and resume wake over its overlay.
        if (ownsStopPillToken) {
            ownsStopPillToken = false
            OverlayVisibility.release(
                OverlayVisibility.TOKEN_STOP_PILL
            )
        }
    }

    /** Detaches the cursor and Stop pill and cancels all animation. */
    fun removeAll() {
        springX?.cancel()
        springY?.cancel()
        springX = null
        springY = null
        pulseViews.toList().forEach { pulse ->
            pulse.animate().cancel()
            runCatching { windowManager.removeView(pulse) }
        }
        pulseViews.clear()
        hideStopPill()
        val view = cursorView
        cursorView = null
        cursorParams = null
        if (view != null) {
            runCatching { windowManager.removeView(view) }
        }
        if (ownsCursorToken) {
            ownsCursorToken = false
            OverlayVisibility.release(
                OverlayVisibility.TOKEN_CURSOR
            )
        }
    }

    private fun tipInsetPx(): Int =
        (CursorRendererView.TIP_INSET_DP * density).roundToInt()

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun windowXProperty(): FloatPropertyCompat<CursorRendererView> =
        object : FloatPropertyCompat<CursorRendererView>("windowX") {
            override fun getValue(view: CursorRendererView): Float =
                ((cursorParams?.x ?: 0) + tipInsetPx()).toFloat()

            override fun setValue(view: CursorRendererView, value: Float) {
                val params = cursorParams ?: return
                params.x = value.roundToInt() - tipInsetPx()
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }

    private fun windowYProperty(): FloatPropertyCompat<CursorRendererView> =
        object : FloatPropertyCompat<CursorRendererView>("windowY") {
            override fun getValue(view: CursorRendererView): Float =
                ((cursorParams?.y ?: 0) + tipInsetPx()).toFloat()

            override fun setValue(view: CursorRendererView, value: Float) {
                val params = cursorParams ?: return
                params.y = value.roundToInt() - tipInsetPx()
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        }

    companion object {
        /** Tap indicator lifetime (v1.5.16). */
        const val TAP_INDICATOR_MS = 250L

        /** Default swipe/long-press pulse lifetime. */
        const val PULSE_MS = 450L
    }
}
