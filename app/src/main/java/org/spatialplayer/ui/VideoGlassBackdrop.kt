package org.spatialplayer.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Choreographer
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import kotlin.math.roundToInt

/** Only native video needs readback. The copied SDR preview is blurred by the same GPU lens chain. */
internal class VideoGlassBackdrop(private val owner: View) {
    var source: SurfaceView? = null
        set(value) {
            if (field === value) return
            field = value
            if (value != null) textureSource = null
            generation++
            lastGeometry.setEmpty()
            synchronized(bufferLock) {
                front = null; previousFront = null; buffers.fill(null)
            }
        }
    var textureSource: TextureView? = null
        set(value) {
            if (field === value) return
            field = value
            if (value != null) source = null
            generation++
            lastGeometry.setEmpty()
            synchronized(bufferLock) {
                front = null; previousFront = null; buffers.fill(null)
            }
        }
    private val activeView: View? get() = textureSource ?: source
    val hasFrame: Boolean get() = front != null && frameWidth > 0 && frameHeight > 0 && activeView != null
    var ambientColors: ((Int, Int, Int, Int) -> Unit)? = null
        set(value) {
            val wasNull = field == null
            field = value
            if (value != null && running && (idlePaused || wasNull)) {
                if (wasNull) lastAmbientRequest = 0L
                idlePaused = false
                choreographer.removeFrameCallback(tick)
                choreographer.postFrameCallback(tick)
            }
        }
    private var sourceFrameRate = 30f
    private var rateSampleAt = 0L
    private var rateSampleFrames = 0L

