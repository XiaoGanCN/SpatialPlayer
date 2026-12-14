package org.spatialplayer.ui.backdrop

import android.animation.ValueAnimator
import android.graphics.BlendMode
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.view.View
import android.view.animation.Interpolator
import org.spatialplayer.ui.GlassBackdrop
import org.spatialplayer.ui.GlassStyle
import org.spatialplayer.ui.LightSourceController
import org.spatialplayer.ui.SmoothCorners
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * Direct native HWUI renderer executing the exact Kyant0 `backdrop:1.0.6` Liquid Glass optics
 * (vibrancy → Gaussian blur → 7-tap chromatic-dispersion refraction lens → G2 contour clip →
 * tint/body/dim → directional AGSL specular rim → interactive press glow) with ZERO Compose
 * `AbstractComposeView` / `Composition` / `Recomposer` / `DecorView` overhead per pane.
 *
 * Splitting `backdropNode` (blur + refraction), `highlightNode` (gravity-lit rim), and the
 * transient `pressOverlay` lets tilting the phone update only the specular rim without re-running
 * blur/refraction, and lets stationary panes blit from cached GPU textures in a single quad draw
 * while unrelated UI animates at 120 Hz.
 */
internal class DirectGlassRenderer(
    private val owner: View,
    initialStyle: GlassStyle,
) {
    companion object {
        private val renderers = IdentityHashMap<View, DirectGlassRenderer>()

        // Exact Kyant0 ColorFilterKt.VibrantColorFilter (brightness=0, contrast=1, saturation=1.5).
        private val vibrantEffect: RenderEffect by lazy {
            val invSat = 1f - 1.5f
            val r = 0.213f * invSat
            val g = 0.715f * invSat
            val b = 0.072f * invSat
            val cm = ColorMatrix(
                floatArrayOf(
                    r + 1.5f, g, b, 0f, 0f,
                    r, g + 1.5f, b, 0f, 0f,
                    r, g, b + 1.5f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(cm))
        }

        // Cache blur-on-vibrancy chains by quantized quarter-pixel radius across all panes.
        private val blurCache = HashMap<Int, RenderEffect>()
        private fun blurOnVibrancy(radiusPx: Float): RenderEffect {
            val key = (radiusPx * 4f).toInt().coerceAtLeast(1)
            return blurCache.getOrPut(key) {
                val r = key / 4f
                RenderEffect.createBlurEffect(r, r, vibrantEffect, Shader.TileMode.CLAMP)
            }
        }

        // Exact Kyant0 backdrop:1.0.6 shaders — compiled ONCE per process on the UI thread instead
        // of once per glass pane on every screen and sheet open.
        private val lensShader: RuntimeShader by lazy {
            RuntimeShader(LENS_DISPERSION_AGSL)
        }
        private val highlightShader: RuntimeShader by lazy {
            RuntimeShader(DEFAULT_HIGHLIGHT_AGSL)
        }
        private val pressGlowShader: RuntimeShader by lazy {
            RuntimeShader(PRESS_GLOW_AGSL)
        }

        private const val LIGHT_ANGLE_THRESHOLD_DEG = 0.8f
        private const val PRESS_DURATION_MS = 460L
        private const val RELEASE_DURATION_MS = 280L

        // Exact Kyant0 spring(dampingRatio = 0.5f, stiffness = 300f) step response for press-in;
        // monotonic decelerate on release so press highlight fades out once without rebounding.
        private fun springInterpolator(totalSec: Float): Interpolator = Interpolator { t ->
            if (t >= 1f) {
                1f
            } else {
                val u = t * totalSec
                1f - exp(-8.660254f * u) * (cos(15f * u) + 0.5773503f * sin(15f * u))
            }
        }

        private val PRESS_SPRING = springInterpolator(PRESS_DURATION_MS / 1000f)
        private val RELEASE_INTERPOLATOR = android.view.animation.DecelerateInterpolator(2f)

        // Exact Kyant0 backdrop:1.0.6 RoundedRectRefractionWithDispersionShaderString (Apache-2.0).
        private const val LENS_DISPERSION_AGSL = """
uniform shader content;

uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
uniform float chromaticAberration;

float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        if (coord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (coord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);

    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);

    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));

    float2 refractedCoord = coord + d * grad;
    float dispersionIntensity = chromaticAberration * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));
    float2 dispersedCoord = d * grad * dispersionIntensity;

    half4 color = half4(0.0);

    half4 red = content.eval(refractedCoord + dispersedCoord);
    color.r += red.r / 3.5;
    color.a += red.a / 7.0;

    half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));
    color.r += orange.r / 3.5;
    color.g += orange.g / 7.0;
    color.a += orange.a / 7.0;

    half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));
    color.r += yellow.r / 3.5;
    color.g += yellow.g / 3.5;
    color.a += yellow.a / 7.0;

    half4 green = content.eval(refractedCoord);
    color.g += green.g / 3.5;
    color.a += green.a / 7.0;

    half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));
    color.g += cyan.g / 3.5;
    color.b += cyan.b / 3.0;
    color.a += cyan.a / 7.0;

    half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));
    color.b += blue.b / 3.0;
    color.a += blue.a / 7.0;

    half4 purple = content.eval(refractedCoord - dispersedCoord);
    color.r += purple.r / 7.0;
    color.b += purple.b / 3.0;
    color.a += purple.a / 7.0;

    return color;
}"""

        // Exact Kyant0 backdrop:1.0.6 DefaultHighlightShaderString (Apache-2.0).
        private const val DEFAULT_HIGHLIGHT_AGSL = """
uniform float2 size;
uniform float4 cornerRadii;
layout(color) uniform half4 color;
uniform float angle;
uniform float falloff;

float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        if (coord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (coord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = coord - halfSize;
    float radius = radiusAt(coord, cornerRadii);

    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);
    float2 normal = float2(cos(angle), sin(angle));
    float d = dot(grad, normal);
    float intensity = pow(abs(d), falloff);
    return color * intensity;
}"""

        private const val PRESS_GLOW_AGSL = """
uniform float2 size;
uniform float glowAlpha;
uniform float radius;
uniform float2 position;

half4 main(float2 coord) {
    float dist = distance(coord, position);
    float intensity = 1.0 - smoothstep(radius * 0.5, radius, dist);
    half a = half(glowAlpha * intensity);
    return half4(a, a, a, a);
}"""

        fun prepareTree(root: View) {
            val node = RenderNode("prepare-direct-glass")
            val canvas = node.beginRecording(root.width.coerceAtLeast(1), root.height.coerceAtLeast(1))
            try {
                for ((owner, renderer) in renderers.entries.toList()) {
                    var parent: View? = owner
                    while (parent != null && parent !== root) parent = parent.parent as? View
                    if (parent === root && owner.width > 0 && owner.height > 0) {
                        renderer.draw(canvas)
                    }
                }
            } finally {
                node.endRecording()
                node.discardDisplayList()
            }
        }

        fun invalidate(view: View): Boolean {
            val r = renderers[view] ?: return false
            r.refresh()
            return true
        }

        fun invalidatePosition(view: View): Boolean {
            val r = renderers[view] ?: return false
            r.owner.invalidate()
            return true
        }

        fun invalidateMoved(view: View) {
            renderers[view]?.checkPosition()
        }

        fun invalidateLight(view: View): Boolean {
            val r = renderers[view] ?: return false
            r.refreshLight()
            return true
        }
    }

    private var density = owner.resources.displayMetrics.density
    private var style: GlassStyle = initialStyle
    private var released = false
    private var wasVisible = false
    private var angleDeg = LightSourceController.DEFAULT_ANGLE_DEG

    // Layered GPU RenderNodes:
    //   sourceNode (scene backdrop)
    //     -> effectNode (RenderEffect: vibrancy + blur + 7-tap chromatic lens)
    //       -> surfaceNode (G2 clip + effectNode + tint/body/dim, cached as GPU compositing layer)
    //   highlightNode (G2 stroke with Kyant0 DefaultHighlightShader, cached with BlendMode.PLUS)
    private val sourceNode = RenderNode("glass-src")
    private val effectNode = RenderNode("glass-fx")
    private val surfaceNode = RenderNode("glass-surface")
    private val highlightNode = RenderNode("glass-rim")

    private var sourceDirty = true
    private var effectDirty = true
    private var surfaceDirty = true
    private var highlightDirty = true
    private var layerCaching = false

    private var lastW = -1
    private var lastH = -1
    private var lastPad = -1
    private var lastRadius = Float.NaN
    private var lastInteractive = owner.isClickable
    private var sourceX = Int.MIN_VALUE
    private var sourceY = Int.MIN_VALUE
    private var sourceScaleX = 1f
    private var sourceScaleY = 1f

    private val rectF = RectF()
    private val clipPath = Path()
    private val cornerRadii = FloatArray(4)
    private val cornerRadiiHalf = FloatArray(4)
    private val visibleBounds = android.graphics.Rect()
    private val sourcePosition = IntArray(2)
    private val scaleOut = FloatArray(2)

    private val fillPaint = Paint()
    private val highlightStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x80FFFFFF.toInt()
        val blurPx = 0.25f * density
        if (blurPx > 0f) maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
    }
    private val highlightLayerPaint = Paint().apply {
        blendMode = BlendMode.PLUS
        alpha = (0.8f * 255f).toInt()
    }
    private val pressBasePaint = Paint().apply {
        blendMode = BlendMode.PLUS
    }
    private val pressGlowPaint = Paint().apply {
        blendMode = BlendMode.PLUS
    }

    // Native InteractiveHighlight press glow state (reuses one ValueAnimator, zero Compose coroutines).
    private var pressProgress = 0f
    private var pressFrom = 0f
    private var pressTarget = 0f
    private var touchX = 0f
    private var touchY = 0f
    private val pressAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        addUpdateListener { anim ->
            val v = anim.animatedValue as Float
            pressProgress = (pressFrom + (pressTarget - pressFrom) * v).coerceIn(0f, 1.25f)
            owner.invalidate()
        }
    }

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (released) return
            renderers[owner] = this@DirectGlassRenderer
            LightSourceController.register(owner)
            refreshLight()
            sourceDirty = true
            surfaceDirty = true
            highlightDirty = true
        }

        override fun onViewDetachedFromWindow(v: View) {
            detach()
        }
    }

    init {
        owner.addOnAttachStateChangeListener(attachListener)
        if (owner.isAttachedToWindow) {
            renderers[owner] = this
            LightSourceController.register(owner)
            angleDeg = LightSourceController.lightAngleFor(owner)
        }
    }

    fun setStyle(next: GlassStyle) {
        if (style == next) return
        val opticalChanged = style.blurRadiusPx != next.blurRadiusPx ||
            style.cornerRadiusPx != next.cornerRadiusPx
        style = next
        if (opticalChanged) {
            effectDirty = true
            highlightDirty = true
        }
        surfaceDirty = true
        owner.invalidate()
    }

    fun setTouchPoint(x: Float, y: Float) {
        touchX = x
        touchY = y
        if (pressProgress > 0.001f) owner.invalidate()
    }

    fun setPressed(isPressed: Boolean) {
        if (!owner.isClickable) return
        val nextTarget = if (isPressed) 1f else 0f
        if (pressTarget == nextTarget && !pressAnimator.isRunning) return
        pressAnimator.cancel()
        pressFrom = pressProgress
        pressTarget = nextTarget
        pressAnimator.duration = if (isPressed) PRESS_DURATION_MS else RELEASE_DURATION_MS
        pressAnimator.interpolator = if (isPressed) PRESS_SPRING else RELEASE_INTERPOLATOR
        pressAnimator.setFloatValues(0f, 1f)
        pressAnimator.start()
    }

    private fun setLayerCaching(enabled: Boolean) {
        if (layerCaching == enabled) return
        layerCaching = enabled
        surfaceNode.setUseCompositingLayer(enabled, null)
    }

    private fun visible(): Boolean {
        if (owner.windowVisibility != View.VISIBLE || !owner.isShown) return false
        var view: View? = owner
        while (view != null) {
            if (view.alpha <= .001f) return false
            view = view.parent as? View
        }
        return owner.getLocalVisibleRect(visibleBounds)
    }

    private fun visibleWithScale(): Boolean {
        if (owner.windowVisibility != View.VISIBLE || !owner.isShown) return false
        var sx = 1f
        var sy = 1f
        var view: View? = owner
        while (view != null) {
            if (view.alpha <= .001f) return false
            sx *= view.scaleX
            sy *= view.scaleY
            view = view.parent as? View
        }
        scaleOut[0] = sx.coerceAtLeast(.01f)
        scaleOut[1] = sy.coerceAtLeast(.01f)
        return owner.getLocalVisibleRect(visibleBounds)
    }

    private fun computePhysicalScale() {
        var x = 1f
        var y = 1f
        var view: View? = owner
        while (view != null) {
            x *= view.scaleX
            y *= view.scaleY
            view = view.parent as? View
        }
        scaleOut[0] = x.coerceAtLeast(.01f)
        scaleOut[1] = y.coerceAtLeast(.01f)
    }

    fun refresh() {
        if (!visible()) return
        sourceDirty = true
        owner.invalidate()
    }

    private fun checkPosition() {
        if (!owner.isShown || owner.windowVisibility != View.VISIBLE) {
            wasVisible = false
            setLayerCaching(false)
            return
        }
        if (!visibleWithScale()) {
            wasVisible = false
            setLayerCaching(false)
            return
        }
        if (!wasVisible) {
            wasVisible = true
            sourceDirty = true
            GlassBackdrop.wakeVideo(owner)
            refreshLight()
        }
        owner.getLocationOnScreen(sourcePosition)
        val scrollAnchor = GlassBackdrop.staticScrollAnchor(owner)
        val trackX = sourcePosition[0] + (scrollAnchor?.scrollX ?: 0)
        val trackY = sourcePosition[1] + (scrollAnchor?.scrollY ?: 0)
        if (sourceDirty || trackX != sourceX || trackY != sourceY ||
            scaleOut[0] != sourceScaleX || scaleOut[1] != sourceScaleY
        ) {
            owner.invalidate()
        }
    }

    private fun refreshLight() {
        if (!visible()) return
        val next = LightSourceController.lightAngleFor(owner)
        if (abs(next - angleDeg) >= LIGHT_ANGLE_THRESHOLD_DEG) {
            angleDeg = next
            // Only the lightweight specular rim updates on tilt; the blurred/refracted backdrop
            // GPU layer stays untouched!
            highlightDirty = true
            owner.postInvalidateOnAnimation()
        }
    }

    fun draw(canvas: Canvas): Boolean {
        if (!canvas.isHardwareAccelerated) return false
        val w = owner.width
        val h = owner.height
        if (w <= 0 || h <= 0) return false
        if (!released && owner.isAttachedToWindow && renderers[owner] !== this) {
            renderers[owner] = this
        }

        val curDensity = owner.resources.displayMetrics.density
        val densityChanged = curDensity != density
        if (densityChanged) density = curDensity
        val wf = w.toFloat()
        val hf = h.toFloat()
        val minDim = min(wf, hf)
        val interactive = owner.isClickable
        val blurPx = style.blurRadiusPx.coerceIn(2f * density, 10f * density)
        // Blurred glass (sigma 7.5-30 physical px) has zero spatial frequencies above Nyquist at
        // 0.5x scale. Running vibrancy + 2-pass blur + 7-tap dispersion at 0.5x cuts pixel work by
        // 4x and blur taps by 2x (~8x less GPU work), while G2 clip + specular rim stay 100% native.
        val fxScale = 0.5f
        val bw = ceil(wf * fxScale).toInt().coerceAtLeast(1)
        val bh = ceil(hf * fxScale).toInt().coerceAtLeast(1)
        val blurHalf = blurPx * fxScale
        val pad = ceil(blurHalf).toInt().coerceAtLeast(2)
        val rawRadius = if (style.cornerRadiusPx > 500f * density) minDim * 0.5f else style.cornerRadiusPx
        val r = rawRadius.coerceIn(0f, minDim * 0.5f)

        val geomChanged = densityChanged || w != lastW || h != lastH || pad != lastPad || r != lastRadius || interactive != lastInteractive
        if (geomChanged) {
            lastW = w
            lastH = h
            lastPad = pad
            lastRadius = r
            lastInteractive = interactive
            rectF.set(0f, 0f, wf, hf)
            SmoothCorners.path(rectF, r, clipPath)
            cornerRadii[0] = r
            cornerRadii[1] = r
            cornerRadii[2] = r
            cornerRadii[3] = r
            val rHalf = r * fxScale
            cornerRadiiHalf[0] = rHalf
            cornerRadiiHalf[1] = rHalf
            cornerRadiiHalf[2] = rHalf
            cornerRadiiHalf[3] = rHalf
            sourceDirty = true
            effectDirty = true
            surfaceDirty = true
            highlightDirty = true
        }

        // 1. Record scene backdrop into half-res sourceNode ONLY when backdrop/position/scale changed.
        val srcW = bw + pad * 2
        val srcH = bh + pad * 2
        if (sourceNode.width != srcW || sourceNode.height != srcH) {
            sourceNode.setPosition(0, 0, srcW, srcH)
            sourceDirty = true
        }
        owner.getLocationOnScreen(sourcePosition)
        val scrollAnchor = GlassBackdrop.staticScrollAnchor(owner)
        val trackX = sourcePosition[0] + (scrollAnchor?.scrollX ?: 0)
        val trackY = sourcePosition[1] + (scrollAnchor?.scrollY ?: 0)
        computePhysicalScale()
        if (sourceDirty || !sourceNode.hasDisplayList() ||
            sourceX != trackX || sourceY != trackY ||
            scaleOut[0] != sourceScaleX || scaleOut[1] != sourceScaleY
        ) {
            sourceX = trackX
            sourceY = trackY
            sourceScaleX = scaleOut[0]
            sourceScaleY = scaleOut[1]
            val srcCanvas = sourceNode.beginRecording(srcW, srcH)
            try {
                srcCanvas.translate(pad.toFloat(), pad.toFloat())
                // Keep sampled scene anchored in physical screen space while the lens scales.
                srcCanvas.scale(fxScale / sourceScaleX, fxScale / sourceScaleY)
                GlassBackdrop.draw(srcCanvas, owner, sourcePosition[0], sourcePosition[1])
            } finally {
                sourceNode.endRecording()
            }
            sourceDirty = false
            surfaceDirty = true
            NativeBackdropRenderer.recordDirectBackdrop()
        }

        // 2. Build Kyant0 RenderEffect chain (vibrancy -> blur -> 7-tap chromatic lens) at 0.5x scale.
        if (effectDirty || !effectNode.hasDisplayList() || effectNode.width != srcW || effectNode.height != srcH) {
            effectDirty = false
            effectNode.setPosition(-pad, -pad, bw + pad, bh + pad)
            val sh = lensShader
            sh.setFloatUniform("size", wf * fxScale, hf * fxScale)
            sh.setFloatUniform("offset", -pad.toFloat(), -pad.toFloat())
            sh.setFloatUniform("cornerRadii", cornerRadiiHalf)
            sh.setFloatUniform("refractionHeight", 12f * density * fxScale)
            sh.setFloatUniform("refractionAmount", -(if (interactive) 24f else 20f) * density * fxScale)
            sh.setFloatUniform("depthEffect", 0f)
            sh.setFloatUniform("chromaticAberration", 1f)
            val lensEffect = RenderEffect.createRuntimeShaderEffect(sh, "content")
            effectNode.setRenderEffect(RenderEffect.createChainEffect(lensEffect, blurOnVibrancy(blurHalf)))
            val fxCanvas = effectNode.beginRecording(srcW, srcH)
            try {
                fxCanvas.drawRenderNode(sourceNode)
            } finally {
                effectNode.endRecording()
            }
            surfaceDirty = true
        }

        // 3. Record full-resolution clipped glass surface (upscaled effectNode + tint/body/dim).
        setLayerCaching(true)
        if (surfaceDirty || !surfaceNode.hasDisplayList() || surfaceNode.width != w || surfaceNode.height != h) {
            val firstFrame = !surfaceNode.hasDisplayList()
            surfaceDirty = false
            surfaceNode.setPosition(0, 0, w, h)
            val surfCanvas = surfaceNode.beginRecording(w, h)
            try {
                surfCanvas.clipPath(clipPath)
                surfCanvas.save()
                surfCanvas.scale(1f / fxScale, 1f / fxScale)
                surfCanvas.drawRenderNode(effectNode)
                surfCanvas.restore()
                if (style.tint != 0) {
                    fillPaint.color = style.tint
                    surfCanvas.drawRect(0f, 0f, wf, hf, fillPaint)
                }
                if (style.body != 0) {
                    fillPaint.color = style.body
                    surfCanvas.drawRect(0f, 0f, wf, hf, fillPaint)
                }
                if (style.dimAmount > 0f) {
                    fillPaint.color = Color.argb((style.dimAmount.coerceIn(0f, 1f) * 255f).toInt(), 0, 0, 0)
                    surfCanvas.drawRect(0f, 0f, wf, hf, fillPaint)
                }
            } finally {
                surfaceNode.endRecording()
            }
            if (firstFrame) GlassBackdrop.materialChanged(owner)
        }

        // 4. Record gravity-lit Kyant0 specular rim only when size/radius/angle changed.
        val rimW = w + 2
        val rimH = h + 2
        if (highlightDirty || !highlightNode.hasDisplayList() || highlightNode.width != rimW || highlightNode.height != rimH) {
            highlightDirty = false
            highlightNode.setPosition(-1, -1, w + 1, h + 1)
            highlightNode.setUseCompositingLayer(true, highlightLayerPaint)
            val strokePx = ceil(min(0.5f * density, minDim * 0.5f)) * 2f
            highlightStrokePaint.strokeWidth = strokePx
            val hsh = highlightShader
            hsh.setFloatUniform("size", wf, hf)
            hsh.setFloatUniform("cornerRadii", cornerRadii)
            hsh.setColorUniform("color", Color.WHITE)
            hsh.setFloatUniform("angle", angleDeg * 0.017453292f)
            hsh.setFloatUniform("falloff", 1f)
            highlightStrokePaint.shader = hsh
            val rimCanvas = highlightNode.beginRecording(rimW, rimH)
            try {
                rimCanvas.translate(1f, 1f)
                rimCanvas.clipPath(clipPath)
                rimCanvas.drawPath(clipPath, highlightStrokePaint)
            } finally {
                highlightNode.endRecording()
                highlightStrokePaint.shader = null
            }
        }

        canvas.drawRenderNode(surfaceNode)
        canvas.drawRenderNode(highlightNode)

        // 5. Interactive press glow (ONLY when actively pressed/releasing; zero cost at rest).
        val p = pressProgress.coerceIn(0f, 1.15f)
        if (interactive && p > 0.001f) {
            val save = canvas.save()
            canvas.clipPath(clipPath)
            pressBasePaint.color = Color.argb((0.08f * p * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawRect(0f, 0f, wf, hf, pressBasePaint)
            val gsh = pressGlowShader
            gsh.setFloatUniform("size", wf, hf)
            gsh.setFloatUniform("glowAlpha", (0.15f * p).coerceIn(0f, 0.20f))
            gsh.setFloatUniform("radius", (minDim * 1.5f).coerceAtLeast(1f))
            gsh.setFloatUniform("position", touchX.coerceIn(0f, wf), touchY.coerceIn(0f, hf))
            pressGlowPaint.shader = gsh
            canvas.drawRect(0f, 0f, wf, hf, pressGlowPaint)
            pressGlowPaint.shader = null
            canvas.restoreToCount(save)
        }

        NativeBackdropRenderer.recordDirectFrame()
        return true
    }

    fun drawCached(canvas: Canvas): Boolean {
        if (!canvas.isHardwareAccelerated || !surfaceNode.hasDisplayList() ||
            surfaceNode.width != owner.width || surfaceNode.height != owner.height
        ) return false
        canvas.drawRenderNode(surfaceNode)
        if (highlightNode.hasDisplayList()) {
            canvas.drawRenderNode(highlightNode)
        }
        return true
    }

    fun release() {
        released = true
        pressAnimator.cancel()
        owner.removeOnAttachStateChangeListener(attachListener)
        detach()
    }

    private fun detach() {
        pressAnimator.cancel()
        LightSourceController.unregister(owner)
        if (renderers[owner] === this) renderers.remove(owner)
        setLayerCaching(false)
        highlightNode.setUseCompositingLayer(false, null)
        effectNode.setRenderEffect(null)
        sourceNode.discardDisplayList()
        effectNode.discardDisplayList()
        surfaceNode.discardDisplayList()
        highlightNode.discardDisplayList()
        sourceDirty = true
        effectDirty = true
        surfaceDirty = true
        highlightDirty = true
    }
}
