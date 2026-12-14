package org.spatialplayer.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Scales and magnetically drags the complete native control around its center, matching
 * Kyant0's `LiquidButton` jelly physics (`spring(dampingRatio = 0.5f, stiffness = 300f)`).
 *
 * Stationary presses produce pure uniform centered scaling (`scaleX == scaleY`, `translation == 0`);
 * dragging stretches and glides the glass with damped `tanh` resistance, lifts Z-order above
 * sibling controls so dragged buttons never slide underneath neighbors, and springs back smoothly.
 */
internal class GlassPressMotion(private val view: View) {
    private val density = view.resources.displayMetrics.density
    private var progress = 0f
    private var dragX = 0f
    private var dragY = 0f
    private var dragStretchFactor = 1f
    private var startRawX = 0f
    private var startRawY = 0f
    private var dragging = false
    private var liftedZ = false
    private var baseTranslationZ = 0f

    // Reusable animator state so repeated presses allocate zero ValueAnimators / listeners.
    private var animatingRelease = false
    private var animFromProgress = 0f
    private var animFromDragX = 0f
    private var animFromDragY = 0f
    private var animCanceled = false

    private val animator: ValueAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        addUpdateListener { anim ->
            val v = anim.animatedValue as Float
            if (animatingRelease) {
                val remain = 1f - v
                progress = animFromProgress * remain
                dragX = animFromDragX * remain
                dragY = animFromDragY * remain
                // Keep directional drag stretch fading monotonically to 0 so negative spring
                // overshoot in position does not cause a secondary scale pop on circles.
                dragStretchFactor = remain.coerceAtLeast(0f)
            } else {
                progress = animFromProgress + (1f - animFromProgress) * v
            }
            applyTransform()
        }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) {
                animCanceled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (animatingRelease && !animCanceled && !dragging) {
                    progress = 0f
                    dragX = 0f
                    dragY = 0f
                    dragStretchFactor = 1f
                    view.scaleX = 1f
                    view.scaleY = 1f
                    view.translationX = 0f
                    view.translationY = 0f
                    restoreZOrder()
                    GlassBackdrop.materialChanged(view)
                }
            }
        })
    }

    init {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                resetImmediate()
            }
        })
    }

    fun onDown(rawX: Float, rawY: Float) {
        if (!view.isAttachedToWindow || view.height <= 0) return
        startRawX = rawX
        startRawY = rawY
        dragging = true
        dragX = 0f
        dragY = 0f
        dragStretchFactor = 1f
        liftAboveSiblings()
        animatePressIn()
    }

    fun onMove(rawX: Float, rawY: Float) {
        if (!dragging || !view.isAttachedToWindow || view.height <= 0) return
        dragX = rawX - startRawX
        dragY = rawY - startRawY
        dragStretchFactor = 1f
        applyTransform()
    }

    fun onRelease(canceled: Boolean) {
        dragging = false
        if (!view.isAttachedToWindow || view.height <= 0) {
            resetImmediate()
            return
        }
        animator.cancel()
        animatingRelease = true
        animCanceled = false
        animFromProgress = progress
        animFromDragX = dragX
        animFromDragY = dragY
        animator.duration = if (canceled) CANCEL_DURATION_MS else RELEASE_DURATION_MS
        animator.interpolator = if (canceled) CANCEL_INTERPOLATOR else RELEASE_SPRING
        animator.setFloatValues(0f, 1f)
        animator.start()
    }

    fun setPressed(pressed: Boolean) {
        if (pressed) {
            dragging = false
            dragX = 0f
            dragY = 0f
            dragStretchFactor = 1f
            liftAboveSiblings()
            animatePressIn()
        } else {
            onRelease(canceled = false)
        }
    }

    private fun liftAboveSiblings() {
        if (!liftedZ) {
            baseTranslationZ = view.translationZ
            liftedZ = true
            view.translationZ = baseTranslationZ + 12f * density
        }
    }

    private fun restoreZOrder() {
        if (liftedZ) {
            liftedZ = false
            view.translationZ = baseTranslationZ
        }
    }

    private fun animatePressIn() {
        if (!view.isAttachedToWindow || view.height <= 0) return
        animator.cancel()
        animatingRelease = false
        animCanceled = false
        animFromProgress = progress
        animator.duration = PRESS_DURATION_MS
        animator.interpolator = PRESS_SPRING
        animator.setFloatValues(0f, 1f)
        animator.start()
    }

    private fun applyTransform() {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val maxDelta = minOf(4f * density / h, 12f * density / w)
        val baseScale = 1f + maxDelta * progress

        val minDim = minOf(w, h)
        val maxDim = maxOf(w, h)
        val initialDerivative = 0.05f
        val tx = minDim * tanh((initialDerivative * dragX / minDim).toDouble()).toFloat()
        val ty = minDim * tanh((initialDerivative * dragY / minDim).toDouble()).toFloat()

        val dragScaleX: Float
        val dragScaleY: Float
        if (dragStretchFactor > 0.001f && (abs(dragX) > 0.5f || abs(dragY) > 0.5f)) {
            val offsetAngle = atan2(dragY, dragX)
            val maxDragScale = minOf(4f * density / h, 12f * density / w)
            dragScaleX = (maxDragScale * abs(cos(offsetAngle) * dragX / maxDim) * (w / h).coerceAtMost(1f))
                .coerceAtMost(maxDragScale * 2.5f) * dragStretchFactor
            dragScaleY = (maxDragScale * abs(sin(offsetAngle) * dragY / maxDim) * (h / w).coerceAtMost(1f))
                .coerceAtMost(maxDragScale * 2.5f) * dragStretchFactor
        } else {
            dragScaleX = 0f
            dragScaleY = 0f
        }

        view.pivotX = w * 0.5f
        view.pivotY = h * 0.5f
        view.translationX = tx
        view.translationY = ty
        view.scaleX = baseScale + dragScaleX
        view.scaleY = baseScale + dragScaleY
        view.invalidate()
        GlassBackdrop.materialChanged(view)
    }

    private fun resetImmediate() {
        animator.cancel()
        dragging = false
        animatingRelease = false
        progress = 0f
        dragX = 0f
        dragY = 0f
        dragStretchFactor = 1f
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationX = 0f
        view.translationY = 0f
        restoreZOrder()
    }

    private companion object {
        const val PRESS_DURATION_MS = 460L
        const val RELEASE_DURATION_MS = 680L
        const val CANCEL_DURATION_MS = 120L

        // Exact analytical step response of spring(dampingRatio = 0.5f, stiffness = 300f):
        //   zeta * omega_0 = 0.5 * sqrt(300) = 8.660254 rad/s
        //   omega_d        = sqrt(300) * sqrt(1 - 0.25) = 15.0 rad/s
        //   zeta / sqrt(1 - zeta^2) = 1 / sqrt(3) = 0.5773503
        private fun springInterpolator(totalSec: Float): Interpolator = Interpolator { t ->
            if (t >= 1f) {
                1f
            } else {
                val u = t * totalSec
                1f - exp(-8.660254f * u) * (cos(15f * u) + 0.5773503f * sin(15f * u))
            }
        }

        val PRESS_SPRING = springInterpolator(PRESS_DURATION_MS / 1000f)
        val RELEASE_SPRING = springInterpolator(RELEASE_DURATION_MS / 1000f)
        val CANCEL_INTERPOLATOR = DecelerateInterpolator(2f)
    }
}
