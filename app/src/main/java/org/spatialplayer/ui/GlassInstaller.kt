package org.spatialplayer.ui

import android.content.Context
import android.graphics.drawable.RippleDrawable
import android.util.Log
import android.view.View
import android.view.ViewGroup
import org.spatialplayer.R

/** Installs role-tagged Backdrop materials while preserving native input/accessibility. */
object GlassInstaller {

    /** The material for one role, built per context so dp becomes px. */
    private data class Role(val style: (Context) -> GlassStyle)

    /**
     * The material for each role, keyed by the tag the layout puts on the view.
     *
     * The roundness of a control is a decision about that control, not about which drawable it used
     * to wear - which is why the tag names the *role* and the role carries the shape. `bar` is wider
     * than `button` because a 40 dp control and a full-width bar are not the same object.
     */
    private fun roles(context: Context): Map<Int, Role> = mapOf(
        R.id.glass_role_button to Role { ctx ->
            GlassStyle(cornerRadiusPx = dp(ctx, 1000f), fallbackFill = 0x2BFFFFFF)
        },
        R.id.glass_role_button_active to Role { ctx ->
            GlassStyle(
                cornerRadiusPx = dp(ctx, 1000f),
                tint = 0x24FFFFFF,
                body = 0x990A84FF.toInt(),
                adaptiveTint = false,
                specularStrength = 1f,
                fallbackFill = 0x32FFFFFF,
            )
        },
        R.id.glass_role_chip to Role { ctx ->
            GlassStyle(
                cornerRadiusPx = dp(ctx, 1000f),
                blurRadiusPx = dp(ctx, 2.5f),
                tint = 0x16FFFFFF,
                fallbackFill = 0x22FFFFFF,
            )
        },
        R.id.glass_role_chip_active to Role { ctx ->
            GlassStyle(
                cornerRadiusPx = dp(ctx, 1000f),
                blurRadiusPx = dp(ctx, 2.5f),
                tint = 0x20FFFFFF,
                body = 0x800A84FF.toInt(),
                adaptiveTint = false,
                specularStrength = 1f,
                fallbackFill = 0x32FFFFFF,
            )
        },
        R.id.glass_role_bar to Role { ctx ->
            GlassStyle(
                cornerRadiusPx = dp(ctx, 30f),
                bevelWidthPx = 48f,
                refractionPx = 160f,
                blurRadiusPx = 18f,
                tint = 0x1AFFFFFF,
                fallbackFill = 0x2BFFFFFF,
            )
        },
        R.id.glass_role_sheet to Role { ctx ->
            GlassStyle(cornerRadiusPx = dp(ctx, 30f), blurRadiusPx = 24f)
        },
        R.id.glass_role_panel_active to Role { ctx ->
            GlassStyle(cornerRadiusPx = dp(ctx, 26f), blurRadiusPx = 18f, body = 0x660A84FF, adaptiveTint = false)
        },
        R.id.glass_role_panel to Role { ctx ->
            GlassStyle(
                cornerRadiusPx = dp(ctx, 26f),
                blurRadiusPx = 18f,
                bevelWidthPx = 48f,
                refractionPx = 160f,
                tint = 0x1AFFFFFF,
                fallbackFill = 0x24FFFFFF,
            )
        },
    )

    /**
     * How many panes were installed and how many are being watched, for the log line.
     *
     * Kept as counters rather than a leak of the views: the interesting question is only whether the
     * walk matched anything and whether the sensor has anything to light, and both are numbers.
     */
    @Volatile
    var installedCount: Int = 0
        private set

    @Volatile
    var watchedCount: Int = 0
        private set

    /** Swaps every tagged glass surface in [root]'s subtree for the real material. */
    fun apply(root: View) {
        val context = root.context
        val map = roles(context)
        var installed = 0
        var untagged = 0
        walk(root) { view ->
            val role = view.getTag(R.id.glass_role) ?: view.tag
            if (role !is Int || !map.containsKey(role)) {
                if (view.background != null) untagged++
                return@walk
            }
            val material = map[role]!!.style(context)
            var parent: View? = view
            var sheet = false
            while (parent != null) {
                if (parent.id == R.id.sheet_panel) { sheet = true; break }
                parent = parent.parent as? View
            }
            val style = if (sheet) material.copy(dimAmount = .30f) else material
            // A settings segment changes role in place. Restyle its existing material rather
            // than replacing it or registering another backdrop/sensor/touch listener.
            val current = view.background
            val existing = when (current) {
                is GlassDrawable -> current
                is RippleDrawable -> (0 until current.numberOfLayers)
                    .map { current.getDrawable(it) }.filterIsInstance<GlassDrawable>().firstOrNull()
                else -> null
            }
            if (existing != null) {
                existing.style = style
                if(current is RippleDrawable)view.background=existing
                installInteraction(view)
                return@walk
            }
            val glass = GlassDrawable(view, style).apply { radiusPx = style.cornerRadiusPx }
            // GlassDrawable is stateful: View forwards pressed/focused state directly. A bounded
            // RippleDrawable clips all content, including an expanding catalog button, even with
            // transparent ripple ink. The shared InteractiveHighlight supplies visible feedback.
            view.background=glass
            installInteraction(view)
            watch(view)
            installed++
        }
        installedCount += installed
        if(installed>0)Log.i(
            TAG,
            "glass installed on $installed pane(s) in this tree ($installedCount this session), " +
                "$untagged painted view(s) left alone; sensor=${LightSourceController.status()}",
        )
    }

    private fun installInteraction(view:View) {
        if(!view.isClickable)return
        // Native spring scaling expands past the hit rectangle. Keep scroll/sheet clips,
        // while letting buttons draw through ordinary row/column padding.
        var parent=view.parent as? ViewGroup
        while(parent!=null && parent !is android.widget.ScrollView &&
            parent !is android.widget.HorizontalScrollView && parent !is androidx.core.widget.NestedScrollView &&
            parent !is androidx.recyclerview.widget.RecyclerView) {
            parent.clipChildren=false;parent.clipToPadding=false
            if (parent.clipToOutline) break
            parent=parent.parent as? ViewGroup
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

    internal fun material(view: View): GlassDrawable? = when (val bg = view.background) {
        is GlassDrawable -> bg
        is RippleDrawable -> (0 until bg.numberOfLayers).map { bg.getDrawable(it) }.filterIsInstance<GlassDrawable>().firstOrNull()
        else -> null
    }
    internal fun isGlass(view: View): Boolean = view is LiquidGlassView || view is GlassSwitch || view is GlassSlider || view is SeekBarView || material(view) != null

    private fun walk(view: View, visit: (View) -> Unit) {
        visit(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) walk(view.getChildAt(i), visit)
        }
    }

    private fun dp(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density

    private const val TAG = "GlassInstaller"
}
