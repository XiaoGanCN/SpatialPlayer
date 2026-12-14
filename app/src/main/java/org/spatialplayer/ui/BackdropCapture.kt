// Adapted from QWEA0/Liquid-Glass-Android, MIT (see bundled license).
package org.spatialplayer.ui

import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import java.util.Collections
import java.util.IdentityHashMap

/** Record the backdrop without drawing active ancestors or replaying ScrollView edge effects. */
internal class BackdropCapture {
    private val visible = android.graphics.Rect()
    private val ancestors = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
    private class TextContent(
        var text: String,
        var color: Int,
        var size: Float,
        var face: android.graphics.Typeface?,
        var flags: Int,
        var spacing: Float,
        var gravity: Int,
        var width: Int,
        var height: Int,
        var paddingLeft: Int,
        var paddingTop: Int,
        var paddingRight: Int,
        var paddingBottom: Int,
        var layout: android.text.Layout?,
        var maxLines: Int,
        var ellipsize: android.text.TextUtils.TruncateAt?,
        var scaleX: Float,
    ) {
        fun matches(view: android.widget.TextView): Boolean =
            text == view.text &&
                color == view.currentTextColor &&
                size == view.textSize &&
                face == view.typeface &&
                flags == view.paintFlags &&
                spacing == view.letterSpacing &&
                gravity == view.gravity &&
                width == view.width &&
                height == view.height &&
                paddingLeft == view.paddingLeft &&
                paddingTop == view.paddingTop &&
                paddingRight == view.paddingRight &&
                paddingBottom == view.paddingBottom &&
                layout === view.layout &&
                maxLines == view.maxLines &&
                ellipsize == view.ellipsize &&
                scaleX == view.textScaleX

        fun updateFrom(view: android.widget.TextView) {
            text = view.text.toString()
            color = view.currentTextColor
            size = view.textSize
            face = view.typeface
            flags = view.paintFlags
            spacing = view.letterSpacing
            gravity = view.gravity
            width = view.width
            height = view.height
            paddingLeft = view.paddingLeft
            paddingTop = view.paddingTop
            paddingRight = view.paddingRight
            paddingBottom = view.paddingBottom
            layout = view.layout
            maxLines = view.maxLines
            ellipsize = view.ellipsize
            scaleX = view.textScaleX
        }
    }
    private val textContent = java.util.WeakHashMap<android.widget.TextView, TextContent>()
    private fun cacheableText(view: android.widget.TextView): Boolean {
        if (view.text !is String) return false
        if (view.background != null && GlassInstaller.material(view) == null) return false
        val drawables = view.compoundDrawables
        return drawables[0] == null && drawables[1] == null && drawables[2] == null && drawables[3] == null
    }
    private fun recordTextContent(view: android.widget.TextView) {
        val existing = textContent[view]
        if (existing != null) {
            existing.updateFrom(view)
        } else {
            textContent[view] = TextContent(
                view.text.toString(), view.currentTextColor, view.textSize, view.typeface,
                view.paintFlags, view.letterSpacing, view.gravity, view.width, view.height,
                view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom,
                view.layout, view.maxLines, view.ellipsize, view.textScaleX,
            )
        }
    }
    /** Ignore container/material invalidation, but inspect text/images inside native glass rows. */
    fun foregroundDirty(view:View):Boolean {
        if(!view.isShown || view.alpha<=0f || view is androidx.compose.ui.platform.AbstractComposeView || view is TopFadeBlurView)return false
        if(view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (foregroundDirty(view.getChildAt(i))) return true
            }
            return false
        }
        // Slider/switch display lists reference their live Compose nodes directly.
        if(view is GlassSlider || view is GlassSwitch)return false
        if(!(view.isDirty || view.isLayoutRequested) || !view.getLocalVisibleRect(visible))return false
        if(view.isLayoutRequested)return true
        // A material redraw can dirty an otherwise unchanged button label. Plain labels have
        // a stable presentation; editable/spanned text retains full native dirty semantics.
        if(view is android.widget.TextView && cacheableText(view)) {
            val cached = textContent[view]
            return cached == null || !cached.matches(view)
        }
        return true
    }
    fun contentDirty(view: View): Boolean {
        if(!view.isShown || view.alpha<=0f || view is androidx.compose.ui.platform.AbstractComposeView || view is TopFadeBlurView || GlassInstaller.isGlass(view))return false
        if(view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (contentDirty(view.getChildAt(i))) return true
            }
            return false
        }
        return view.isDirty || view.isLayoutRequested
    }
    fun draw(canvas: Canvas, source: View, glass: View?, includeGlass: Boolean = false) {
        ancestors.clear()
        var parent = glass?.parent
        while (parent is View) { ancestors.add(parent); parent = parent.parent }
        try {
            record(canvas, source, glass, ancestors, includeGlass)
        } finally {
            ancestors.clear()
        }
    }

    private fun record(canvas: Canvas, view: View, glass: View?, ancestors: Set<View>, includeGlass: Boolean) {
        if (view is androidx.compose.ui.platform.AbstractComposeView || view is TopFadeBlurView || view === glass || view.visibility != View.VISIBLE || view.alpha <= 0f) return
        if (view !is ViewGroup || view.clipChildren) {
            if (canvas.quickReject(0f, 0f, view.width.toFloat(), view.height.toFloat())) return
        } else {
            val pad = 48f
            if (canvas.quickReject(-pad, -pad, view.width + pad, view.height + pad)) return
        }
        // A neighboring glass display list can refer back to this pane. Never sample it.
        if (!includeGlass && GlassInstaller.isGlass(view) && view !in ancestors) return
        if (view !is ViewGroup) {
            val dirty = view.isDirty
            view.draw(canvas)
            if(GlassBackdrop.snapshotting && view is android.widget.TextView && cacheableText(view)) recordTextContent(view)
            // Public draw clears dirty flags. A pending text/image change must still reach its
            // normal display list, rather than being consumed by this offscreen recording.
            if (dirty) view.invalidate()
            return
        }
        // Calling an ancestor's draw() clears its dirty state and replays stateful edge effects.
        // Record its background and descendants explicitly instead. Its real display list stays intact.
        view.background?.draw(canvas)
        val save = canvas.save()
        if (view.clipChildren) canvas.clipRect(0, 0, view.width, view.height)
        if (view.clipToPadding) canvas.clipRect(view.paddingLeft, view.paddingTop,
            view.width-view.paddingRight, view.height-view.paddingBottom)
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i)
            if (child === glass || child.visibility != View.VISIBLE || child.alpha <= 0f) continue
            val childSave = canvas.save()
            canvas.translate((child.left-view.scrollX).toFloat(), (child.top-view.scrollY).toFloat())
            canvas.concat(child.matrix)
            if (child.alpha < 1f) canvas.saveLayerAlpha(0f, 0f, child.width.toFloat(), child.height.toFloat(), (child.alpha*255).toInt())
            record(canvas, child, glass, ancestors, includeGlass)
            canvas.restoreToCount(childSave)
        }
        canvas.restoreToCount(save)
        view.foreground?.draw(canvas)
    }
}
