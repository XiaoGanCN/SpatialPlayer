package org.spatialplayer.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import org.spatialplayer.ui.backdrop.BackdropSurface
import org.spatialplayer.ui.backdrop.NativeBackdropRenderer

/** Native drawable contract around Backdrop's actual effects; software masks use a safe G2 fill. */
class GlassDrawable(private val owner:View,material:GlassStyle=GlassStyle()):Drawable() {
    private val fallbackPaint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply {style=Paint.Style.STROKE;strokeWidth=1f;color=0x40FFFFFF}
    private val rect=RectF()
    private val path=Path()
    private var pathRadius=Float.NaN
    private val materialState=mutableStateOf(material)
    private val pressed=mutableStateOf(false)
    private val touch=mutableStateOf(Offset.Zero)
    private val motion=GlassPressMotion(owner)
    private val renderer=NativeBackdropRenderer(owner) {backdrop->BackdropSurface(backdrop,materialState.value,pressed.value,owner.resources.displayMetrics.density,{touch.value},owner.isClickable)}
    internal var renderedFrames=0L;private set
    internal var fallbackFrames=0L;private set
    var radiusPx=material.cornerRadiusPx
    var style:GlassStyle=material
        set(value){if(field==value)return;field=value;materialState.value=value;radiusPx=value.cornerRadiusPx;GlassBackdrop.materialChanged(owner);invalidateSelf()}
    fun setTouchPoint(x:Float,y:Float){if(owner.isClickable)touch.value=Offset(x,y)}
    override fun isStateful()=true
    override fun onStateChange(state:IntArray):Boolean {
        val isPressed = state.contains(android.R.attr.state_pressed)
        val changed = pressed.value != isPressed
        pressed.value = isPressed
        if(changed && owner.isClickable)motion.setPressed(isPressed)
        return changed
    }
    override fun onBoundsChange(bounds:android.graphics.Rect){rect.set(bounds);path.rewind()}
    override fun draw(canvas:Canvas){
        if(bounds.isEmpty)return
        if(canvas.isHardwareAccelerated && GlassBackdrop.snapshotting && renderer.drawCached(canvas))return
        if(canvas.isHardwareAccelerated && !GlassBackdrop.capturing && !GlassBackdrop.snapshotting && renderer.draw(canvas)){renderedFrames++;return}
        if(canvas.isHardwareAccelerated && !GlassBackdrop.capturing && !GlassBackdrop.snapshotting) {
            // Android may record alpha-zero staged children before they are published. Count only
            // exposed fallback paint, not that intentionally hidden preparation work.
            var ancestor:View?=owner
            var exposed=owner.isShown && owner.windowVisibility==View.VISIBLE
            while(ancestor!=null && exposed) {exposed=ancestor.alpha>.001f;ancestor=ancestor.parent as? View}
            if(exposed)fallbackFrames++
        }
        fallbackPaint.color=style.fallbackFill
        if(path.isEmpty || pathRadius!=radiusPx) {
            SmoothCorners.path(rect,radiusPx,path)
            pathRadius=radiusPx
        }
        canvas.drawPath(path,fallbackPaint);canvas.drawPath(path,rimPaint)
    }
    fun release()=renderer.release()
    override fun setAlpha(alpha:Int){fallbackPaint.alpha=alpha;invalidateSelf()}
    override fun setColorFilter(filter:android.graphics.ColorFilter?){fallbackPaint.colorFilter=filter;invalidateSelf()}
    @Deprecated("Deprecated in Drawable")override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
}
