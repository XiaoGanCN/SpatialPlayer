package org.spatialplayer.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import org.spatialplayer.ui.backdrop.DirectGlassRenderer

/** Native drawable contract around Kyant0 Backdrop optics; software masks use a safe G2 fill. */
class GlassDrawable(private val owner: View, material: GlassStyle = GlassStyle()) : Drawable() {
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = 0x40FFFFFF
    }
    private val rect = RectF()
    private val path = Path()
    private var pathRadius = Float.NaN
    private var isPressedState = false
    private var pointerPressed = false
    private var lastTouchUpMs = 0L
    private val motion = GlassPressMotion(owner)
    private val renderer = DirectGlassRenderer(owner, material)
    internal var renderedFrames = 0L; private set
    internal var fallbackFrames = 0L; private set
    var radiusPx = material.cornerRadiusPx
    var style: GlassStyle = material
        set(value) {
            if (field == value) return
            field = value
            radiusPx = value.cornerRadiusPx
            renderer.setStyle(value)
            GlassBackdrop.materialChanged(owner)
            invalidateSelf()
        }

    fun setTouchPoint(x: Float, y: Float) {
        if (owner.isClickable) renderer.setTouchPoint(x, y)
    }

    fun onTouchDown(rawX: Float, rawY: Float, localX: Float, localY: Float) {
        if (!owner.isClickable) return
        pointerPressed = true
        isPressedState = true
        renderer.setTouchPoint(localX, localY)
        renderer.setPressed(true)
        motion.onDown(rawX, rawY)
    }

    fun onTouchMove(rawX: Float, rawY: Float, localX: Float, localY: Float) {
        if (!owner.isClickable || !pointerPressed) return
        renderer.setTouchPoint(localX, localY)
        motion.onMove(rawX, rawY)
    }

    fun onTouchUp(canceled: Boolean) {
        if (!pointerPressed) return
        pointerPressed = false
        lastTouchUpMs = android.os.SystemClock.uptimeMillis()
        isPressedState = false
        renderer.setPressed(false)
        motion.onRelease(canceled)
    }

    override fun isStateful() = true

    override fun onStateChange(state: IntArray): Boolean {
        // Ignore Android's delayed PFLAG_PRESSED / UnsetPressedState (64 ms) transitions right
        // after a real touch gesture so they never reset the ongoing spring release animation.
        if (pointerPressed || android.os.SystemClock.uptimeMillis() - lastTouchUpMs < 160L) return false
        val pressed = state.contains(android.R.attr.state_pressed)
        val changed = isPressedState != pressed
        if (changed) {
            isPressedState = pressed
            if (owner.isClickable) {
                renderer.setPressed(pressed)
                motion.setPressed(pressed)
            }
        }
        return changed
    }

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        rect.set(bounds)
        path.rewind()
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        if (canvas.isHardwareAccelerated && GlassBackdrop.snapshotting && renderer.drawCached(canvas)) return
        if (canvas.isHardwareAccelerated && !GlassBackdrop.capturing && !GlassBackdrop.snapshotting && renderer.draw(canvas)) {
            renderedFrames++
            return
        }
        if (canvas.isHardwareAccelerated && !GlassBackdrop.capturing && !GlassBackdrop.snapshotting) {
            // Android may record alpha-zero staged children before they are published. Count only
            // exposed fallback paint, not that intentionally hidden preparation work.
            var ancestor: View? = owner
            var exposed = owner.isShown && owner.windowVisibility == View.VISIBLE
            while (ancestor != null && exposed) {
                exposed = ancestor.alpha > .001f
                ancestor = ancestor.parent as? View
            }
            if (exposed) fallbackFrames++
        }
        fallbackPaint.color = style.fallbackFill
        if (path.isEmpty || pathRadius != radiusPx) {
            SmoothCorners.path(rect, radiusPx, path)
            pathRadius = radiusPx
        }
        canvas.drawPath(path, fallbackPaint)
        canvas.drawPath(path, rimPaint)
    }

    fun release() = renderer.release()
    override fun setAlpha(alpha: Int) {
        fallbackPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(filter: android.graphics.ColorFilter?) {
        fallbackPaint.colorFilter = filter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Drawable")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
