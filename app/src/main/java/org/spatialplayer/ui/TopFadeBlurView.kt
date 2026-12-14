package org.spatialplayer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ScrollView
import kotlin.math.ceil

/** Scroll-edge frosting: four GPU Gaussian levels blend continuously toward a transparent foot. */
class TopFadeBlurView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var sourceView: View? = null
        set(value) {
            field = value
            lastSourceScrollX = Int.MIN_VALUE
            lastSourceScrollY = Int.MIN_VALUE
            invalidateContent()
        }
    var contentOnly = false
        set(value) {
            if (field != value) {
                field = value
                sizeKey = 0
                invalidateContent()
            }
        }
    var solidHeightPx = 0f
        set(value) {
            if (field != value) {
                field = value
                sizeKey = 0L
                invalidate()
            }
        }
    private val capture = BackdropCapture()
    private val source = RenderNode("scroll-edge-source")
    private val foreground = RenderNode("scroll-edge-content")
    private var contentDirty = true
    private var contentX = Int.MIN_VALUE
    private var contentY = Int.MIN_VALUE
    private var lastSourceScrollX = Int.MIN_VALUE
    private var lastSourceScrollY = Int.MIN_VALUE
    private val levels = Array(4) { RenderNode("scroll-edge-$it") }
    private val masks = Array(4) {
        RuntimeShader(
            """
        uniform shader image;
        uniform float height;
        uniform float margin;
        uniform float solidHeight;
        uniform float level;
        uniform float contentOnly;
        half4 main(float2 p) {
            float y = clamp((p.y-margin-solidHeight) / max(1.0,height-solidHeight), 0.0, 1.0);
            float ramp = 1.0 - smoothstep(0.0, 1.0, y);
            float weight = max(0.0, 1.0 - abs(ramp * 3.0 - level));
            float fade = contentOnly > 0.5 ? smoothstep(0.0,0.85,y) : 1.0 - smoothstep(0.60, 1.0, y);
            return image.eval(p) * half(weight * fade);
        }
    """,
        )
    }
    private val additive = android.graphics.Paint().apply { blendMode = android.graphics.BlendMode.PLUS }
    private var sizeKey = 0L
    private val bgDeep by lazy { androidx.core.content.ContextCompat.getColor(context, org.spatialplayer.R.color.bg_deep) }
    private val backdropLoc = IntArray(2)
    private val selfLoc = IntArray(2)
    private val probeLoc = IntArray(2)
    private var attachedVto: ViewTreeObserver? = null

    private val redraw = ViewTreeObserver.OnPreDrawListener {
        if (!contentDirty && isShown && width > 0 && height > 0) {
            sourceView?.let { if (it.isLayoutRequested || capture.foregroundDirty(it)) invalidateContent() }
        }
        true
    }
    private val scroll = ViewTreeObserver.OnScrollChangedListener {
        if (!isShown || width <= 0 || height <= 0) return@OnScrollChangedListener
        val src = sourceView ?: return@OnScrollChangedListener
        // Ignore unrelated horizontal chip scrolls when our source is a vertical ScrollView
        // whose own scroll coordinates did not change.
        if (src is ScrollView) {
            val sx = src.scrollX
            val sy = src.scrollY
            if (sx == lastSourceScrollX && sy == lastSourceScrollY) return@OnScrollChangedListener
            lastSourceScrollX = sx
            lastSourceScrollY = sy
        }
        invalidateContent()
    }

    /** True only when [view] lives inside [sourceView] and spatially overlaps this fade strip. */
    internal fun overlapsDescendant(view: View): Boolean {
        val src = sourceView ?: return false
        if (!isShown || width <= 0 || height <= 0) return false
        var p: View? = view
        var inside = false
        while (p != null) {
            if (p === src) {
                inside = true
                break
            }
            p = p.parent as? View
        }
        if (!inside) return false
        getLocationOnScreen(selfLoc)
        view.getLocationOnScreen(probeLoc)
        val pad = (16f * resources.displayMetrics.density).toInt()
        val vl = probeLoc[0] - pad
        val vt = probeLoc[1] - pad
        val vr = probeLoc[0] + view.width + pad
        val vb = probeLoc[1] + view.height + pad
        return vr > selfLoc[0] && vl < selfLoc[0] + width && vb > selfLoc[1] && vt < selfLoc[1] + height
    }

    internal fun invalidateContent() {
        contentDirty = true
        invalidate()
    }

    internal var renderedFrames = 0L; private set

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val vto = rootView.viewTreeObserver
        attachedVto = vto
        vto.addOnScrollChangedListener(scroll)
        vto.addOnPreDrawListener(redraw)
        GlassBackdrop.watch(this)
    }

    override fun onDetachedFromWindow() {
        GlassBackdrop.unwatch(this)
        val vto = attachedVto?.takeIf { it.isAlive } ?: rootView.viewTreeObserver.takeIf { it.isAlive }
        if (vto != null) {
            vto.removeOnScrollChangedListener(scroll)
            vto.removeOnPreDrawListener(redraw)
        }
        attachedVto = null
        source.discardDisplayList()
        foreground.discardDisplayList()
        levels.forEach { it.discardDisplayList() }
        sizeKey = 0L
        contentDirty = true
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            contentDirty = true
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val backdrop = sourceView ?: return
        if (!canvas.isHardwareAccelerated || width == 0 || height == 0 || GlassBackdrop.capturing) return
        val scale = 1f / 3f
        val w = ceil(width * scale).toInt()
        val h = ceil(height * scale).toInt()
        val margin = ceil(72f * resources.displayMetrics.density * scale).toInt()
        val recW = w + margin * 2
        val recH = h + margin * 2
        val key = (w.toLong() shl 32) or h.toLong()
        var sizeChanged = false
        val levelsLost = levels.any { !it.hasDisplayList() }
        if (key != sizeKey || levelsLost) {
            val resized = key != sizeKey
            sizeChanged = true
            sizeKey = key
            contentDirty = true
            if (resized) {
                source.setPosition(0, 0, recW, recH)
                foreground.setPosition(0, 0, recW, recH)
            }
            levels.forEachIndexed { i, node ->
                if (resized) {
                    node.setPosition(-margin, -margin, w + margin, h + margin)
                    node.setUseCompositingLayer(true, additive)
                    val mask = masks[i]
                    mask.setFloatUniform("contentOnly", if (contentOnly) 1f else 0f)
                    mask.setFloatUniform("solidHeight", solidHeightPx * scale)
                    mask.setFloatUniform("height", h.toFloat())
                    mask.setFloatUniform("margin", margin.toFloat())
                    mask.setFloatUniform("level", i.toFloat())
                    val opacity = RenderEffect.createRuntimeShaderEffect(mask, "image")
                    val radius = 24f * resources.displayMetrics.density * scale * i / 3f
                    node.setRenderEffect(
                        if (i == 0) {
                            opacity
                        } else {
                            RenderEffect.createChainEffect(
                                opacity,
                                RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP),
                            )
                        },
                    )
                }
                if (resized || !node.hasDisplayList()) {
                    val content = node.beginRecording(recW, recH)
                    try {
                        content.drawRenderNode(source)
                    } finally {
                        node.endRecording()
                    }
                }
            }
        }
        backdrop.getLocationOnScreen(backdropLoc)
        getLocationOnScreen(selfLoc)
        val x = backdropLoc[0] - selfLoc[0]
        val y = backdropLoc[1] - selfLoc[1]
        var foregroundUpdated = false
        if (contentDirty || x != contentX || y != contentY || !foreground.hasDisplayList()) {
            contentX = x
            contentY = y
            contentDirty = false
            foregroundUpdated = true
            val content = foreground.beginRecording(recW, recH)
            try {
                content.translate(margin.toFloat(), margin.toFloat())
                content.scale(scale, scale)
                content.translate(x.toFloat(), y.toFloat())
                GlassBackdrop.snapshot { capture.draw(content, backdrop, this, includeGlass = true) }
            } finally {
                foreground.endRecording()
            }
        }
        val needSourceRecord = if (contentOnly) {
            foregroundUpdated || sizeChanged || !source.hasDisplayList()
        } else {
            foregroundUpdated || sizeChanged || !source.hasDisplayList() || GlassBackdrop.videoReady(this)
        }
        if (needSourceRecord) {
            val recording = source.beginRecording(recW, recH)
            try {
                if (!contentOnly) recording.drawColor(bgDeep)
                if (!contentOnly && GlassBackdrop.hasExternalBackdrop(this)) {
                    val base = recording.save()
                    recording.translate(margin.toFloat(), margin.toFloat())
                    recording.scale(scale, scale)
                    GlassBackdrop.draw(recording, this, selfLoc[0], selfLoc[1])
                    recording.restoreToCount(base)
                }
                recording.drawRenderNode(foreground)
            } finally {
                source.endRecording()
            }
        }
        val save = canvas.save()
        canvas.clipRect(0, 0, width, height)
        canvas.scale(1f / scale, 1f / scale)
        val blend = canvas.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null)
        for (node in levels) canvas.drawRenderNode(node)
        canvas.restoreToCount(blend)
        canvas.restoreToCount(save)
        renderedFrames++
    }
}
