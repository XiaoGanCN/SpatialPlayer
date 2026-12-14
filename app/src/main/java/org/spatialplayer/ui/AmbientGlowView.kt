package org.spatialplayer.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * The YouTube-style ambient wash.
 *
 * Two constraints shape this view:
 *
 *  1. Media3 draws into a `SurfaceView`, which is punched through the window. Anything composed
 *     *behind* that surface is hidden, so this view sits **above** the video instead of behind it.
 *  2. Consequently it cannot tint the picture itself. What it does is fill the empty space around
 *     the picture - the letterbox bands top and bottom in portrait, the pillarbox bars left and
 *     right in landscape - with a soft gradient of the colours sampled from the nearest edge of
 *     the frame. That is the part of the screen that would otherwise be dead black.
 *
 * Colours are pushed in by [setEdgeColors] from a PixelCopy sampler; this view only draws them,
 * easing between samples so the wash breathes instead of flickering.
 */
class AmbientGlowView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val ditherShader: android.graphics.RuntimeShader? = runCatching {
        android.graphics.RuntimeShader(
            """
            uniform float2 fromPt;
            uniform float2 toPt;
            uniform half4 nearColor;

            // Triangular PDF Interleaved Gradient Noise (TPDF IGN) eliminates 8-bit OLED banding
            // and variance stepping across dark-to-black fades while keeping pure black untouched.
            float ign(float2 p) {
                return fract(52.9829189 * fract(dot(p, float2(0.06711056, 0.00583715))));
            }

            float tpdf(float2 p) {
                return ign(p) + ign(p + float2(17.0, 31.0)) - 1.0;
            }

            half4 main(float2 coord) {
                float2 d = toPt - fromPt;
                float lenSq = max(dot(d, d), 1.0);
                float t = clamp(dot(coord - fromPt, d) / lenSq, 0.0, 1.0);
                // Smooth perceptual falloff instead of a hard linear cutoff.
                float eased = 1.0 - smoothstep(0.0, 1.0, t);
                eased *= eased;
                float a = float(nearColor.a) * eased;
                if (a <= 0.0005) return half4(0.0);
                float tailMask = smoothstep(0.0, 0.006, a);
                float3 chMask = smoothstep(0.0, 0.03, float3(nearColor.rgb)) * tailMask;
                float dither = tpdf(coord) * (2.0 / 255.0);
                float3 premul = float3(nearColor.rgb) * a;
                float3 rgb = clamp(premul + dither * chMask, 0.0, 1.0);
                float outA = clamp(max(a + dither * tailMask, max(rgb.r, max(rgb.g, rgb.b))), 0.0, 1.0);
                return half4(half3(rgb), half(outA));
            }
            """.trimIndent(),
        )
    }.getOrNull()

    /** The rectangle actually occupied by the picture, in this view's coordinates. */
    private var videoRect: Rect? = null

    internal var colorUpdates=0L;private set
    private var topColor = Color.TRANSPARENT
    private var bottomColor = Color.TRANSPARENT
    private var leftColor = Color.TRANSPARENT
    private var rightColor = Color.TRANSPARENT

    private var animatedTop = Color.TRANSPARENT
    private var animatedBottom = Color.TRANSPARENT
    private var animatedLeft = Color.TRANSPARENT
    private var animatedRight = Color.TRANSPARENT

    private var fromTop = Color.TRANSPARENT
    private var fromBottom = Color.TRANSPARENT
    private var fromLeft = Color.TRANSPARENT
    private var fromRight = Color.TRANSPARENT
    private val decelerate = DecelerateInterpolator()
    private val colorAnimator: ValueAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = DURATION_MS
        interpolator = decelerate
        addUpdateListener { animator ->
            val t = animator.animatedFraction
            animatedTop = blend(fromTop, topColor, t)
            animatedBottom = blend(fromBottom, bottomColor, t)
            animatedLeft = blend(fromLeft, leftColor, t)
            animatedRight = blend(fromRight, rightColor, t)
            invalidate()
        }
    }

    /** 0 = fully off, 1 = full strength. */
    var intensity: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    /** Master switch, wired to the user's ambient-glow toggle.
     *  Named `glowEnabled` rather than `enabled` because View already defines `setEnabled`. */
    var glowEnabled: Boolean = true
        set(value) {
            field = value
            if (!value) {
                colorAnimator.cancel()
                topColor = Color.TRANSPARENT
                bottomColor = Color.TRANSPARENT
                leftColor = Color.TRANSPARENT
                rightColor = Color.TRANSPARENT
                animatedTop = Color.TRANSPARENT
                animatedBottom = Color.TRANSPARENT
                animatedLeft = Color.TRANSPARENT
                animatedRight = Color.TRANSPARENT
            }
            invalidate()
        }

    /** Where the picture sits. Passing null means "unknown", and the wash fades out. */
    fun setVideoRect(rect: Rect?) {
        if (rect == videoRect) return
        videoRect = rect?.let { Rect(it) }
        invalidate()
    }

    /**
     * The rectangle the wash is currently drawing around, for the debug geometry probe.
     *
     * This is what a rotation has to keep in step with the player view: the wash is drawn *in the
     * bands this rect leaves empty*, so a rect left over from the previous orientation puts the glow
     * on top of the picture. Reported out of bounds three times, so it is measured rather than
     * eyeballed.
     */
    internal fun videoRectForTest(): Rect? = videoRect?.let { Rect(it) }

    private fun hasVisibleBands(): Boolean {
        val rect = videoRect ?: return false
        if (rect.isEmpty || width <= 0 || height <= 0) return false
        return rect.top > 0 || rect.bottom < height || rect.left > 0 || rect.right < width
    }

    private fun colorsClose(a: Int, b: Int): Boolean {
        return kotlin.math.abs(Color.red(a) - Color.red(b)) <= 3 &&
            kotlin.math.abs(Color.green(a) - Color.green(b)) <= 3 &&
            kotlin.math.abs(Color.blue(a) - Color.blue(b)) <= 3 &&
            kotlin.math.abs(Color.alpha(a) - Color.alpha(b)) <= 3
    }

    /** New edge samples. Colours are blended over [DURATION_MS] so the wash drifts. */
    fun setEdgeColors(top: Int, bottom: Int, left: Int, right: Int) {
        if (!glowEnabled) return
        colorUpdates++
        if (colorsClose(top, topColor) && colorsClose(bottom, bottomColor) &&
            colorsClose(left, leftColor) && colorsClose(right, rightColor)
        ) return
        topColor = top
        bottomColor = bottom
        leftColor = left
        rightColor = right
        if (!isShown || windowVisibility != VISIBLE || !hasVisibleBands()) {
            colorAnimator.cancel()
            animatedTop = top
            animatedBottom = bottom
            animatedLeft = left
            animatedRight = right
            return
        }
        startColorAnimation()
    }

    private fun startColorAnimation() {
        colorAnimator.cancel()
        fromTop = animatedTop
        fromBottom = animatedBottom
        fromLeft = animatedLeft
        fromRight = animatedRight
        colorAnimator.start()
    }

    private fun blend(from: Int, to: Int, t: Float): Int {
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).toInt()
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
        return Color.argb(
            a.coerceIn(0, 255),
            r.coerceIn(0, 255),
            g.coerceIn(0, 255),
            b.coerceIn(0, 255),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val rect = videoRect
        if (!glowEnabled || intensity <= 0f || rect == null || rect.isEmpty) return

        val alpha = (MAX_ALPHA * intensity).toInt().coerceIn(0, 255)
        val fade = (height * BAND_FRACTION).coerceAtLeast(1f)

        // Top band: colour bleeds upward from the top edge of the picture.
        val topBandHeight = rect.top
        if (topBandHeight > 0) {
            drawBand(
                canvas = canvas,
                fromY = rect.top.toFloat(),
                toY = (rect.top - fade).coerceAtLeast(0f),
                nearColor = animatedTop,
                alpha = alpha,
                horizontal = true,
            )
        }

        // Bottom band.
        val bottomBandHeight = height - rect.bottom
        if (bottomBandHeight > 0) {
            drawBand(
                canvas = canvas,
                fromY = rect.bottom.toFloat(),
                toY = (rect.bottom + fade).coerceAtMost(height.toFloat()),
                nearColor = animatedBottom,
                alpha = alpha,
                horizontal = true,
            )
        }

        // Left pillar box (landscape).
        val leftBandWidth = rect.left
        if (leftBandWidth > 0) {
            drawBand(
                canvas = canvas,
                fromY = rect.left.toFloat(),
                toY = (rect.left - fade).coerceAtLeast(0f),
                nearColor = animatedLeft,
                alpha = alpha,
                horizontal = false,
            )
        }

        // Right pillar box.
        val rightBandWidth = width - rect.right
        if (rightBandWidth > 0) {
            drawBand(
                canvas = canvas,
                fromY = rect.right.toFloat(),
                toY = (rect.right + fade).coerceAtMost(width.toFloat()),
                nearColor = animatedRight,
                alpha = alpha,
                horizontal = false,
            )
        }
    }

    /**
     * Draws one gradient band.
     *
     * @param horizontal true when [fromY]/[toY] are vertical screen coordinates (top/bottom bands),
     *                   false when they are horizontal ones (left/right bands).
     */
    private fun drawBand(
        canvas: Canvas,
        fromY: Float,
        toY: Float,
        nearColor: Int,
        alpha: Int,
        horizontal: Boolean,
    ) {
        if (fromY == toY) return
        val effectiveAlpha = alpha * Color.alpha(nearColor) / 255
        if (effectiveAlpha <= 0) return

        val agsl = ditherShader
        if (canvas.isHardwareAccelerated && agsl != null) {
            if (horizontal) {
                agsl.setFloatUniform("fromPt", 0f, fromY)
                agsl.setFloatUniform("toPt", 0f, toY)
            } else {
                agsl.setFloatUniform("fromPt", fromY, 0f)
                agsl.setFloatUniform("toPt", toY, 0f)
            }
            agsl.setFloatUniform(
                "nearColor",
                Color.red(nearColor) / 255f,
                Color.green(nearColor) / 255f,
                Color.blue(nearColor) / 255f,
                effectiveAlpha / 255f,
            )
            paint.shader = agsl
        } else {
            val near = withAlpha(nearColor, effectiveAlpha)
            val far = Color.TRANSPARENT
            paint.shader = if (horizontal) {
                LinearGradient(0f, fromY, 0f, toY, near, far, Shader.TileMode.CLAMP)
            } else {
                LinearGradient(fromY, 0f, toY, 0f, near, far, Shader.TileMode.CLAMP)
            }
        }
        if (horizontal) {
            val top = minOf(fromY, toY)
            val bottom = maxOf(fromY, toY)
            // Cover the full width, with a little horizontal overshoot so corners read solid.
            canvas.drawRect(-OVERDRAW, top, width + OVERDRAW, bottom, paint)
        } else {
            val left = minOf(fromY, toY)
            val right = maxOf(fromY, toY)
            canvas.drawRect(left, -OVERDRAW, right, height + OVERDRAW, paint)
        }
        paint.shader = null
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) {
            colorAnimator.cancel()
        }
    }

    override fun onDetachedFromWindow() {
        colorAnimator.cancel()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val DURATION_MS = 900L

        /**
         * Peak opacity of the wash, applied at the edge nearest the picture and fading to nothing
         * across the band. Higher values start to read as a grey panel rather than as light
         * spilling out of the frame.
         */
        const val MAX_ALPHA = 104

        /** How far the glow reaches into the empty band, as a fraction of screen height. */
        const val BAND_FRACTION = 0.30f

        /** Horizontal overshoot so gradient corners do not band. */
        const val OVERDRAW = 4f
    }
}
