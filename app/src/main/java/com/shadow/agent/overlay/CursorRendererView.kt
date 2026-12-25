package com.shadow.agent.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.sin

/**
 * Hardware-accelerated micro-pointer drawn at the tip of the overlay
 * window. The pointer itself is about 18dp: a slim arrow with a layered
 * offset shadow for depth, an optional reticle ring for the Precision
 * theme, a quiet pulsing ring while the agent is thinking, and expanding
 * hairline ripples where a tap lands.
 */
class CursorRendererView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density

    private var theme: CursorTheme = CursorTheme.MINIMAL_WHITE
    private var thinking: Boolean = false
    private var frameDelayMs: Long = 16L
    private val rippleStartTimes = ArrayList<Long>()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        isClickable = false
        isFocusable = false
    }

    fun setTheme(newTheme: CursorTheme) {
        theme = newTheme
        invalidate()
    }

    fun setThinking(isThinking: Boolean, fps: Int) {
        thinking = isThinking
        frameDelayMs = if (fps > 0) 1000L / fps else 16L
        invalidate()
    }

    fun triggerRipple() {
        rippleStartTimes.add(System.currentTimeMillis())
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.currentTimeMillis()
        val tipX = TIP_INSET_DP * density
        val tipY = TIP_INSET_DP * density

        drawRipples(canvas, tipX, tipY, now)
        if (theme == CursorTheme.PRECISION_RETICLE) {
            drawReticle(canvas, tipX, tipY)
        }
        if (thinking) {
            drawThinkingRing(canvas, tipX, tipY, now)
        }
        drawPointer(canvas, tipX, tipY)

        if (thinking || rippleStartTimes.isNotEmpty()) {
            postInvalidateDelayed(frameDelayMs)
        }
    }

    private fun pointerPath(tipX: Float, tipY: Float): Path {
        val size = POINTER_SIZE_DP * density
        return Path().apply {
            moveTo(tipX, tipY)
            lineTo(tipX, tipY + size)
            lineTo(tipX + size * 0.34f, tipY + size * 0.72f)
            lineTo(tipX + size * 0.52f, tipY + size * 1.08f)
            lineTo(tipX + size * 0.68f, tipY + size * 1.0f)
            lineTo(tipX + size * 0.5f, tipY + size * 0.66f)
            lineTo(tipX + size * 0.82f, tipY + size * 0.66f)
            close()
        }
    }

    private fun drawPointer(canvas: Canvas, tipX: Float, tipY: Float) {
        // Layered perspective shadow: two soft offset copies under the
        // pointer give depth without any glow.
        shadowPaint.color = theme.shadowColor
        canvas.save()
        canvas.translate(1.6f * density, 2.4f * density)
        canvas.drawPath(pointerPath(tipX, tipY), shadowPaint)
        canvas.restore()
        canvas.save()
        canvas.translate(0.8f * density, 1.2f * density)
        canvas.drawPath(pointerPath(tipX, tipY), shadowPaint)
        canvas.restore()

        fillPaint.color = theme.fillColor
        strokePaint.color = theme.strokeColor
        val path = pointerPath(tipX, tipY)
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, strokePaint)
    }

    private fun drawReticle(canvas: Canvas, tipX: Float, tipY: Float) {
        ringPaint.color = theme.ringColor
        ringPaint.alpha = 160
        val radius = 9f * density
        canvas.drawCircle(tipX, tipY, radius, ringPaint)
        val tick = 3.5f * density
        canvas.drawLine(tipX - radius - tick, tipY, tipX - radius + tick, tipY, ringPaint)
        canvas.drawLine(tipX + radius - tick, tipY, tipX + radius + tick, tipY, ringPaint)
        canvas.drawLine(tipX, tipY - radius - tick, tipX, tipY - radius + tick, ringPaint)
        canvas.drawLine(tipX, tipY + radius - tick, tipX, tipY + radius + tick, ringPaint)
        ringPaint.alpha = 255
    }

    private fun drawThinkingRing(
        canvas: Canvas,
        tipX: Float,
        tipY: Float,
        now: Long
    ) {
        val phase = (now % THINKING_PERIOD_MS).toFloat() / THINKING_PERIOD_MS
        val pulse = 0.5f + 0.5f * sin(phase * 2f * Math.PI.toFloat())
        ringPaint.color = theme.ringColor
        ringPaint.alpha = (70 + 90 * pulse).toInt()
        canvas.drawCircle(tipX, tipY, (7f + 3f * pulse) * density, ringPaint)
        ringPaint.alpha = 255
    }

    private fun drawRipples(
        canvas: Canvas,
        tipX: Float,
        tipY: Float,
        now: Long
    ) {
        val iterator = rippleStartTimes.iterator()
        while (iterator.hasNext()) {
            val startedAt = iterator.next()
            val progress = (now - startedAt).toFloat() / RIPPLE_DURATION_MS
            if (progress >= 1f) {
                iterator.remove()
                continue
            }
            ringPaint.color = theme.ringColor
            ringPaint.alpha = ((1f - progress) * 180).toInt()
            canvas.drawCircle(
                tipX,
                tipY,
                (4f + 20f * progress) * density,
                ringPaint
            )
        }
        ringPaint.alpha = 255
    }

    companion object {
        /** Overlay window size; the pointer tip sits at [TIP_INSET_DP]. */
        const val WINDOW_SIZE_DP = 64
        const val TIP_INSET_DP = 14f
        private const val POINTER_SIZE_DP = 18f
        private const val THINKING_PERIOD_MS = 1400L
        private const val RIPPLE_DURATION_MS = 450L
    }
}
