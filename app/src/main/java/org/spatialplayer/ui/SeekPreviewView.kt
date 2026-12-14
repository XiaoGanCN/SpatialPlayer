package org.spatialplayer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.AttributeSet
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.spatialplayer.R
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Liquid Glass seek thumbnail preview card shown above the progress bar while dragging.
 *
 * Uses a single low-priority background thread with latest-only coalescing and keyframe-only
 * (`OPTION_CLOSEST_SYNC`) downscaled extraction, opening `MediaMetadataRetriever` only while
 * scrubbing and releasing it immediately on release so it never contends with HDR playback.
 */
class SeekPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    private val appContext = context.applicationContext
    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())

    private val thumbView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(0xFF0E1117.toInt())
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, 14f * density)
            }
        }
        clipToOutline = true
        visibility = GONE
    }

    private val timeView = TextView(context).apply {
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(6), dp(5), dp(6), dp(1))
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "seek-preview").apply { isDaemon = true }
    }

    private val cache = object : LruCache<Long, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount
    }

    private var currentUri: Uri? = null
    private var retriever: MediaMetadataRetriever? = null
    private var retrieverUri: Uri? = null
    private var retrieverBroken = false
    private var hasVideo = false
    private val scrubbing = AtomicBoolean(false)
    private val workerRunning = AtomicBoolean(false)
    private val pendingTimeMs = AtomicLong(-1L)
    private val sessionGen = AtomicInteger(0)
    private var glassInstalled = false

    private val selfLoc = IntArray(2)
    private val barLoc = IntArray(2)
    private val capsuleLoc = IntArray(2)

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        setBackgroundResource(R.drawable.bg_glass_panel)
        setTag(R.id.glass_role, R.id.glass_role_panel)
        val pad = dp(8)
        setPadding(pad, pad, pad, dp(6))
        addView(thumbView, LayoutParams(dp(160), dp(90)))
        addView(timeView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        visibility = GONE
    }

    fun setMedia(uri: Uri?) {
        if (uri == currentUri) return
        currentUri = uri
        sessionGen.incrementAndGet()
        cache.evictAll()
        retrieverBroken = false
        thumbView.setImageDrawable(null)
        thumbView.visibility = GONE
        releaseRetrieverAsync()
    }

    fun startScrub(uri: Uri?, video: Boolean, landscape: Boolean) {
        setMedia(uri)
        hasVideo = video
        val targetW = dp(if (landscape) 136 else 164)
        val targetH = dp(if (landscape) 76 else 92)
        val lp = thumbView.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            thumbView.layoutParams = lp
        }
        scrubbing.set(true)
        if (!glassInstalled && isAttachedToWindow) {
            glassInstalled = true
            GlassInstaller.apply(this)
        }
        if (visibility != VISIBLE) {
            GlassBackdrop.wakeVideo(this)
            alpha = 0f
            scaleX = 0.94f
            scaleY = 0.94f
            visibility = VISIBLE
            animate().setListener(null).cancel()
            animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120L).start()
        }
    }

    fun updateScrub(
        positionMs: Long,
        fraction: Float,
        seekBar: View,
        anchorTopView: View,
        parentOverlay: View,
    ) {
        if (!scrubbing.get()) return
        timeView.text = TextSpans.timecode(positionMs.coerceAtLeast(0L))
        positionOver(fraction, seekBar, anchorTopView, parentOverlay)

        if (!hasVideo || currentUri == null || retrieverBroken) {
            thumbView.visibility = GONE
            return
        }

        val bucket = positionMs.coerceAtLeast(0L) / BUCKET_MS
        val cached = cache.get(bucket)
        if (cached != null) {
            if (thumbView.visibility != VISIBLE) thumbView.visibility = VISIBLE
            thumbView.setImageBitmap(cached)
            return
        }

        pendingTimeMs.set(positionMs.coerceAtLeast(0L))
        scheduleDecode()
    }

    fun endScrub() {
        scrubbing.set(false)
        pendingTimeMs.set(-1L)
        sessionGen.incrementAndGet()
        if (visibility == VISIBLE) {
            animate().setListener(null).cancel()
            animate()
                .alpha(0f)
                .scaleX(0.95f)
                .scaleY(0.95f)
                .setDuration(110L)
                .withEndAction {
                    if (!scrubbing.get()) visibility = GONE
                }
                .start()
        }
        releaseRetrieverAsync()
    }

    fun release() {
        scrubbing.set(false)
        pendingTimeMs.set(-1L)
        sessionGen.incrementAndGet()
        releaseRetrieverAsync()
        cache.evictAll()
        executor.shutdownNow()
    }

    private fun positionOver(
        fraction: Float,
        seekBar: View,
        anchorTopView: View,
        parentOverlay: View,
    ) {
        val cardW = width.takeIf { it > 0 } ?: dp(180)
        val cardH = height.takeIf { it > 0 } ?: dp(126)
        parentOverlay.getLocationOnScreen(selfLoc)
        seekBar.getLocationOnScreen(barLoc)
        anchorTopView.getLocationOnScreen(capsuleLoc)

        val barLeftInOverlay = (barLoc[0] - selfLoc[0]).toFloat()
        val thumbCenterX = barLeftInOverlay + seekBar.width * fraction.coerceIn(0f, 1f)
        val margin = dp(12).toFloat()
        val maxX = (parentOverlay.width - cardW - margin).coerceAtLeast(margin)
        translationX = (thumbCenterX - cardW * 0.5f).coerceIn(margin, maxX)

        val capsuleTopInOverlay = (capsuleLoc[1] - selfLoc[1]).toFloat()
        val desiredY = (capsuleTopInOverlay - cardH - dp(12)).coerceAtLeast(dp(64).toFloat())
        translationY = desiredY
    }

    private fun scheduleDecode() {
        if (executor.isShutdown || !workerRunning.compareAndSet(false, true)) return
        val gen = sessionGen.get()
        val uri = currentUri ?: run {
            workerRunning.set(false)
            return
        }
        runCatching {
            executor.execute {
                try {
                    while (scrubbing.get() && sessionGen.get() == gen && !retrieverBroken) {
                        val ms = pendingTimeMs.getAndSet(-1L)
                        if (ms < 0L) break
                        val bucket = ms / BUCKET_MS
                        if (cache.get(bucket) != null) continue
                        val bmp = extractFrame(uri, bucket * BUCKET_MS)
                        if (bmp != null && scrubbing.get() && sessionGen.get() == gen) {
                            cache.put(bucket, bmp)
                            mainHandler.post {
                                if (scrubbing.get() && sessionGen.get() == gen) {
                                    if (thumbView.visibility != VISIBLE) thumbView.visibility = VISIBLE
                                    thumbView.setImageBitmap(bmp)
                                }
                            }
                        }
                        // Light throttle so rapid dragging coalesces cleanly without starving playback.
                        runCatching { Thread.sleep(DECODE_THROTTLE_MS) }
                    }
                } finally {
                    workerRunning.set(false)
                    if (scrubbing.get() && pendingTimeMs.get() >= 0L && sessionGen.get() == gen && !retrieverBroken) {
                        scheduleDecode()
                    }
                }
            }
        }.onFailure {
            workerRunning.set(false)
        }
    }

    private fun extractFrame(uri: Uri, timeMs: Long): Bitmap? {
        return try {
            val r = retriever?.takeIf { retrieverUri == uri } ?: MediaMetadataRetriever().also {
                runCatching { retriever?.release() }
                it.setDataSource(appContext, uri)
                retriever = it
                retrieverUri = uri
            }
            val raw = r.getScaledFrameAtTime(
                timeMs * 1_000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                THUMB_W,
                THUMB_H,
            ) ?: return null
            if (raw.config == Bitmap.Config.HARDWARE) {
                val soft = raw.copy(Bitmap.Config.ARGB_8888, false)
                raw.recycle()
                soft
            } else {
                raw
            }
        } catch (_: Throwable) {
            retrieverBroken = true
            runCatching { retriever?.release() }
            retriever = null
            retrieverUri = null
            null
        }
    }

    private fun releaseRetrieverAsync() {
        if (executor.isShutdown) {
            runCatching { retriever?.release() }
            retriever = null
            retrieverUri = null
            return
        }
        runCatching {
            executor.execute {
                runCatching { retriever?.release() }
                retriever = null
                retrieverUri = null
            }
        }
    }

    override fun onDetachedFromWindow() {
        scrubbing.set(false)
        pendingTimeMs.set(-1L)
        releaseRetrieverAsync()
        super.onDetachedFromWindow()
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private companion object {
        const val THUMB_W = 256
        const val THUMB_H = 144
        const val BUCKET_MS = 2_000L
        const val DECODE_THROTTLE_MS = 85L
        const val MAX_CACHE_BYTES = 4 * 1024 * 1024
    }
}
