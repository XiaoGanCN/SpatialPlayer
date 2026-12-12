package org.spatialplayer.ui

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewTreeObserver
import java.util.IdentityHashMap

/** GPU display-list backdrops. No software screenshots, bitmap blur, or polling of UI windows. */
object GlassBackdrop {
    private class Scene(val root: View, val activityRoot: View?) {
        val panes = LinkedHashSet<View>()
        var video: VideoGlassBackdrop? = null
        var videoOwner: View? = null
        val visibleBounds = android.graphics.Rect()
        var vto: ViewTreeObserver? = null
        lateinit var redraw: ViewTreeObserver.OnPreDrawListener
        lateinit var scroll: ViewTreeObserver.OnScrollChangedListener
    }
    private val scenes = IdentityHashMap<View, Scene>()
    private val owners = IdentityHashMap<View, Scene>()
    private val capture = BackdropCapture()
    private val drawOrigin = IntArray(2)
    private val drawPosition = IntArray(2)
    private var depth = 0
    val capturing: Boolean get() = depth > 0
    private var snapshotDepth=0
    internal val snapshotting:Boolean get()=snapshotDepth>0
    internal fun snapshot(block:()->Unit) {snapshotDepth++;try {block()}finally {snapshotDepth--}}

    fun watch(view: View) {
        val root = view.rootView
        if (owners[view]?.root === root) return
        if (owners.containsKey(view)) unwatch(view)
        val scene = scenes[root] ?: Scene(root, activityRoot(view)).also { scene ->
            scenes[root] = scene
            val observer = root.viewTreeObserver
            scene.vto = observer
            scene.scroll = ViewTreeObserver.OnScrollChangedListener { invalidatePanes(scene, positionOnly = true) }
            observer.addOnScrollChangedListener(scene.scroll)
            scene.redraw = ViewTreeObserver.OnPreDrawListener {
                if (scene.video?.geometryChanged() == true) {
                    forEachRelated(root) { invalidatePanes(it, fromVideo = true) }
                }
                if (!videoReady(scene)) {
                    val source = scene.activityRoot?.takeIf { it !== root } ?: root
                    if (capture.contentDirty(source)) invalidatePanes(scene)
                }
                scene.panes.forEach { org.spatialplayer.ui.backdrop.NativeBackdropRenderer.invalidateMoved(it) }
                true
            }
            observer.addOnPreDrawListener(scene.redraw)
        }
        scene.panes.add(view)
        owners[view] = scene
        (scene.video ?: scene.activityRoot?.let {scenes[it]?.video})?.wake()
    }
    fun unwatch(view: View) {
        val scene = owners.remove(view) ?: return
        scene.panes.remove(view)
        cleanupSceneIfEmpty(scene)
    }
    private fun cleanupSceneIfEmpty(scene: Scene) {
        if (scene.panes.isNotEmpty() || scene.video != null) return
        val observer = scene.vto?.takeIf { it.isAlive } ?: scene.root.viewTreeObserver.takeIf { it.isAlive }
        if (observer != null) {
            observer.removeOnScrollChangedListener(scene.scroll)
            observer.removeOnPreDrawListener(scene.redraw)
        }
        scene.vto = null
        scenes.remove(scene.root)
    }
    internal fun video(owner: View, video: VideoGlassBackdrop?) {
        if (video != null) {
            watch(owner)
            scenes[owner.rootView]?.let { scene ->
                scene.video = video
                scene.videoOwner = owner
            }
            return
        }
        val scene = scenes[owner.rootView] ?: owners[owner] ?: return
        if (scene.videoOwner === owner) {
            scene.video = null
            scene.videoOwner = null
            cleanupSceneIfEmpty(scene)
        }
    }
    internal var videoPreviewFrames = 0L
        private set
    private inline fun forEachRelated(owner: View, block: (Scene) -> Unit) {
        val root = owner.rootView
        for (scene in scenes.values) {
            if (scene.root === root || scene.activityRoot === root) block(scene)
        }
    }
    internal fun videoDebug(owner: View): String {
        val out = StringBuilder()
        forEachRelated(owner) { scene ->
            val state = scene.video?.debugState() ?: return@forEachRelated
            if (out.isNotEmpty()) out.append(", ")
            out.append(state)
        }
        return out.toString()
    }
    private fun videoReady(scene: Scene): Boolean =
        (scene.video ?: scene.activityRoot?.let { scenes[it]?.video })?.hasFrame == true
    internal fun videoReady(owner: View): Boolean {
        val scene = scenes[owner.rootView]
        if (scene != null) return videoReady(scene)
        return activityRoot(owner)?.let { scenes[it]?.video }?.hasFrame == true
    }
    internal fun invalidateVideo(owner: View) {
        videoPreviewFrames++
        forEachRelated(owner) { invalidatePanes(it, fromVideo = true) }
    }
    private fun invalidatePanes(scene: Scene, positionOnly: Boolean = false, fromVideo: Boolean = false) {
        scene.panes.forEach { pane ->
            if (pane is TopFadeBlurView && pane.contentOnly) return@forEach
            if (pane.isShown && pane.getLocalVisibleRect(scene.visibleBounds)) {
                val handled = if (positionOnly) {
                    org.spatialplayer.ui.backdrop.NativeBackdropRenderer.invalidatePosition(pane)
                } else {
                    org.spatialplayer.ui.backdrop.NativeBackdropRenderer.invalidate(pane)
                }
                if (!handled || (!positionOnly && fromVideo && pane is TopFadeBlurView)) {
                    pane.invalidate()
                }
            }
        }
    }
    internal fun invalidateRegion(scrolledView: View) {
        val scene = scenes[scrolledView.rootView] ?: return
        if (videoReady(scene)) return
        scrolledView.getLocationOnScreen(drawOrigin)
        val sl = drawOrigin[0]
        val st = drawOrigin[1]
        val sr = sl + scrolledView.width
        val sb = st + scrolledView.height
        if (sr <= sl || sb <= st) return
        scene.panes.forEach { pane ->
            if (pane is TopFadeBlurView && pane.contentOnly) return@forEach
            if (!pane.isShown || !pane.getLocalVisibleRect(scene.visibleBounds)) return@forEach
            pane.getLocationOnScreen(drawPosition)
            val pl = drawPosition[0]
            val pt = drawPosition[1]
            val pr = pl + pane.width
            val pb = pt + pane.height
            if (pr > sl && pl < sr && pb > st && pt < sb) {
                val handled = org.spatialplayer.ui.backdrop.NativeBackdropRenderer.invalidate(pane)
                if (!handled) pane.invalidate()
            }
        }
    }
    internal fun materialChanged(owner:View) {
        // Selection changes affect the header snapshot, not the physical scene behind every lens.
        val scene = owners[owner] ?: return
        for (pane in scene.panes) {
            if (pane is TopFadeBlurView) pane.invalidateContent()
        }
    }
    internal fun hasVisiblePanes(owner: View): Boolean {
        val root = owner.rootView
        for (scene in scenes.values) {
            if (scene.root === root || scene.activityRoot === root) {
                for (pane in scene.panes) {
                    if (pane is TopFadeBlurView && pane.contentOnly) continue
                    if (pane.isShown && pane.alpha > .01f) return true
                }
            }
        }
        return false
    }

    internal fun draw(canvas: Canvas, owner: View) {
        val root = owner.rootView
        val scene = scenes[root]
        val video = scene?.video ?: (scene?.activityRoot ?: activityRoot(owner))?.let { scenes[it]?.video }
        if (video?.hasFrame == true) {
            canvas.drawColor(Color.BLACK)
            video.draw(canvas, owner)
            return
        }
        if (root === owner) { canvas.drawColor(0xFF14171B.toInt()); return }
        val source = scene?.activityRoot?.takeIf { it !== root } ?: root
        source.getLocationOnScreen(drawOrigin)
        owner.getLocationOnScreen(drawPosition)
        val dx = (drawOrigin[0] - drawPosition[0]).toFloat()
        val dy = (drawOrigin[1] - drawPosition[1]).toFloat()
        val save = canvas.save()
        canvas.translate(dx, dy)
        depth++
        try { capture.draw(canvas, source, owner, includeGlass = source !== root) } finally { depth--; canvas.restoreToCount(save) }
    }
    private fun activityRoot(view: View): View? {
        var context = view.context
        while (context is ContextWrapper) {
            if (context is Activity) return context.window.decorView
            context = context.baseContext
        }
        return null
    }
}
