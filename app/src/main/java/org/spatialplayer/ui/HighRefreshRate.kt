package org.spatialplayer.ui

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.View
import android.view.Window

/** A UI vote, not a display-mode lock. The system retains thermal/power and HDR mode policy. */
object HighRefreshRate {

    private fun resolveDisplay(window: Window): Display? =
        window.decorView.display
            ?: window.context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)

    private fun resolveDisplay(context: Context): Display? =
        context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)

    /**
     * Returns the highest-resolution display mode (preferring up to 120 Hz) if the panel exposes
     * multiple physical resolutions (e.g. Xperia 1 V `1644×3840` vs `1096×2560`), or `null` on
     * single-resolution panels.
     */
    fun highestResolutionMode(context: Context): Display.Mode? =
        highestResolutionMode(resolveDisplay(context))

    fun highestResolutionMode(window: Window): Display.Mode? =
        highestResolutionMode(resolveDisplay(window))

    private fun highestResolutionMode(display: Display?): Display.Mode? {
        val modes = display?.supportedModes ?: return null
        val distinctAreas = modes.map { it.physicalWidth.toLong() * it.physicalHeight.toLong() }.distinct()
        if (distinctAreas.size <= 1) return null
        val maxArea = distinctAreas.max()
        return modes
            .filter { it.physicalWidth.toLong() * it.physicalHeight.toLong() == maxArea }
            .maxByOrNull { it.refreshRate.coerceAtMost(120f) }
    }

    /** Applies high refresh rate without overriding an explicit native 4K mode vote. */
    fun apply(window: Window) {
        if (window.attributes.preferredDisplayModeId != 0) return
        val display = resolveDisplay(window) ?: return
        val current = display.mode
        val rate = display.supportedModes.filter {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
        }.maxOfOrNull { it.refreshRate.coerceAtMost(120f) } ?: 60f
        if (window.attributes.preferredRefreshRate != rate) {
            window.attributes = window.attributes.apply { preferredRefreshRate = rate }
        }
        if (Build.VERSION.SDK_INT >= 35) {
            window.decorView.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
        }
    }

    /**
     * Votes for the panel's native highest-resolution mode (e.g. `1644×3840 @ 120 Hz` on Xperia 1 V)
     * when [preferNative4k] is true, or clears the mode vote back to the system default resolution.
     */
    fun applyDisplayMode(window: Window, preferNative4k: Boolean): Display.Mode? {
        val display = resolveDisplay(window) ?: return null
        if (preferNative4k) {
            val highMode = highestResolutionMode(display)
            if (highMode != null) {
                val attrs = window.attributes
                if (attrs.preferredDisplayModeId != highMode.modeId ||
                    attrs.preferredRefreshRate != highMode.refreshRate
                ) {
                    attrs.preferredDisplayModeId = highMode.modeId
                    attrs.preferredRefreshRate = highMode.refreshRate
                    window.attributes = attrs
                }
                if (Build.VERSION.SDK_INT >= 35) {
                    window.decorView.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
                }
                return highMode
            }
        }
        val attrs = window.attributes
        if (attrs.preferredDisplayModeId != 0) {
            attrs.preferredDisplayModeId = 0
            window.attributes = attrs
        }
        apply(window)
        return null
    }
}
