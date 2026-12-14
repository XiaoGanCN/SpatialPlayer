package org.spatialplayer.ui

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import org.spatialplayer.R

/**
 * Optional Liquid Glass subtitle pill overlay.
 *
 * Renders active text cues inside a real `GlassDrawable` chip (`R.id.glass_role_panel`) that
 * refracts and blurs the live video frame behind the subtitles, matching the player's glass
 * language. Disabled by default so users can opt in from the Subtitles sheet.
 *
 * The pill stays attached and pre-warmed (`INVISIBLE` at `alpha = 0`) while hidden so the
 * Compose glass bridge incurs zero cold-start delay when a subtitle arrives, and fades in/out
 * with the same gentle scale/opacity envelope as the volume & brightness HUD pills.
 */
class GlassSubtitleOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val enterInterpolator = PathInterpolator(0f, 0f, 0.2f, 1f)
    private val exitInterpolator = DecelerateInterpolator()

    private val pill = TextView(context).apply {
        setBackgroundResource(R.drawable.bg_glass_panel)
        setTag(R.id.glass_role, R.id.glass_role_panel)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        typeface = UiTypography.body(context)
        setShadowLayer(2f * density, 0f, 1f * density, 0x66000000)
        val padH = (16f * density).toInt()
        val padV = (8f * density).toInt()
        setPadding(padH, padV, padH, padV)
        alpha = 0f
        visibility = INVISIBLE
    }

    private var glassInstalled = false
    private var showing = false
    private val pendingHide = Runnable { fadeOutNow() }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false
        clipToPadding = false
        val params = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            marginStart = (20f * density).toInt()
            marginEnd = (20f * density).toInt()
        }
        addView(pill, params)
    }

    fun setStyle(textSizeSp: Float, bottomFraction: Float, viewportHeight: Int) {
        pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
        val lp = pill.layoutParams as LayoutParams
        val bottomMargin = (viewportHeight * bottomFraction).toInt().coerceAtLeast((18f * density).toInt())
        if (lp.bottomMargin != bottomMargin) {
            lp.bottomMargin = bottomMargin
            pill.layoutParams = lp
        }
    }

    fun setCueText(text: CharSequence?, immediate: Boolean = false) {
        val clean = text?.toString()?.trim()
        if (clean.isNullOrEmpty()) {
            removeCallbacks(pendingHide)
            if (immediate) {
                showing = false
                stopAnim()
                pill.alpha = 0f
                pill.scaleX = 1f
                pill.scaleY = 1f
                pill.visibility = INVISIBLE
                pill.text = ""
            } else if (showing || pill.visibility == VISIBLE) {
                // Brief grace window avoids blinking on 1-frame gaps between adjacent dialogue lines.
                postDelayed(pendingHide, EMPTY_GRACE_MS)
            }
            return
        }

        removeCallbacks(pendingHide)
        ensureGlassInstalled()
        val textChanged = pill.text.toString() != clean
        if (textChanged) {
            pill.text = clean
        }

        if (showing && pill.visibility == VISIBLE && pill.alpha > 0.85f) {
            // Already visible: update in place seamlessly like volume/brightness HUD updates.
            stopAnim()
            pill.alpha = 1f
            pill.scaleX = 1f
            pill.scaleY = 1f
            return
        }

        showing = true
        stopAnim()
        // Wake the live video backdrop immediately so PixelCopy refreshes before the glass
        // pill becomes opaque, eliminating the single stale-frame background jolt on fade-in.
        GlassBackdrop.wakeVideo(pill)
        val fromAlpha = if (pill.visibility == VISIBLE) pill.alpha else 0f
        pill.visibility = VISIBLE
        pill.alpha = fromAlpha
        if (fromAlpha < 0.1f) {
            pill.scaleX = 0.96f
            pill.scaleY = 0.96f
            // Defer 1 vsync (~8 ms) so both the new text width layout and fresh PixelCopy land
            // before alpha becomes visible.
            pill.postOnAnimation {
                if (!showing) return@postOnAnimation
                pill.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(FADE_IN_MS)
                    .setInterpolator(enterInterpolator)
                    .start()
            }
        } else {
            pill.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(FADE_IN_MS)
                .setInterpolator(enterInterpolator)
                .start()
        }
    }

    private fun fadeOutNow() {
        showing = false
        stopAnim()
        if (pill.visibility != VISIBLE || pill.alpha <= 0.01f) {
            pill.alpha = 0f
            pill.visibility = INVISIBLE
            pill.text = ""
            return
        }
        pill.animate()
            .alpha(0f)
            .scaleX(0.96f)
            .scaleY(0.96f)
            .setDuration(FADE_OUT_MS)
            .setInterpolator(exitInterpolator)
            .withEndAction {
                if (!showing) {
                    pill.visibility = INVISIBLE
                    pill.scaleX = 1f
                    pill.scaleY = 1f
                    pill.text = ""
                }
            }
            .start()
    }

    private fun stopAnim() {
        pill.animate().cancel()
        pill.animate().setListener(null)
    }

    fun warmUp() {
        if (glassInstalled) return
        if (isAttachedToWindow) ensureGlassInstalled() else post { ensureGlassInstalled() }
    }

    private fun ensureGlassInstalled() {
        if (!glassInstalled && isAttachedToWindow) {
            glassInstalled = true
            GlassInstaller.apply(pill)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Only pre-warm the glass Compose bridge when Liquid Glass subtitles are actually enabled.
        if (!glassInstalled && visibility == VISIBLE) {
            post { ensureGlassInstalled() }
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(pendingHide)
        stopAnim()
        super.onDetachedFromWindow()
    }

    private companion object {
        // Fast initial ramp (~70% visible in 35 ms) leaves headroom so cues land right on time.
        const val FADE_IN_MS = 90L
        const val FADE_OUT_MS = 170L
        const val EMPTY_GRACE_MS = 45L
    }
}
