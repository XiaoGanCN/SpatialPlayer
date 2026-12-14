package org.spatialplayer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.util.AttributeSet
import android.view.SurfaceView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.LinearLayout

/** Glass container using the reference GPU lens renderer; the native HDR surface stays separate. */
class LiquidGlassView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {
    var cornerRadiusPx = dp(28f)
        set(value) { if (field != value) { field = value; styleDirty = true; outlineW = -1; invalidateOutline() } }
    var bevelWidthPx = dp(18f)
        set(value) { if (field != value) { field = value; styleDirty = true } }
    var refractionPx = dp(12f)
        set(value) { if (field != value) { field = value; styleDirty = true } }
    var refractionFalloff = 1.6f
        set(value) { if (field != value) { field = value; styleDirty = true } }
    var dispersionStrength = .10f
        set(value) { if (field != value) { field = value; styleDirty = true } }
    var blurRadiusPx = dp(12f)
        set(value) { if (field != value) { field = value; styleDirty = true } }
    var specularStrength = 1f
        set(value) { if (field != value) { field = value; styleDirty = true } }
    var saturation = 1.06f
        set(value) { if (field != value) { field = value; styleDirty = true } }
    var tintColor = 0x18FFFFFF
        set(value) { if (field != value) { field = value; styleDirty = true } }
    var glassTintColor = 0x00000000
        set(value) { if (field != value) { field = value; styleDirty = true } }
    var dimAmount = 0f
        set(value) { if (field != value) { field = value; styleDirty = true } }
    private var styleDirty = true
    private val outlineRect = android.graphics.RectF()
    private val outlinePath = android.graphics.Path()
    private var outlineW = -1
    private var outlineH = -1
    private val glass = GlassDrawable(this).apply {
        callback = object : android.graphics.drawable.Drawable.Callback {
            override fun invalidateDrawable(who: android.graphics.drawable.Drawable) { invalidate() }
            override fun scheduleDrawable(who: android.graphics.drawable.Drawable, what: Runnable, whenMs: Long) { postDelayed(what, (whenMs-android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L)) }
            override fun unscheduleDrawable(who: android.graphics.drawable.Drawable, what: Runnable) { removeCallbacks(what) }
        }
    }
    private val video = VideoGlassBackdrop(this)
    var backdropSource: SurfaceView?
        get() = video.source
        set(value) { video.source = value; if (isAttachedToWindow) start() }
    var backdropTextureSource: android.view.TextureView?
        get() = video.textureSource
        set(value) { video.textureSource = value; if (isAttachedToWindow) start() }
    init {
        setWillNotDraw(false)
        // Allow pressed child buttons inside the capsule to expand into our padding instead of
        // clipping at the inner padding edge, while clipToOutline still bounds to the capsule.
        clipChildren = false
        clipToPadding = false
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val w = view.width
                val h = view.height
                if (w != outlineW || h != outlineH) {
                    outlineW = w
                    outlineH = h
                    outlineRect.set(0f, 0f, w.toFloat(), h.toFloat())
                    SmoothCorners.path(outlineRect, cornerRadiusPx, outlinePath)
                }
                outline.setPath(outlinePath)
            }
        }
        clipToOutline = true
    }
    fun setBackdropFrameRate(rate:Float,rendered:Long) {video.observeFrameRate(rate,rendered)}
    fun setBackdropFrameSize(width: Int, height: Int) { video.setFrameSize(width,height); start() }
    fun start() { if (isAttachedToWindow) video.start() }
    fun stop() = video.stop()
    fun setAmbientColors(listener: ((Int,Int,Int,Int)->Unit)?) { video.ambientColors=listener;if(listener!=null)start() }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassBackdrop.watch(this)
        LightSourceController.register(this)
        start()
    }
    override fun onDetachedFromWindow() {
        video.release()
        GlassBackdrop.unwatch(this)
        LightSourceController.unregister(this)
        glass.release()
        super.onDetachedFromWindow()
    }
    override fun onVisibilityChanged(changedView:View,visibility:Int) {
        super.onVisibilityChanged(changedView,visibility)
        if(isAttachedToWindow && visibility==VISIBLE)start()
    }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) start() else stop()
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        glass.setBounds(0,0,w,h)
        invalidateOutline()
    }
    override fun draw(canvas: Canvas) { if (!GlassBackdrop.capturing) super.draw(canvas) }
    override fun onDraw(canvas: Canvas) {
        if (styleDirty) {
            styleDirty = false
            glass.style = GlassStyle(cornerRadiusPx = cornerRadiusPx, bevelWidthPx = bevelWidthPx,
                refractionPx = refractionPx, falloff = refractionFalloff, dispersion = dispersionStrength,
                specularStrength = specularStrength, saturation = saturation, blurRadiusPx = blurRadiusPx,
                tint = tintColor, adaptiveTint = dimAmount == 0f, body = glassTintColor, dimAmount = dimAmount)
        }
        glass.draw(canvas)
        super.onDraw(canvas)
    }
    fun pressForTest(amount: Float, x: Float, y: Float) {
        glass.setTouchPoint(x,y)
        glass.state = if (amount > 0f) intArrayOf(android.R.attr.state_pressed) else intArrayOf()
        invalidate()
    }
    private fun dp(value: Float) = value * resources.displayMetrics.density
}
