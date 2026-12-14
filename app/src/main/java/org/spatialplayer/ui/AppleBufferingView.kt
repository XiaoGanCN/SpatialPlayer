package org.spatialplayer.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin

/**
 * Compact Apple-style 8-segment radial activity indicator paired with a slim buffering progress bar.
 * Wears the production Liquid Glass material (`R.id.glass_role_panel`) as its background pill and
 * runs its animation only while visible and attached so idle playback costs nothing.
 */
class AppleBufferingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val spokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3f * density
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x38FFFFFF
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF2FFFFFF.toInt()
        style = Paint.Style.FILL
    }

    private val trackRect = RectF()
    private val fillRect = RectF()

    private var activeStep = 0
    private var sweepFraction = 0f
    private var bufferingRequested = false
    private var showPending = false

    /** Buffered progress in `[0, 1]`, or negative when indeterminate. */
    private var progress: Float = -1f

    private val showRunnable = Runnable {
        showPending = false
        if (!bufferingRequested || !isAttachedToWindow) return@Runnable
        if (visibility != VISIBLE) {
            GlassBackdrop.wakeVideo(this)
            alpha = 0f
            visibility = VISIBLE
            animate().setListener(null).cancel()
            animate().alpha(1f).setDuration(160L).start()
        }
        syncAnimation()
    }

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 800L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { anim ->
            val f = anim.animatedFraction
            val step = (f * SEGMENTS).toInt() % SEGMENTS
            sweepFraction = f
            if (step != activeStep || progress < 0f) {
                activeStep = step
                invalidate()
            }
        }
    }

    init {
        isClickable = false
        isFocusable = false
        contentDescription = "Buffering"
    }

    fun setBufferProgress(fraction: Float?) {
        val next = fraction?.coerceIn(0f, 1f) ?: -1f
        if (next == progress) return
        progress = next
        if (visibility == VISIBLE) invalidate()
    }

    fun setBuffering(active: Boolean) {
        bufferingRequested = active
        if (active) {
            if (visibility == VISIBLE || showPending) return
            showPending = true
            postDelayed(showRunnable, SHOW_DELAY_MS)
        } else {
            if (showPending) {
                removeCallbacks(showRunnable)
                showPending = false
            }
            animate().setListener(null).cancel()
            if (visibility != GONE) {
                visibility = GONE
            }
            alpha = 1f
            syncAnimation()
        }
    }

    private fun syncAnimation() {
        val shouldRun = isAttachedToWindow && visibility == VISIBLE && windowVisibility == VISIBLE
        if (shouldRun && !animator.isRunning) {
            animator.start()
        } else if (!shouldRun && animator.isRunning) {
            animator.cancel()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (bufferingRequested && visibility != VISIBLE && !showPending) {
            showPending = true
            postDelayed(showRunnable, SHOW_DELAY_MS)
        }
        syncAnimation()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(showRunnable)
        showPending = false
        animate().setListener(null).cancel()
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimation()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncAnimation()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = (124f * density).toInt()
        val desiredH = (82f * density).toInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Apple-style 8-segment radial spinner drawn over the Liquid Glass pill background.
        val cx = w * 0.5f
        val cy = 32f * density
        val innerR = 6.5f * density
        val outerR = 14.5f * density
        for (i in 0 until SEGMENTS) {
            val angleRad = Math.toRadians(i * (360.0 / SEGMENTS) - 90.0)
            val cosA = cos(angleRad).toFloat()
            val sinA = sin(angleRad).toFloat()
            val distanceBehind = (activeStep - i + SEGMENTS) % SEGMENTS
            val alphaFraction = 1f - (distanceBehind.toFloat() / SEGMENTS) * 0.78f
            spokePaint.alpha = (alphaFraction * 255f).toInt().coerceIn(52, 255)
            canvas.drawLine(
                cx + innerR * cosA,
                cy + innerR * sinA,
                cx + outerR * cosA,
                cy + outerR * sinA,
                spokePaint,
            )
        }

        // Slim rounded buffering progress bar directly beneath the 8-segment spinner.
        val barMargin = 20f * density
        val barHeight = 4f * density
        val barTop = h - 20f * density
        val barRadius = barHeight * 0.5f
        trackRect.set(barMargin, barTop, w - barMargin, barTop + barHeight)
        canvas.drawRoundRect(trackRect, barRadius, barRadius, trackPaint)

        val barWidth = trackRect.width()
        if (progress >= 0f) {
            val fillW = (barWidth * progress).coerceAtLeast(barHeight)
            fillRect.set(
                trackRect.left,
                trackRect.top,
                (trackRect.left + fillW).coerceAtMost(trackRect.right),
                trackRect.bottom,
            )
            canvas.drawRoundRect(fillRect, barRadius, barRadius, fillPaint)
        } else {
            val segW = barWidth * 0.36f
            val travel = barWidth + segW
            val left = (trackRect.left - segW + travel * sweepFraction).coerceIn(trackRect.left, trackRect.right)
            val right = (trackRect.left + travel * sweepFraction).coerceIn(trackRect.left, trackRect.right)
            if (right > left) {
                fillRect.set(left, trackRect.top, right, trackRect.bottom)
                canvas.drawRoundRect(fillRect, barRadius, barRadius, fillPaint)
            }
        }
    }

    private companion object {
        const val SEGMENTS = 8
        const val SHOW_DELAY_MS = 500L
    }
}
