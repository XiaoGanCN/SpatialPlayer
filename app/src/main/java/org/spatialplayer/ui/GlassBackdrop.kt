package org.spatialplayer.ui

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RenderNode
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

        // Shared per-frame scene RenderNodes: instead of walking and recording the entire
        // Activity View tree separately for each of 10-15 glass panes per frame, record once
        // and let every compatible pane reference the shared RenderNode via drawRenderNode().
        val plainSceneNode = RenderNode("glass-scene-plain")
        val fullSceneNode = RenderNode("glass-scene-full")
        var plainSceneFrame = -1L
        var fullSceneDirty = true
        var sourceOriginX = 0
        var sourceOriginY = 0
        var sourceOriginFrame = -1L
    }

    private val scenes = IdentityHashMap<View, Scene>()
    private val owners = IdentityHashMap<View, Scene>()
    private val capture = BackdropCapture()
    private val drawOrigin = IntArray(2)
    private val drawPosition = IntArray(2)
    private var frameCounter = 0L
    private var depth = 0
    val capturing: Boolean get() = depth > 0
    private var snapshotDepth = 0
    internal val snapshotting: Boolean get() = snapshotDepth > 0
    internal fun snapshot(block: () -> Unit) {
        snapshotDepth++
        try {
            block()
        } finally {
            snapshotDepth--
        }
    }

    fun watch(view: View) {
        val root = view.rootView
        if (owners[view]?.root === root) return
        if (owners.containsKey(view)) unwatch(view)
        val scene = scenes[root] ?: Scene(root, activityRoot(view)).also { scene ->
            scenes[root] = scene
            val observer = root.viewTreeObserver
            scene.vto = observer
            scene.scroll = ViewTreeObserver.OnScrollChangedListener {
                frameCounter++
                invalidatePanes(scene, positionOnly = true)
            }
            observer.addOnScrollChangedListener(scene.scroll)
            scene.redraw = ViewTreeObserver.OnPreDrawListener {
                frameCounter++
                if (scene.video?.geometryChanged() == true) {
                    forEachRelated(root) { invalidatePanes(it, fromVideo = true) }
                }
                if (!videoReady(scene) && hasVisiblePanesInScene(scene)) {
                    val source = scene.activityRoot?.takeIf { it !== root } ?: root
                    if (capture.contentDirty(source)) invalidatePanes(scene)
                }
                for (pane in scene.panes) {
                    org.spatialplayer.ui.backdrop.NativeBackdropRenderer.invalidateMoved(pane)
                }
                true
            }
            observer.addOnPreDrawListener(scene.redraw)
        }
        scene.panes.add(view)
        owners[view] = scene
        (scene.video ?: scene.activityRoot?.let { scenes[it]?.video })?.wake()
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
        scene.plainSceneNode.discardDisplayList()
        scene.fullSceneNode.setUseCompositingLayer(false, null)
        scene.fullSceneNode.discardDisplayList()
        scene.plainSceneFrame = -1L
        scene.fullSceneDirty = true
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

    internal fun hasExternalBackdrop(owner: View): Boolean {
        val root = owner.rootView
        val scene = scenes[root]
        if (scene != null) {
            if (videoReady(scene)) return true
            return scene.activityRoot != null && scene.activityRoot !== root
        }
        val actRoot = activityRoot(owner)
        if (actRoot?.let { scenes[it]?.video }?.hasFrame == true) return true
        return actRoot != null && actRoot !== root
    }

    internal fun videoReady(owner: View): Boolean {
        val scene = scenes[owner.rootView]
        if (scene != null) return videoReady(scene)
        return activityRoot(owner)?.let { scenes[it]?.video }?.hasFrame == true
    }

    internal fun invalidateVideo(owner: View) {
        videoPreviewFrames++
        forEachRelated(owner) { invalidatePanes(it, fromVideo = true) }
    }

    private fun hasVisiblePanesInScene(scene: Scene): Boolean {
        for (pane in scene.panes) {
            if (pane is TopFadeBlurView && pane.contentOnly) continue
            if (pane.isShown && pane.alpha > .01f) return true
        }
        return false
    }

    private fun invalidatePanes(scene: Scene, positionOnly: Boolean = false, fromVideo: Boolean = false) {
        if (!positionOnly) {
            scene.plainSceneFrame = -1L
            scene.fullSceneDirty = true
        }
        for (pane in scene.panes) {
            if (pane is TopFadeBlurView && pane.contentOnly) continue
            if (positionOnly && staticScrollAnchor(pane) != null) continue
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

    /**
     * Returns the opaque solid background color beneath [view]'s enclosing `ScrollView` when that
     * `ScrollView` sits directly over a uniform solid color in the same window (e.g. `SettingsActivity`).
     */
    internal fun staticScrollSolidColor(view: View): Int? {
        val root = view.rootView
        val scene = scenes[root] ?: owners[view]
        if (scene != null) {
            if (scene.activityRoot != null && scene.activityRoot !== root) return null
            if (videoReady(scene)) return null
        } else {
            val actRoot = activityRoot(view)
            if (actRoot != null && actRoot !== root) return null
        }
        var cur: View? = view.parent as? View
        var sv: android.widget.ScrollView? = null
        while (cur != null && cur !== root) {
            if (cur is android.widget.ScrollView) {
                sv = cur
                break
            }
            cur = cur.parent as? View
        }
        val scroll = sv ?: return null
        var child: View = scroll
        var parent = child.parent as? android.view.ViewGroup
        while (parent != null) {
            val idx = parent.indexOfChild(child)
            for (i in 0 until idx) {
                val sibling = parent.getChildAt(i)
                if (sibling.visibility == View.VISIBLE && sibling.alpha > 0.001f) return null
            }
            val bg = parent.background
            if (bg is android.graphics.drawable.ColorDrawable && Color.alpha(bg.color) == 255) {
                return bg.color
            }
            if (bg != null && bg !is android.graphics.drawable.ColorDrawable) return null
            if (parent === root) break
            child = parent
            parent = parent.parent as? android.view.ViewGroup
        }
        return null
    }

    internal fun staticScrollAnchor(view: View): android.widget.ScrollView? {
        if (staticScrollSolidColor(view) == null) return null
        val root = view.rootView
        var cur: View? = view.parent as? View
        while (cur != null && cur !== root) {
            if (cur is android.widget.ScrollView) return cur
            cur = cur.parent as? View
        }
        return null
    }

    private fun isDescendantOf(view: View, ancestor: View): Boolean {
        var cur: View? = view
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent as? View
        }
        return false
    }

    internal fun invalidateRegion(scrolledView: View) {
        val scene = scenes[scrolledView.rootView] ?: return
        if (videoReady(scene)) return
        frameCounter++
        scene.plainSceneFrame = -1L
        scene.fullSceneDirty = true
        scrolledView.getLocationOnScreen(drawOrigin)
        val sl = drawOrigin[0]
        val st = drawOrigin[1]
        val sr = sl + scrolledView.width
        val sb = st + scrolledView.height
        if (sr <= sl || sb <= st) return
        val skipScrollDescendants = scrolledView is android.widget.ScrollView &&
            (scene.activityRoot == null || scene.activityRoot === scene.root)
        for (pane in scene.panes) {
            if (pane is TopFadeBlurView && pane.contentOnly) continue
            if (skipScrollDescendants && isDescendantOf(pane, scrolledView) && staticScrollAnchor(pane) === scrolledView) continue
            if (!pane.isShown || !pane.getLocalVisibleRect(scene.visibleBounds)) continue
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

    internal fun wakeVideo(owner: View) {
        val root = owner.rootView
        val scene = scenes[root] ?: owners[owner]
        val video = scene?.video ?: (scene?.activityRoot ?: activityRoot(owner))?.let { scenes[it]?.video }
        video?.wake()
    }

    internal fun materialChanged(owner: View) {
        // Selection/press changes affect only a TopFadeBlurView whose sourceView actually contains
        // and overlaps the changed control — never unrelated headers on every button press frame.
        val scene = owners[owner] ?: return
        for (pane in scene.panes) {
            if (pane is TopFadeBlurView && pane.isShown && pane.overlapsDescendant(owner)) {
                pane.invalidateContent()
            }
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

    private fun hasGlassAncestor(view: View, stopAt: View): Boolean {
        var parent = view.parent
        while (parent is View && parent !== stopAt) {
            if (GlassInstaller.isGlass(parent)) return true
            parent = parent.parent
        }
        return false
    }

    internal fun draw(
        canvas: Canvas,
        owner: View,
        ownerScreenX: Int = Int.MIN_VALUE,
        ownerScreenY: Int = Int.MIN_VALUE,
    ) {
        val root = owner.rootView
        val scene = scenes[root]
        val video = scene?.video ?: (scene?.activityRoot ?: activityRoot(owner))?.let { scenes[it]?.video }
        if (video?.hasFrame == true) {
            canvas.drawColor(Color.BLACK)
            video.draw(canvas, owner, ownerScreenX, ownerScreenY)
            return
        }
        if (root === owner) {
            canvas.drawColor(0xFF14171B.toInt())
            return
        }
        val source = scene?.activityRoot?.takeIf { it !== root } ?: root
        val includeGlass = source !== root

        // Top-level glass cards inside a ScrollView over a uniform solid background (e.g. Settings)
        // only ever have that solid color behind them. Fill directly so they never retain a live
        // reference to the shared scrolled plainSceneNode (which would ghost scrolled section headers).
        if (!includeGlass && !hasGlassAncestor(owner, source)) {
            val solidColor = staticScrollSolidColor(owner)
            if (solidColor != null) {
                canvas.drawColor(solidColor)
                return
            }
        }

        val srcX: Int
        val srcY: Int
        if (scene != null && scene.sourceOriginFrame == frameCounter) {
            srcX = scene.sourceOriginX
            srcY = scene.sourceOriginY
        } else {
            source.getLocationOnScreen(drawOrigin)
            srcX = drawOrigin[0]
            srcY = drawOrigin[1]
            if (scene != null) {
                scene.sourceOriginX = srcX
                scene.sourceOriginY = srcY
                scene.sourceOriginFrame = frameCounter
            }
        }

        val ox: Int
        val oy: Int
        if (ownerScreenX != Int.MIN_VALUE && ownerScreenY != Int.MIN_VALUE) {
            ox = ownerScreenX
            oy = ownerScreenY
        } else {
            owner.getLocationOnScreen(drawPosition)
            ox = drawPosition[0]
            oy = drawPosition[1]
        }
        val dx = (srcX - ox).toFloat()
        val dy = (srcY - oy).toFloat()

        // Use the shared per-frame scene RenderNode for all panes in a Dialog window (includeGlass)
        // and all top-level glass panes without a glass ancestor (same-window), collapsing N full
        // View-tree traversals per frame into 1.
        if (scene != null && canvas.isHardwareAccelerated && (includeGlass || !hasGlassAncestor(owner, source))) {
            val w = source.width
            val h = source.height
            if (w > 0 && h > 0) {
                val node = if (includeGlass) scene.fullSceneNode else scene.plainSceneNode
                val needsRecord = if (includeGlass) {
                    scene.fullSceneDirty || !node.hasDisplayList() || node.width != w || node.height != h
                } else {
                    scene.plainSceneFrame != frameCounter || !node.hasDisplayList() || node.width != w || node.height != h
                }
                if (needsRecord) {
                    if (node.width != w || node.height != h) node.setPosition(0, 0, w, h)
                    if (includeGlass) node.setUseCompositingLayer(true, null)
                    val rec = node.beginRecording(w, h)
                    depth++
                    try {
                        if (includeGlass) {
                            // Snapshot mode lets glass panes on the activity beneath a Dialog blit
                            // their cached GPU Liquid Glass layers instead of falling back to matte
                            // paint and clobbering their own display lists.
                            snapshot { capture.draw(rec, source, glass = null, includeGlass = true) }
                        } else {
                            capture.draw(rec, source, glass = null, includeGlass = false)
                        }
                    } finally {
                        depth--
                        node.endRecording()
                    }
                    if (includeGlass) scene.fullSceneDirty = false else scene.plainSceneFrame = frameCounter
                }
                val save = canvas.save()
                canvas.translate(dx, dy)
                canvas.drawRenderNode(node)
                canvas.restoreToCount(save)
                return
            }
        }

        val save = canvas.save()
        canvas.translate(dx, dy)
        depth++
        try {
            if (includeGlass) {
                snapshot { capture.draw(canvas, source, owner, includeGlass = true) }
            } else {
                capture.draw(canvas, source, owner, includeGlass = false)
            }
        } finally {
            depth--
            canvas.restoreToCount(save)
        }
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
