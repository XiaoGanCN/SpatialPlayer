package org.spatialplayer.ui

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import java.util.WeakHashMap

/** Shared material, geometry and motion for controls, sheets and editors. */
object GlassTheme {
    private val enterInterpolator = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
    private val exitInterpolator = DecelerateInterpolator(1.8f)
    private val dismissing = WeakHashMap<Dialog, Boolean>()

    fun dp(context: Context, value: Float) = (context.resources.displayMetrics.density * value).toInt()

    fun surface(context: Context, radius: Float = 24f, selected: Boolean = false) = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        if (selected) intArrayOf(0x36FFFFFF, 0x20FFFFFF) else intArrayOf(0x1FFFFFFF, 0x0DFFFFFF),
    ).apply {
        cornerRadius = dp(context, radius).toFloat()
        setStroke(dp(context, 0.5f).coerceAtLeast(1), 0x32FFFFFF)
    }

    fun control(context: Context, selected: Boolean = false): RippleDrawable {
        val mask = GradientDrawable().apply {
            cornerRadius = dp(context, 22f).toFloat()
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(0x24FFFFFF), surface(context, 22f, selected), mask)
    }

    internal fun setSheetContent(dialog: Dialog, panel: GlassSheetLayout) {
        val frame = android.widget.FrameLayout(dialog.context).apply {
            clipChildren = false
            clipToPadding = false
        }
        frame.addView(panel, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        frame.setOnClickListener { dismissSheet(dialog, panel) }
        val visible = android.graphics.Rect()
        val position = IntArray(2)
        frame.viewTreeObserver.addOnGlobalLayoutListener {
            frame.getWindowVisibleDisplayFrame(visible)
            frame.getLocationOnScreen(position)
            // Floating dialogs do not consistently receive IME resize/insets on vendor ROMs.
            // Use the actual visible frame; subtract panel's bottomMargin so the sheet rests
            // above the nav bar when idle and lifts cleanly above the IME when typing.
            val baseMargin = (panel.layoutParams as? android.widget.FrameLayout.LayoutParams)?.bottomMargin ?: 0
            val overlap = (position[1] + frame.height - visible.bottom).coerceAtLeast(0)
            val extraPad = (overlap - baseMargin).coerceAtLeast(0)
            val available = (frame.height - baseMargin - extraPad).coerceAtLeast(1)
            val adapted = panel.adaptToSpace?.invoke(frame.width, available) == true
            if (frame.paddingBottom != extraPad || adapted) {
                frame.setPadding(0, 0, 0, extraPad)
                val target = panel.preferredHeight(frame.width).coerceAtMost(available)
                if (panel.layoutParams.height != target) {
                    panel.layoutParams = panel.layoutParams.apply { height = target }
                }
            }
        }
        panel.setOnTouchListener { _, _ -> true }
        panel.bindHostWindow(dialog.window)
        dialog.setContentView(frame)
    }

    /** Animate the whole shell once; submenu navigation keeps its existing window and material. */
    internal fun showSheet(dialog: Dialog, panel: GlassSheetLayout) {
        dismissing.remove(dialog)
        GlassInstaller.apply(panel)
        panel.alpha = 0f
        panel.translationY = dp(dialog.context, 28f).toFloat()
        dialog.show()
        panel.bindHostWindow(dialog.window)
        val enter = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (!panel.isLaidOut || panel.width == 0 || panel.height == 0) {
                    panel.postOnAnimation(this)
                    return
                }
                org.spatialplayer.ui.backdrop.NativeBackdropRenderer.prepareTree(panel)
                panel.animate().setListener(null).cancel()
                panel.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(240L)
                    .setInterpolator(enterInterpolator)
                    .start()
            }
        }
        panel.postOnAnimation(enter)
    }

    /** Smoothly slides and fades any drawer sheet closed before dismissing its dialog window. */
    internal fun dismissSheet(dialog: Dialog, panel: GlassSheetLayout, onDismissed: (() -> Unit)? = null) {
        if (!dialog.isShowing) {
            dismissing.remove(dialog)
            onDismissed?.invoke()
            return
        }
        if (dismissing[dialog] == true) return
        dismissing[dialog] = true
        val startY = panel.translationY.coerceAtLeast(0f)
        val extraSlide = dp(dialog.context, 48f).toFloat()
        val targetY = maxOf(startY + extraSlide, dp(dialog.context, 64f).toFloat())
        val duration = if (startY > dp(dialog.context, 80f)) 140L else 175L
        panel.animate().setListener(null).cancel()
        panel.animate()
            .translationY(targetY)
            .alpha(0f)
            .setDuration(duration)
            .setInterpolator(exitInterpolator)
            .withEndAction {
                dismissing.remove(dialog)
                if (dialog.isShowing && panel.isAttachedToWindow) {
                    runCatching { dialog.dismiss() }
                }
                onDismissed?.invoke()
            }
            .start()
    }

    fun configureSheet(dialog: Dialog, height: Int) {
        val window = dialog.window ?: return
        HighRefreshRate.apply(window)
        window.setWindowAnimations(0)
        val ctx = dialog.context
        // The shell owns the GPU lens; a second compositor frost makes it opaque and doubles blur.
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        window.setBackgroundBlurRadius(0)
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0.22f)
        window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val metrics = ctx.getSystemService(WindowManager::class.java).currentWindowMetrics
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout(),
        )
        val visibleNavBottom = metrics.windowInsets.getInsets(
            android.view.WindowInsets.Type.navigationBars(),
        ).bottom
        val safeWidth = metrics.bounds.width() - bars.left - bars.right
        val safeHeight = metrics.bounds.height() - bars.top - visibleNavBottom
        val width = minOf(safeWidth - dp(ctx, 24f), dp(ctx, 620f)).coerceAtLeast(1)
        val panel = window.decorView.findViewById<GlassSheetLayout>(org.spatialplayer.R.id.sheet_panel)
        val natural = panel?.preferredHeight(width) ?: height
        val cap = minOf(safeHeight - dp(ctx, 24f), dp(ctx, 860f)).coerceAtLeast(1)
        val available = (cap - ((panel?.parent as? android.view.View)?.paddingBottom ?: 0)).coerceAtLeast(1)
        val bounded = natural.coerceIn(dp(ctx, 120f).coerceAtMost(available), available)
        // Span the full physical display height (y = 0, FLAG_LAYOUT_IN_SCREEN) and inset the panel
        // via bottomMargin using visible navigation-bar insets so dragging down glides all the way
        // to the true bottom of the screen even when the system navbar is hidden/disabled.
        val bottomInset = visibleNavBottom + dp(ctx, 12f)
        val windowHeight = metrics.bounds.height()
        if (window.attributes.width != width || window.attributes.height != windowHeight || window.attributes.y != 0) {
            window.attributes = window.attributes.apply {
                this.width = width
                this.height = windowHeight
                y = 0
            }
        }
        if (panel != null) {
            panel.bindHostWindow(window)
            val oldHeight = panel.height.takeIf { it > 0 } ?: panel.layoutParams.height
            val oldWidth = panel.width
            val lp = panel.layoutParams as? android.widget.FrameLayout.LayoutParams
            val marginChanged = lp != null && lp.bottomMargin != bottomInset
            if (panel.layoutParams.height != bounded || marginChanged) {
                if (lp != null) lp.bottomMargin = bottomInset
                panel.layoutParams = panel.layoutParams.apply { this.height = bounded }
                if (dialog.isShowing && panel.isLaidOut && oldHeight > 0 && oldWidth == width && bounded > oldHeight) {
                    val delta = (bounded - oldHeight).coerceAtMost(dp(ctx, 120f)).toFloat()
                    panel.animate().setListener(null).cancel()
                    panel.translationY = delta
                    panel.animate()
                        .translationY(0f)
                        .setDuration(200L)
                        .setInterpolator(enterInterpolator)
                        .start()
                }
            }
        }
        val key = metrics.bounds.width().toLong().shl(32) or metrics.bounds.height().toLong()
        if (window.decorView.getTag(org.spatialplayer.R.id.sheet_resize) == null) {
            window.decorView.setTag(org.spatialplayer.R.id.sheet_resize, key)
            window.decorView.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                val bounds = ctx.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
                val next = bounds.width().toLong().shl(32) or bounds.height().toLong()
                if (view.getTag(org.spatialplayer.R.id.sheet_resize) != next) {
                    view.setTag(org.spatialplayer.R.id.sheet_resize, next)
                    view.post { if (dialog.isShowing) configureSheet(dialog, height) }
                }
            }
        }
        dialog.setCanceledOnTouchOutside(true)
    }
}