    fun observeFrameRate(declared: Float, rendered: Long) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (declared.isFinite() && declared > 0) {
            sourceFrameRate = declared
            rateSampleAt = now; rateSampleFrames = rendered
        } else if (rateSampleAt == 0L || rendered < rateSampleFrames) {
            rateSampleAt = now; rateSampleFrames = rendered
        } else if (now - rateSampleAt >= 750L) {
            val frames = rendered - rateSampleFrames
            // Matroska often omits Format.frameRate. Use observed hardware output cadence.
            if (frames >= 4) sourceFrameRate = (frames * 1000f / (now - rateSampleAt)).coerceIn(1f, 120f)
            rateSampleAt = now; rateSampleFrames = rendered
        }
    }

    private var lastUiRequest = 0L
    @Volatile private var lastAmbient = 0L
    @Volatile private var lastCopyResult = -1
    private var idlePaused = false

    internal fun debugState() =
        "running=$running inFlight=$inFlight frame=${frameWidth}x$frameHeight source=${source?.width}x${source?.height} valid=${source?.holder?.surface?.isValid} shown=${source?.isShown} window=${owner.windowVisibility} panes=${GlassBackdrop.hasVisiblePanes(owner)} copyMs=$copyLatencyMs sourceFps=$sourceFrameRate result=$lastCopyResult"

    @Volatile private var generation = 0
    private var waitingForFormat = false
    private val lastGeometry = RectF()

    fun setFrameSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) {
            if (!waitingForFormat) generation++
            waitingForFormat = true
            return
        }
        waitingForFormat = false
        if (frameWidth == width && frameHeight == height) return
        frameWidth = width; frameHeight = height
        generation++
        synchronized(bufferLock) {
            front = null; previousFront = null; buffers.fill(null)
        }
    }

    private var frameWidth = 0
    private var frameHeight = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bufferLock = Any()
    @Volatile private var running = false
    private val pending = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Bitmap, Boolean>())
    private val inFlight get() = synchronized(bufferLock) { pending.isNotEmpty() }
    private var requestedSerial = 0L
    private var displayedSerial = 0L
    private var previousFront: Bitmap? = null
    @Volatile private var front: Bitmap? = null
    private var comparing: Bitmap? = null
    private val buffers = arrayOfNulls<Bitmap>(6)
    private var ambientBuffer: Bitmap? = null
    private var ambientInFlight = false
    private var bufferIndex = 0
    private var copyLatencyMs = 0L
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val srcRect = Rect()
    private val sourcePosition = IntArray(2)
    private val ownerPosition = IntArray(2)
    private val destination = RectF()
    private val geometryPosition = IntArray(2)
    private var geometryX = Int.MIN_VALUE
    private var geometryY = Int.MIN_VALUE
    private var geometryWidth = 0
    private var geometryHeight = 0
    private var geometryScaleX = 0f
    private var geometryScaleY = 0f
    private val scaleOut = FloatArray(2)

    private fun effectiveScale(view: View) {
        var sx = 1f
        var sy = 1f
        var v: View? = view
        while (v != null) {
            sx *= v.scaleX
            sy *= v.scaleY
            v = v.parent as? View
        }
        scaleOut[0] = sx
        scaleOut[1] = sy
    }

    fun geometryChanged(): Boolean {
        val view = activeView ?: return false
        view.getLocationOnScreen(geometryPosition)
        effectiveScale(view)
        val sx = scaleOut[0]
        val sy = scaleOut[1]
        val changed = geometryX != geometryPosition[0] || geometryY != geometryPosition[1] ||
            geometryWidth != view.width || geometryHeight != view.height || geometryScaleX != sx || geometryScaleY != sy
        geometryX = geometryPosition[0]; geometryY = geometryPosition[1]
        geometryWidth = view.width; geometryHeight = view.height; geometryScaleX = sx; geometryScaleY = sy
        val surfaceReady = (view is SurfaceView && view.holder.surface.isValid) ||
            (view is TextureView && view.isAvailable)
        if ((!waitingForFormat && surfaceReady) || lastGeometry.isEmpty) {
            lastGeometry.set(
                geometryX.toFloat(),
                geometryY.toFloat(),
                geometryX + geometryWidth * sx,
                geometryY + geometryHeight * sy,
            )
        }
        return changed
    }

    private val choreographer = Choreographer.getInstance()
    private var lastAmbientRequest = 0L
    private val tick = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val visible = owner.windowVisibility == View.VISIBLE
            val panes = visible && GlassBackdrop.hasVisiblePanes(owner)
            // Sample at up to 1.5x source frame rate capped at 60 Hz (never oversampling 60fps
            // video at 120 Hz), keeping live glass motion smooth while halving GPU readback contention.
            val targetHz = if (sourceFrameRate > 0f) (sourceFrameRate * 1.5f).coerceIn(30f, 60f) else 60f
            val interval = (1_000_000_000.0 / targetHz).toLong() - 500_000L
            if (panes && frameTimeNanos - lastUiRequest >= interval) {
                copy(ambientOnly = false)
                lastUiRequest = frameTimeNanos
                lastAmbientRequest = frameTimeNanos
            } else if (!panes && visible && ambientColors != null && frameTimeNanos - lastAmbientRequest > 900_000_000L) {
                // Use a tiny 64px copy when controls are hidden and only ambient edge glow is active.
                copy(ambientOnly = true)
                lastAmbientRequest = frameTimeNanos
            }
            if (panes) {
                idlePaused = false
                choreographer.postFrameCallback(this)
            } else if (visible && ambientColors != null) {
                idlePaused = false
                val remainingMs = ((900_000_000L - (frameTimeNanos - lastAmbientRequest)) / 1_000_000L)
                    .coerceIn(150L, 900L)
                choreographer.postFrameCallbackDelayed(this, remainingMs)
            } else {
                // Zero idle Choreographer wakeups during full-screen playback with controls hidden
                // and ambient glow disabled; wake() restarts immediately when any glass pane appears.
                idlePaused = true
            }
        }
    }

    fun start() {
        GlassBackdrop.video(owner, this)
        if (running) {
            wake()
            return
        }
        running = true
        idlePaused = false
        choreographer.postFrameCallback(tick)
    }

    fun wake() {
        lastUiRequest = 0L
        if (!running) return
        idlePaused = false
        choreographer.removeFrameCallback(tick)
        if (owner.windowVisibility == View.VISIBLE) {
            copy(ambientOnly = false)
            lastUiRequest = System.nanoTime()
            lastAmbientRequest = lastUiRequest
        }
        choreographer.postFrameCallback(tick)
    }

    fun stop() {
        running = false
        idlePaused = false
        choreographer.removeFrameCallback(tick)
    }

    fun release() {
        stop()
        ambientColors = null
        GlassBackdrop.video(owner, null)
        synchronized(bufferLock) {
            front = null
            previousFront = null
            buffers.fill(null)
            ambientBuffer = null
            ambientInFlight = false
        }
    }

    private fun sampleEdge(bitmap: Bitmap, horizontal: Boolean, far: Boolean): Int {
        var r = 0; var g = 0; var b = 0
        val w = bitmap.width - 1
        val h = bitmap.height - 1
        for (i in 0 until 24) {
            val x = if (horizontal) i * w / 23 else if (far) w else 0
            val y = if (!horizontal) i * h / 23 else if (far) h else 0
            val color = bitmap.getPixel(x, y)
            r += android.graphics.Color.red(color)
            g += android.graphics.Color.green(color)
            b += android.graphics.Color.blue(color)
        }
        return android.graphics.Color.rgb(r / 24, g / 24, b / 24)
    }

    private fun copy(ambientOnly: Boolean) {
        val tex = textureSource
        if (tex != null) {
            copyFromTexture(tex, ambientOnly)
            return
        }
        val surface = source ?: return
        if (waitingForFormat) return
        if (!surface.isShown || !surface.holder.surface.isValid || frameWidth <= 0 || frameHeight <= 0) return

        if (ambientOnly) {
            val scale = minOf(1f, AMBIENT_MAX_DIM / maxOf(frameWidth, frameHeight))
            val w = (frameWidth * scale).roundToInt().coerceAtLeast(2)
            val h = (frameHeight * scale).roundToInt().coerceAtLeast(2)
            val target = synchronized(bufferLock) {
                if (ambientInFlight) return
                val bmp = ambientBuffer?.takeIf { it.width == w && it.height == h }
                    ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { ambientBuffer = it }
                ambientInFlight = true
                bmp
            }
            val requestGeneration = generation
            srcRect.set(0, 0, frameWidth, frameHeight)
            try {
                PixelCopy.request(surface, srcRect, target, { result ->
                    var top = 0; var bottom = 0; var left = 0; var right = 0
                    var hasAmbient = false
                    if (result == PixelCopy.SUCCESS && running && requestGeneration == generation) {
                        lastAmbient = android.os.SystemClock.uptimeMillis()
                        top = sampleEdge(target, horizontal = true, far = false)
                        bottom = sampleEdge(target, horizontal = true, far = true)
                        left = sampleEdge(target, horizontal = false, far = false)
                        right = sampleEdge(target, horizontal = false, far = true)
                        hasAmbient = true
                    }
                    mainHandler.post {
                        synchronized(bufferLock) { ambientInFlight = false }
                        if (hasAmbient && running && requestGeneration == generation && source === surface) {
                            ambientColors?.invoke(top, bottom, left, right)
                        }
                    }
                }, copyHandler)
            } catch (_: IllegalArgumentException) {
                synchronized(bufferLock) { ambientInFlight = false }
            }
            return
        }

        // 320px max dim is well below every glass blur kernel (14-30 physical px) while cutting
        // PixelCopy readback, sameAs() scan, and GPU texture upload bandwidth by 2.56x vs 512px.
        val scale = minOf(1f, GLASS_MAX_DIM / maxOf(frameWidth, frameHeight))
        val w = (frameWidth * scale).roundToInt().coerceAtLeast(2)
        val h = (frameHeight * scale).roundToInt().coerceAtLeast(2)
        val target = synchronized(bufferLock) {
            if (pending.size >= 2) return
            var checked = 0
            while (checked < buffers.size &&
                buffers[bufferIndex]?.let { it === front || it === previousFront || it === comparing || it in pending } == true
            ) {
                bufferIndex = (bufferIndex + 1) % buffers.size
                checked++
            }
            val index = bufferIndex
            val bmp = buffers[index]?.takeIf { it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            buffers[index] = bmp
            bufferIndex = (index + 1) % buffers.size
            pending.add(bmp)
            bmp
        }
        val copyStarted = android.os.SystemClock.elapsedRealtimeNanos()
        val serial = ++requestedSerial
        val requestGeneration = generation
        val wantAmbient = ambientColors != null
        srcRect.set(0, 0, frameWidth, frameHeight)
        try {
            PixelCopy.request(surface, srcRect, target, { result ->
                lastCopyResult = result
                var prevSnap: Bitmap? = null
                var changed = false
                var top = 0; var bottom = 0; var left = 0; var right = 0
                var hasAmbient = false
                var latencyMs = 0L
                if (result == PixelCopy.SUCCESS && running && requestGeneration == generation) {
                    latencyMs = (android.os.SystemClock.elapsedRealtimeNanos() - copyStarted) / 1_000_000L
                    prevSnap = synchronized(bufferLock) { front.also { comparing = it } }
                    try {
                        changed = prevSnap == null || !target.sameAs(prevSnap)
                        val now = android.os.SystemClock.uptimeMillis()
                        if (wantAmbient && now - lastAmbient >= 850L) {
                            lastAmbient = now
                            top = sampleEdge(target, horizontal = true, far = false)
                            bottom = sampleEdge(target, horizontal = true, far = true)
                            left = sampleEdge(target, horizontal = false, far = false)
                            right = sampleEdge(target, horizontal = false, far = true)
                            hasAmbient = true
                        }
                    } finally {
                        synchronized(bufferLock) { comparing = null }
                    }
                }
                mainHandler.post {
                    synchronized(bufferLock) { pending.remove(target) }
                    if (result == PixelCopy.SUCCESS && running && requestGeneration == generation && source === surface && serial > displayedSerial) {
                        displayedSerial = serial
                        copyLatencyMs = latencyMs
                        val previous = front
                        if (changed || previous !== prevSnap) {
                            synchronized(bufferLock) {
                                previousFront = previous
                                front = target
                            }
                            GlassBackdrop.invalidateVideo(owner)
                        }
                        if (hasAmbient) {
                            ambientColors?.invoke(top, bottom, left, right)
                        }
                    }
                }
            }, copyHandler)
        } catch (_: IllegalArgumentException) {
            synchronized(bufferLock) { pending.remove(target) }
        }
    }

    private fun copyFromTexture(tex: TextureView, ambientOnly: Boolean) {
        if (waitingForFormat || !tex.isShown || !tex.isAvailable || frameWidth <= 0 || frameHeight <= 0) return
        if (ambientOnly) {
            val scale = minOf(1f, AMBIENT_MAX_DIM / maxOf(frameWidth, frameHeight))
            val w = (frameWidth * scale).roundToInt().coerceAtLeast(2)
            val h = (frameHeight * scale).roundToInt().coerceAtLeast(2)
            val target = synchronized(bufferLock) {
                if (ambientInFlight) return
                val bmp = ambientBuffer?.takeIf { it.width == w && it.height == h }
                    ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { ambientBuffer = it }
                ambientInFlight = true
                bmp
            }
            val captured = runCatching { tex.getBitmap(target) }.getOrNull()
            if (captured == null) {
                synchronized(bufferLock) { ambientInFlight = false }
                return
            }
            val requestGeneration = generation
            copyHandler.post {
                val top = sampleEdge(target, horizontal = true, far = false)
                val bottom = sampleEdge(target, horizontal = true, far = true)
                val left = sampleEdge(target, horizontal = false, far = false)
                val right = sampleEdge(target, horizontal = false, far = true)
                lastAmbient = android.os.SystemClock.uptimeMillis()
                mainHandler.post {
                    synchronized(bufferLock) { ambientInFlight = false }
                    if (running && requestGeneration == generation && textureSource === tex) {
                        ambientColors?.invoke(top, bottom, left, right)
                    }
                }
            }
            return
        }

        val scale = minOf(1f, GLASS_MAX_DIM / maxOf(frameWidth, frameHeight))
        val w = (frameWidth * scale).roundToInt().coerceAtLeast(2)
        val h = (frameHeight * scale).roundToInt().coerceAtLeast(2)
        val target = synchronized(bufferLock) {
            if (pending.size >= 2) return
            var checked = 0
            while (checked < buffers.size &&
                buffers[bufferIndex]?.let { it === front || it === previousFront || it === comparing || it in pending } == true
            ) {
                bufferIndex = (bufferIndex + 1) % buffers.size
                checked++
            }
            val index = bufferIndex
            val bmp = buffers[index]?.takeIf { it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            buffers[index] = bmp
            bufferIndex = (index + 1) % buffers.size
            pending.add(bmp)
            bmp
        }
        val copyStarted = android.os.SystemClock.elapsedRealtimeNanos()
        val captured = runCatching { tex.getBitmap(target) }.getOrNull()
        if (captured == null) {
            synchronized(bufferLock) { pending.remove(target) }
            return
        }
        val serial = ++requestedSerial
        val requestGeneration = generation
        val wantAmbient = ambientColors != null
        copyHandler.post {
            val latencyMs = (android.os.SystemClock.elapsedRealtimeNanos() - copyStarted) / 1_000_000L
            val prevSnap = synchronized(bufferLock) { front.also { comparing = it } }
            var changed = false
            var top = 0; var bottom = 0; var left = 0; var right = 0
            var hasAmbient = false
            try {
                changed = prevSnap == null || !target.sameAs(prevSnap)
                val now = android.os.SystemClock.uptimeMillis()
                if (wantAmbient && now - lastAmbient >= 850L) {
                    lastAmbient = now
                    top = sampleEdge(target, horizontal = true, far = false)
                    bottom = sampleEdge(target, horizontal = true, far = true)
                    left = sampleEdge(target, horizontal = false, far = false)
                    right = sampleEdge(target, horizontal = false, far = true)
                    hasAmbient = true
                }
            } finally {
                synchronized(bufferLock) { comparing = null }
            }
            mainHandler.post {
                synchronized(bufferLock) { pending.remove(target) }
                if (running && requestGeneration == generation && textureSource === tex && serial > displayedSerial) {
                    displayedSerial = serial
                    copyLatencyMs = latencyMs
                    val previous = front
                    if (changed || previous !== prevSnap) {
                        synchronized(bufferLock) {
                            previousFront = previous
                            front = target
                        }
                        GlassBackdrop.invalidateVideo(owner)
                    }
                    if (hasAmbient) {
                        ambientColors?.invoke(top, bottom, left, right)
                    }
                }
            }
        }
    }

    fun draw(
        canvas: Canvas,
        pane: View,
        paneScreenX: Int = Int.MIN_VALUE,
        paneScreenY: Int = Int.MIN_VALUE,
    ) {
        val view = activeView ?: return
        val bitmap = front ?: return
        val ox: Int
        val oy: Int
        if (paneScreenX != Int.MIN_VALUE && paneScreenY != Int.MIN_VALUE) {
            ox = paneScreenX
            oy = paneScreenY
        } else {
            pane.getLocationOnScreen(ownerPosition)
            ox = ownerPosition[0]
            oy = ownerPosition[1]
        }
        // geometryChanged() refreshes lastGeometry once per frame in GlassBackdrop's OnPreDrawListener;
        // only fall back to querying view geometry here if lastGeometry has not been populated yet.
        if (lastGeometry.isEmpty) {
            view.getLocationOnScreen(sourcePosition)
            effectiveScale(view)
            lastGeometry.set(
                sourcePosition[0].toFloat(),
                sourcePosition[1].toFloat(),
                sourcePosition[0] + view.width * scaleOut[0],
                sourcePosition[1] + view.height * scaleOut[1],
            )
        }
        destination.set(lastGeometry)
        destination.offset(-ox.toFloat(), -oy.toFloat())
        canvas.drawBitmap(bitmap, null, destination, paint)
    }

    private companion object {
        const val GLASS_MAX_DIM = 320f
        const val AMBIENT_MAX_DIM = 64f

        private val copyThread = HandlerThread("video-glass-copy").apply {
            isDaemon = true
            start()
        }
        private val copyHandler = Handler(copyThread.looper)
    }
}
