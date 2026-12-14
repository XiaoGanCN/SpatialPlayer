package org.spatialplayer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.spatialplayer.R
import kotlin.math.abs
import kotlin.math.tanh

/** Adaptive clipped Backdrop shell with progressive header blur and draggable handle bar. */
internal class GlassSheetLayout(
    context: Context,
    label: String,
    close: () -> Unit,
    back: (() -> Unit)? = null,
) : LinearLayout(context) {
    val title = TextView(context).apply {
        text = label
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        textSize = 18f
        typeface = UiTypography.body(context)
        setTextColor(Color.WHITE)
    }

    private fun column() = LinearLayout(context).apply {
        orientation = VERTICAL
        id = R.id.sheet_content
        setPadding(dp(16), dp(4), dp(16), dp(20))
    }

    var content = column()
        private set
    private var published = content
    private var pending: View? = null
    private var transitionPending = false
    internal val publishedRows: Int
        get() = if (published.isShown && published.alpha > .001f) published.childCount else 0

    private val pages = object : FrameLayout(context) {
        override fun onInterceptTouchEvent(event: MotionEvent) =
            transitionPending || super.onInterceptTouchEvent(event)
    }.apply { addView(content, FrameLayout.LayoutParams(-1, -2)) }

    val scroll = ScrollView(context).apply {
        overScrollMode = View.OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        clipToPadding = true
        setPadding(0, dp(80), 0, 0)
        addView(pages, LayoutParams(-1, -2))
    }

    private var closeAction = close
    private var backAction = back
    private var backButton: ImageButton? = null
    private var hostWindow: Window? = null

    /**
     * Header container (handle bar + title row) that supports vertical drag-to-dismiss while
     * letting taps on Back / Close buttons pass through unimpeded.
     */
    private val header = object : LinearLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val settleInterpolator = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
        private var downRawX = 0f
        private var downRawY = 0f
        private var startTransY = 0f
        private var dragging = false
        private var velocityTracker: VelocityTracker? = null

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startTransY = this@GlassSheetLayout.translationY
                    dragging = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                }

                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(ev)
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.15f) {
                        dragging = true
                        this@GlassSheetLayout.animate().setListener(null).cancel()
                        return true
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    velocityTracker?.recycle()
                    velocityTracker = null
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startTransY = this@GlassSheetLayout.translationY
                    dragging = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(ev)
                    val dy = ev.rawY - downRawY
                    if (!dragging && abs(dy) > touchSlop) {
                        dragging = true
                        this@GlassSheetLayout.animate().setListener(null).cancel()
                    }
                    if (dragging) {
                        val rawY = startTransY + dy
                        val appliedY = if (rawY >= 0f) {
                            rawY
                        } else {
                            // Gentle upward rubber-band resistance so the grab bar feels physical.
                            val maxOver = dp(24).toFloat()
                            -maxOver * tanh((-rawY / (maxOver * 2.5f)).toDouble()).toFloat()
                        }
                        this@GlassSheetLayout.translationY = appliedY
                        val h = this@GlassSheetLayout.height.coerceAtLeast(1).toFloat()
                        val dimFrac = (1f - (appliedY / h).coerceIn(0f, 1f))
                        hostWindow?.setDimAmount(0.22f * dimFrac)
                    }
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val canceled = ev.actionMasked == MotionEvent.ACTION_CANCEL
                    val vt = velocityTracker
                    var vy = 0f
                    if (vt != null) {
                        vt.addMovement(ev)
                        vt.computeCurrentVelocity(1000)
                        vy = vt.yVelocity
                        vt.recycle()
                        velocityTracker = null
                    }
                    val currentY = this@GlassSheetLayout.translationY
                    val dismissThreshold = dp(76).toFloat()
                    val flingThreshold = 800f * resources.displayMetrics.density
                    val shouldDismiss = dragging && !canceled && (currentY > dismissThreshold || (vy > flingThreshold && currentY > dp(16)))
                    dragging = false
                    if (shouldDismiss) {
                        Haptics.close(this@GlassSheetLayout)
                        closeAction()
                    } else if (currentY != 0f) {
                        hostWindow?.setDimAmount(0.22f)
                        this@GlassSheetLayout.animate().setListener(null).cancel()
                        this@GlassSheetLayout.animate()
                            .translationY(0f)
                            .setDuration(220L)
                            .setInterpolator(settleInterpolator)
                            .start()
                    }
                    return true
                }
            }
            return super.onTouchEvent(ev)
        }
    }.apply { orientation = VERTICAL }

    private val fade = TopFadeBlurView(context).apply {
        sourceView = pages
        contentOnly = true
    }
    private var pageGeneration = 0
    private val footer = FrameLayout(context).apply {
        visibility = GONE
        setPadding(dp(16), 0, dp(16), dp(16))
    }
    private val body = FrameLayout(context)
    var adaptToSpace: ((width: Int, height: Int) -> Boolean)? = null
    private val outlineRect = RectF()
    private val outlinePath = android.graphics.Path()
    private var outlineW = -1
    private var outlineH = -1

    init {
        orientation = VERTICAL
        id = R.id.sheet_panel
        setTag(R.id.glass_role, R.id.glass_role_sheet)
        setBackgroundResource(R.drawable.bg_glass_panel)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val w = view.width
                val h = view.height
                if (w != outlineW || h != outlineH) {
                    outlineW = w
                    outlineH = h
                    outlineRect.set(0f, 0f, w.toFloat(), h.toFloat())
                    SmoothCorners.path(outlineRect, dp(30).toFloat(), outlinePath)
                }
                outline.setPath(outlinePath)
            }
        }
        clipToOutline = true
        val handle = View(context).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0x5AFFFFFF)
                cornerRadius = dp(3).toFloat()
            }
            contentDescription = "Drag to close"
        }
        header.addView(
            handle,
            LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(10)
                bottomMargin = dp(6)
            },
        )
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(12))
        }
        fun button(icon: Int, tagName: String, description: String, action: () -> Unit) = ImageButton(context).apply {
            tag = tagName
            setTag(R.id.glass_role, R.id.glass_role_button)
            background = GlassTheme.control(context)
            setImageResource(icon)
            setColorFilter(Color.WHITE)
            contentDescription = description
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { action() }
        }
        backButton = button(R.drawable.ic_chevron_left, "sheet_back", "Back to playback controls") {
            backAction?.invoke()
        }.apply { visibility = if (back != null) VISIBLE else GONE }
        row.addView(backButton, LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) })
        row.addView(title, LayoutParams(0, -2, 1f))
        row.addView(
            button(R.drawable.ic_close, "sheet_close", "Close") { closeAction() },
            LayoutParams(dp(44), dp(44)).apply { marginStart = dp(12) },
        )
        header.addView(row, LayoutParams(-1, -2))
        addView(
            body.apply {
                addView(scroll, FrameLayout.LayoutParams(-1, -1))
                addView(fade, FrameLayout.LayoutParams(-1, dp(96)))
                addView(header, FrameLayout.LayoutParams(-1, -2))
            },
            LayoutParams(-1, 0, 1f),
        )
        addView(footer, LayoutParams(-1, -2))
    }

    internal fun bindHostWindow(window: Window?) {
        hostWindow = window
    }

    fun setFooter(view: View) {
        footer.removeAllViews()
        footer.addView(view, FrameLayout.LayoutParams(-1, -2))
        footer.visibility = VISIBLE
    }

    fun setBodyVisible(show: Boolean) {
        body.visibility = if (show) VISIBLE else GONE
        footer.setPadding(dp(16), if (show) 0 else dp(12), dp(16), if (show) dp(16) else dp(12))
    }

    /** Keep the visible page attached while replacement materials compose and record. */
    fun replaceContent(resetScroll: Boolean = false, build: (LinearLayout) -> Unit) {
        if (!isAttachedToWindow || published.childCount == 0) {
            pending?.let { pages.removeView(it) }
            pending = null
            transitionPending = false
            content.removeAllViews()
            build(content)
            if (resetScroll) scroll.scrollTo(0, 0)
            fade.invalidateContent()
            return
        }
        val generation = ++pageGeneration
        pending?.let { pages.removeView(it) }
        val old = published
        transitionPending = true
        val next = column().apply { alpha = 0f }
        content = next
        pending = next
        pages.addView(next, FrameLayout.LayoutParams(-1, -2))
        build(next)
        GlassInstaller.apply(next)
        val publish = object : Runnable {
            override fun run() {
                if (generation != pageGeneration || !next.isAttachedToWindow) {
                    if (pending === next) {
                        pages.removeView(next)
                        pending = null
                        content = published
                        transitionPending = false
                    }
                    return
                }
                if (body.visibility == VISIBLE && (!next.isLaidOut || next.width == 0 || next.height == 0)) {
                    next.postOnAnimation(this)
                    return
                }
                if (next.width > 0 && next.height > 0) {
                    org.spatialplayer.ui.backdrop.NativeBackdropRenderer.prepareTree(next)
                }
                old.visibility = GONE
                next.alpha = 1f
                pages.removeView(old)
                published = next
                pending = null
                transitionPending = false
                if (resetScroll) scroll.scrollTo(0, 0)
                fade.invalidateContent()
            }
        }
        next.post { next.postOnAnimation(publish) }
    }

    override fun onDetachedFromWindow() {
        pageGeneration++
        pending?.let { pages.removeView(it) }
        pending = null
        content = published
        transitionPending = false
        hostWindow = null
        super.onDetachedFromWindow()
    }

    fun configureHeader(label: String, close: () -> Unit, back: (() -> Unit)?) {
        title.text = label
        closeAction = close
        backAction = back
        backButton?.visibility = if (back != null) VISIBLE else GONE
    }

    fun preferredHeight(width: Int): Int {
        val side = if (width > dp(500)) dp(24) else dp(16)
        if (content.paddingLeft != side) content.setPadding(side, content.paddingTop, side, content.paddingBottom)
        header.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val top = header.measuredHeight
        if (scroll.paddingTop != top) scroll.setPadding(0, top, 0, 0)
        // Frost content only as it scrolls behind the header. Resting controls stay sharp.
        fade.solidHeightPx = (top - dp(28)).coerceAtLeast(0).toFloat()
        if (fade.layoutParams.height != top) {
            fade.layoutParams = (fade.layoutParams as FrameLayout.LayoutParams).apply { height = top }
        }
        content.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        footer.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        return (if (body.visibility == VISIBLE) top + content.measuredHeight else 0) +
            (if (footer.visibility == VISIBLE) footer.measuredHeight else 0)
    }

    private fun dp(value: Int) = GlassTheme.dp(context, value.toFloat())
}
