package org.spatialplayer.ui.backdrop

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Density
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import com.kyant.backdrop.Backdrop
import org.spatialplayer.ui.GlassBackdrop
import org.spatialplayer.ui.LightSourceController
import java.util.IdentityHashMap
import kotlin.math.atan2

internal val LocalGlassAngle = staticCompositionLocalOf<() -> Float> { { 30f } }

/** Real Backdrop compositions recorded into native backgrounds; native HDR stays on SurfaceView.
 * The attached, transparent decor bridge supplies a lifecycle/Compose owner, never a second visible UI.
 * Public draw() renders its local display list into the requesting pane's hardware canvas.
 */
internal class NativeBackdropRenderer(private val owner: View, private val content: @Composable (Backdrop) -> Unit) {
    companion object {
        private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        private val renderers = IdentityHashMap<View, MutableSet<NativeBackdropRenderer>>()
        internal var frames = 0L; private set
        internal var recordings=0L;private set
        internal val hostCount get()=renderers.values.sumOf {items->items.count {it.host!=null}}
        fun prepareTree(root:View) {
            val node=android.graphics.RenderNode("prepare-materials")
            val canvas=node.beginRecording(root.width.coerceAtLeast(1),root.height.coerceAtLeast(1))
            try {renderers.entries.toList().forEach {(owner,items) ->
                var parent:View?=owner
                while(parent!=null && parent!==root)parent=parent.parent as? View
                if(parent===root && owner.width>0 && owner.height>0)items.toList().forEach {it.attach();it.draw(canvas)}
            }}finally {node.endRecording();node.discardDisplayList()}
        }
        fun invalidate(view: View): Boolean {
            val set = renderers[view] ?: return false
            if (set.isEmpty()) return false
            for (item in set) item.refresh()
            return true
        }
        fun invalidatePosition(view: View): Boolean {
            val set = renderers[view] ?: return false
            if (set.isEmpty()) return false
            for (item in set) item.owner.invalidate()
            return true
        }
        fun invalidateMoved(view: View) {
            val set = renderers[view] ?: return
            for (item in set) item.checkPosition()
        }
        fun invalidateLight(view: View) {
            val set = renderers[view] ?: return
            for (item in set) item.refreshLight()
        }
    }
    private var host: BridgeView? = null
    private var hostRoot: ViewGroup? = null
    private var forwardingTouch=false
    private var released = false
    private var angle by mutableFloatStateOf(30f)
    private var drawing = false
    private val visibleBounds = android.graphics.Rect()
    private val displayList = android.graphics.RenderNode("native-backdrop")
    private var displayListDirty = true
    private val sourceNode = android.graphics.RenderNode("live-glass-source")
    private var sourceDirty = true
    private var wasVisible = false
    private val sourcePosition = IntArray(2)
    private val touchPosition = IntArray(2)
    private val hostOrigin = IntArray(2)
    private val singlePointerProps = arrayOf(MotionEvent.PointerProperties())
    private val singlePointerCoords = arrayOf(MotionEvent.PointerCoords())
    private val scaleOut = FloatArray(2)
    private var sourceX = Int.MIN_VALUE
    private var sourceY = Int.MIN_VALUE
    private var sourceScaleX=1f
    private var sourceScaleY=1f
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
        var x=1f;var y=1f;var view:View?=owner
        while(view!=null) {x*=view.scaleX;y*=view.scaleY;view=view.parent as? View}
        scaleOut[0] = x.coerceAtLeast(.01f)
        scaleOut[1] = y.coerceAtLeast(.01f)
    }
    private val attachRunnable = Runnable { attach() }
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (released) return
            renderers.getOrPut(owner) { LinkedHashSet() }.add(this@NativeBackdropRenderer)
            owner.removeCallbacks(attachRunnable)
            owner.post(attachRunnable)
        }
        override fun onViewDetachedFromWindow(v: View) { detach() }
    }
    // 56dp covers 3-sigma of the max 10dp Gaussian blur plus 24dp lens refraction (~54dp)
    // while cutting offscreen RenderNode area by ~45-55% compared to 96dp.
    private val outset = (56 * owner.resources.displayMetrics.density).toInt()
    private val backdrop = object : Backdrop {
        override val isCoordinatesDependent = true
        override fun DrawScope.drawBackdrop(density: Density, coordinates: LayoutCoordinates?, layerBlock: (GraphicsLayerScope.() -> Unit)?) {
            recordings++
            val offset = coordinates?.positionInRoot() ?: androidx.compose.ui.geometry.Offset.Zero
            withTransform({ translate(-offset.x,-offset.y) }) {
                drawContext.canvas.nativeCanvas.drawRenderNode(sourceNode)
            }
        }
    }
    private inner class BridgeView(context: Context) : AbstractComposeView(context) {
        init {clipChildren=false;clipToPadding=false}
        override fun onWindowVisibilityChanged(visibility:Int) {
            super.onWindowVisibilityChanged(visibility)
            if(visibility==View.VISIBLE)owner.post {refreshLight();refresh()}
            else wasVisible=false
        }
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = if(forwardingTouch) super.dispatchTouchEvent(event) else false
        @Composable override fun Content() {
            CompositionLocalProvider(LocalGlassAngle provides { angle }) {
                Box(Modifier.fillMaxSize()) { content(backdrop) }
            }
        }
        override fun onDescendantInvalidated(child: View, target: View) {
            super.onDescendantInvalidated(child,target)
            displayListDirty=true
            if (!drawing && owner.isAttachedToWindow) owner.postInvalidateOnAnimation()
        }
    }
    init {
        owner.addOnAttachStateChangeListener(attachListener)
        if (owner.isAttachedToWindow) {
            renderers.getOrPut(owner) { LinkedHashSet() }.add(this)
            owner.post(attachRunnable)
        }
    }
    private fun attach() {
        if (released || host != null || !owner.isAttachedToWindow) return
        var ctx: Context = owner.context
        while (ctx is ContextWrapper && ctx !is Activity) ctx=ctx.baseContext
        val activity = ctx as? androidx.appcompat.app.AppCompatActivity ?: return
        val decor = owner.rootView as? ViewGroup ?: return
        // Platform Dialog windows do not install ViewTree owners themselves. The window
        // recomposer resolves from its decor root, not just from our individual bridge.
        if(decor.findViewTreeLifecycleOwner()==null) {
            decor.setViewTreeLifecycleOwner(activity)
            decor.setViewTreeSavedStateRegistryOwner(activity)
            decor.setViewTreeViewModelStoreOwner(activity)
        }
        val view = BridgeView(owner.context)
        view.setViewTreeLifecycleOwner(activity)
        view.setViewTreeSavedStateRegistryOwner(activity)
        view.setViewTreeViewModelStoreOwner(activity)
        view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        view.alpha=0f
        view.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        decor.addView(view,android.widget.FrameLayout.LayoutParams(owner.width.coerceAtLeast(1),owner.height.coerceAtLeast(1)))
        hostRoot=decor
        host=view
        renderers.getOrPut(owner) { LinkedHashSet() }.add(this)
        refreshLight()
        refresh()
        owner.invalidate()
    }
    fun refresh() {
        // ScrollView keeps offscreen children attached. Invalidating their compositions on every
        // scroll/sensor sample forces work for the entire settings page instead of its viewport.
        if(!visible())return
        sourceDirty=true
        owner.invalidate()
    }
    private fun visible():Boolean {
        if(owner.windowVisibility!=View.VISIBLE || !owner.isShown)return false
        var view:View?=owner
        while(view!=null) {
            if(view.alpha<=.001f)return false
            view=view.parent as? View
        }
        return owner.getLocalVisibleRect(visibleBounds)
    }
    private fun checkPosition() {
        if(!visibleWithScale()) {wasVisible=false;return}
        if(!wasVisible) {wasVisible=true;sourceDirty=true;refreshLight()}
        owner.getLocationOnScreen(sourcePosition)
        if(sourceDirty || sourcePosition[0]!=sourceX || sourcePosition[1]!=sourceY ||
            scaleOut[0]!=sourceScaleX || scaleOut[1]!=sourceScaleY)owner.invalidate()
    }
    private fun refreshLight() {
        if(!visible())return
        val light=LightSourceController.lightFor(owner,LightSourceController.DEFAULT_X,LightSourceController.DEFAULT_Y)
        val next=atan2(light.second,light.first)*180f/Math.PI.toFloat()
        if(kotlin.math.abs(next-angle)>.1f)angle=next
    }
    fun draw(canvas: Canvas): Boolean {
        val view=host ?: return false
        if (!canvas.isHardwareAccelerated || owner.width<=0 || owner.height<=0) return false
        layoutHost(view)
        owner.getLocationOnScreen(sourcePosition)
        if(sourceNode.width!=owner.width+outset*2 || sourceNode.height!=owner.height+outset*2) {
            sourceNode.setPosition(-outset,-outset,owner.width+outset,owner.height+outset)
            sourceDirty=true
        }
        computePhysicalScale()
        if(sourceDirty || sourceX!=sourcePosition[0] || sourceY!=sourcePosition[1] || scaleOut[0]!=sourceScaleX || scaleOut[1]!=sourceScaleY) {
            sourceX=sourcePosition[0];sourceY=sourcePosition[1]
            sourceScaleX=scaleOut[0];sourceScaleY=scaleOut[1]
            val sourceCanvas=sourceNode.beginRecording(owner.width+outset*2,owner.height+outset*2)
            try {
                sourceCanvas.translate(outset.toFloat(),outset.toFloat())
                // The lens grows in physical space; its scene must stay anchored to the screen.
                // Cancel native owner/ancestor scaling only in the sample, never in its shape.
                sourceCanvas.scale(1f/sourceScaleX,1f/sourceScaleY)
                GlassBackdrop.draw(sourceCanvas,owner)
            } finally {sourceNode.endRecording()}
            sourceDirty=false
        }
        if(displayList.width!=owner.width || displayList.height!=owner.height) {
            displayList.setPosition(0,0,owner.width,owner.height)
            displayListDirty=true
        }
        // A pane can be drawn normally and sampled again by the fade in the same frame.
        // Reuse its GPU display list; do not traverse the Compose tree for every sample.
        if(displayListDirty || !displayList.hasDisplayList()) {
            val firstFrame=!displayList.hasDisplayList()
            displayListDirty=false
            val recording=displayList.beginRecording(owner.width,owner.height)
            drawing=true
            try { view.draw(recording) } finally {drawing=false;displayList.endRecording()}
            if(firstFrame)GlassBackdrop.materialChanged(owner)
        }
        canvas.drawRenderNode(displayList)
        frames++
        return true
    }
    fun drawCached(canvas:Canvas):Boolean {
        if(!canvas.isHardwareAccelerated || !displayList.hasDisplayList() ||
            displayList.width!=owner.width || displayList.height!=owner.height)return false
        canvas.drawRenderNode(displayList)
        return true
    }
    private fun layoutHost(view: BridgeView, forTouch: Boolean = false) {
        val width=owner.width;val height=owner.height
        if(view.layoutParams.width!=width || view.layoutParams.height!=height) {
            view.layoutParams=view.layoutParams.apply {this.width=width;this.height=height}
        }
        if(view.measuredWidth!=width || view.measuredHeight!=height) {
            view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
        }
        // Drawing is local; only forwarded input needs a physical origin aligned to its owner.
        var x=view.left;var y=view.top
        if(forTouch) {
            owner.getLocationOnScreen(touchPosition)
            val root = hostRoot
            if (root != null) {
                root.getLocationOnScreen(hostOrigin)
                x = touchPosition[0] - hostOrigin[0]
                y = touchPosition[1] - hostOrigin[1]
            } else {
                x = touchPosition[0]
                y = touchPosition[1]
            }
        }
        if(view.left!=x || view.top!=y || view.width!=width || view.height!=height) {
            view.layout(x,y,x+width,y+height)
        }
    }
    fun touch(event: MotionEvent): Boolean {
        val view=host ?: return false
        layoutHost(view,forTouch=true)
        // Compose consumes both local and raw screen coordinates. Rebase both after a native
        // control projects a generous hit target onto its visual track, including dialog offsets.
        val count = event.pointerCount
        val properties = if (count == 1) singlePointerProps else Array(count) { MotionEvent.PointerProperties() }
        val coordinates = if (count == 1) singlePointerCoords else Array(count) { MotionEvent.PointerCoords() }
        val ox = touchPosition[0].toFloat()
        val oy = touchPosition[1].toFloat()
        for (index in 0 until count) {
            event.getPointerProperties(index, properties[index])
            val coord = coordinates[index]
            event.getPointerCoords(index, coord)
            coord.x += ox
            coord.y += oy
        }
        val forwarded=MotionEvent.obtain(event.downTime,event.eventTime,event.action,count,properties,coordinates,
            event.metaState,event.buttonState,event.xPrecision,event.yPrecision,event.deviceId,event.edgeFlags,event.source,event.flags)
        forwarded.offsetLocation(-ox,-oy)
        forwardingTouch=true
        try { return view.dispatchTouchEvent(forwarded) } finally {forwardingTouch=false;forwarded.recycle()}
    }
    fun release() {
        released = true
        owner.removeOnAttachStateChangeListener(attachListener)
        detach()
    }
    fun detach() {
        owner.removeCallbacks(attachRunnable)
        LightSourceController.unregister(owner)
        renderers[owner]?.let { it.remove(this);if(it.isEmpty())renderers.remove(owner) }
        val view=host ?: return
        host=null
        sourceNode.discardDisplayList()
        sourceDirty=true
        displayList.discardDisplayList()
        displayListDirty=true
        view.disposeComposition()
        val root=hostRoot
        hostRoot=null
        mainHandler.post { if(root!=null && view.parent===root)root.removeView(view) }
    }
}
