package org.spatialplayer.ui

import android.graphics.drawable.RippleDrawable
import android.util.Log
import android.view.View
import android.view.ViewGroup
import org.spatialplayer.R

/** Installs role-tagged Backdrop materials while preserving native input/accessibility. */
object GlassInstaller {

    private fun styleForRole(role: Int, density: Float): GlassStyle? = when (role) {
        R.id.glass_role_button -> GlassStyle(
            cornerRadiusPx = 1000f * density,
            fallbackFill = 0x2BFFFFFF,
        )
        R.id.glass_role_button_active -> GlassStyle(
            cornerRadiusPx = 1000f * density,
            tint = 0x24FFFFFF,
            body = 0x990A84FF.toInt(),
            adaptiveTint = false,
            specularStrength = 1f,
            fallbackFill = 0x32FFFFFF,
        )
        R.id.glass_role_chip -> GlassStyle(
            cornerRadiusPx = 1000f * density,
            blurRadiusPx = 2.5f * density,
            tint = 0x16FFFFFF,
            fallbackFill = 0x22FFFFFF,
        )
        R.id.glass_role_chip_active -> GlassStyle(
            cornerRadiusPx = 1000f * density,
            blurRadiusPx = 2.5f * density,
            tint = 0x20FFFFFF,
            body = 0x800A84FF.toInt(),
            adaptiveTint = false,
            specularStrength = 1f,
            fallbackFill = 0x32FFFFFF,
        )
        R.id.glass_role_bar -> GlassStyle(
            cornerRadiusPx = 30f * density,
            bevelWidthPx = 48f,
            refractionPx = 160f,
            blurRadiusPx = 18f,
            tint = 0x1AFFFFFF,
            fallbackFill = 0x2BFFFFFF,
        )
        R.id.glass_role_sheet -> GlassStyle(
            cornerRadiusPx = 30f * density,
            blurRadiusPx = 24f,
        )
        R.id.glass_role_panel_active -> GlassStyle(
            cornerRadiusPx = 26f * density,
            blurRadiusPx = 18f,
            bevelWidthPx = 48f,
            refractionPx = 160f,
            tint = 0x1AFFFFFF,
            body = 0x660A84FF,
            adaptiveTint = false,
            fallbackFill = 0x32FFFFFF,
        )
        R.id.glass_role_panel -> GlassStyle(
            cornerRadiusPx = 26f * density,
            blurRadiusPx = 18f,
            bevelWidthPx = 48f,
            refractionPx = 160f,
            tint = 0x1AFFFFFF,
            fallbackFill = 0x24FFFFFF,
        )
        else -> null
    }

    @Volatile
    var installedCount: Int = 0
        private set

    @Volatile
    var watchedCount: Int = 0
        private set

    /** Swaps every tagged glass surface in [root]'s subtree for the real material. */
    fun apply(root: View) {
        val density = root.resources.displayMetrics.density
        var installed = 0
        var untagged = 0
        walk(root) { view ->
            val role = view.getTag(R.id.glass_role) ?: view.tag
            val material = if (role is Int) styleForRole(role, density) else null
            if (material == null) {
                if (view.background != null) untagged++
                return@walk
            }
            var parent: View? = view
            var sheet = false
            while (parent != null) {
                if (parent.id == R.id.sheet_panel) {
                    sheet = true
                    break
                }
                parent = parent.parent as? View
            }
            val style = if (sheet) material.copy(dimAmount = .30f) else material
            val current = view.background
            val existing = materialFromDrawable(current)
            if (existing != null) {
                existing.style = style
                if (current is RippleDrawable) view.background = existing
                if (view.getTag(R.id.haptics_attached) != true) installInteraction(view)
                return@walk
            }
            val glass = GlassDrawable(view, style).apply { radiusPx = style.cornerRadiusPx }
            view.background = glass
            installInteraction(view)
            watch(view)
            installed++
        }
        installedCount += installed
        if (installed > 0) {
            Log.i(
                TAG,
                "glass installed on $installed pane(s) in this tree ($installedCount this session), " +
                    "$untagged painted view(s) left alone; sensor=${LightSourceController.status()}",
            )
        }
    }

    private fun installInteraction(view: View) {
        if (!view.isClickable) return
        var parent = view.parent as? ViewGroup
        while (parent != null && parent !is android.widget.ScrollView &&
            parent !is android.widget.HorizontalScrollView && parent !is androidx.core.widget.NestedScrollView &&
            parent !is androidx.recyclerview.widget.RecyclerView
        ) {
            parent.clipChildren = false
            parent.clipToPadding = false
            if (parent.clipToOutline) break
            parent = parent.parent as? ViewGroup
        }
        Haptics.attachTo(view)
    }

    /** Registers a view with the shared backdrop for as long as it is on screen. */
    fun watch(view: View) {
        if (view.isAttachedToWindow) {
            GlassBackdrop.watch(view)
            LightSourceController.register(view)
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            private var watching = view.isAttachedToWindow

            override fun onViewAttachedToWindow(v: View) {
                if (!watching) {
                    watching = true
                    GlassBackdrop.watch(v)
                    LightSourceController.register(v)
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                if (watching) {
                    watching = false
                    GlassBackdrop.unwatch(v)
                    LightSourceController.unregister(v)
                }
            }
        })
    }

    private fun materialFromDrawable(bg: android.graphics.drawable.Drawable?): GlassDrawable? {
        if (bg is GlassDrawable) return bg
        if (bg is RippleDrawable) {
            for (i in 0 until bg.numberOfLayers) {
                val layer = bg.getDrawable(i)
                if (layer is GlassDrawable) return layer
            }
        }
        return null
    }

    internal fun material(view: View): GlassDrawable? = materialFromDrawable(view.background)

    internal fun isGlass(view: View): Boolean =
        view is LiquidGlassView || view is GlassSwitch || view is GlassSlider || view is SeekBarView || material(view) != null

    private fun walk(view: View, visit: (View) -> Unit) {
        visit(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) walk(view.getChildAt(i), visit)
        }
    }

    private const val TAG = "GlassInstaller"
}
