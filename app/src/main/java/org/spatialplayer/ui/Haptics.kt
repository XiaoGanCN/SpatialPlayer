package org.spatialplayer.ui

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.CompoundButton
import android.widget.SeekBar
import org.spatialplayer.R
import java.util.WeakHashMap

/** One touch vocabulary for every control. System haptic preferences are respected. */
object Haptics {
    internal var feedbackCount = 0L
        private set
    internal var lastKind = -1
        private set
    private data class Stamp(val kind: Int, val at: Long)
    private val lastFeedback = WeakHashMap<View, Stamp>()

    @Volatile private var hapticsObserverInstalled = false
    @Volatile private var systemHapticsEnabled = true

    private fun isSystemHapticsEnabled(context: Context): Boolean {
        if (!hapticsObserverInstalled) {
            synchronized(this) {
                if (!hapticsObserverInstalled) {
                    val app = context.applicationContext
                    val cr = app.contentResolver
                    systemHapticsEnabled = runCatching {
                        Settings.System.getInt(cr, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0
                    }.getOrDefault(true)
                    runCatching {
                        cr.registerContentObserver(
                            Settings.System.getUriFor(Settings.System.HAPTIC_FEEDBACK_ENABLED),
                            false,
                            object : ContentObserver(Handler(Looper.getMainLooper())) {
                                override fun onChange(selfChange: Boolean) {
                                    systemHapticsEnabled = runCatching {
                                        Settings.System.getInt(cr, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0
                                    }.getOrDefault(true)
                                }
                            },
                        )
                    }
                    hapticsObserverInstalled = true
                }
            }
        }
        return systemHapticsEnabled
    }

    private fun feedback(view: View, kind: Int) {
        if (!view.isHapticFeedbackEnabled || !view.isAttachedToWindow) return
        val now = SystemClock.uptimeMillis()
        val previous = lastFeedback[view]
        if (previous?.kind == kind && now - previous.at < 35L) return
        if (!isSystemHapticsEnabled(view.context)) return
        lastFeedback[view] = Stamp(kind, now)
        lastKind = kind
        val played = view.performHapticFeedback(kind)
        if (played) feedbackCount++
    }
    fun touch(view: View) = feedback(view, HapticFeedbackConstants.KEYBOARD_PRESS)
    fun release(view: View) = feedback(view, HapticFeedbackConstants.KEYBOARD_RELEASE)
    fun lift(view: View) = feedback(view, HapticFeedbackConstants.KEYBOARD_RELEASE)
    fun tick(view: View) = feedback(view, HapticFeedbackConstants.SEGMENT_TICK)
    fun snap(view: View) = feedback(view, HapticFeedbackConstants.SEGMENT_TICK)
    fun reject(view: View) = feedback(view, HapticFeedbackConstants.REJECT)
    fun error(view: View) = reject(view)
    fun open(view: View) = release(view)
    fun close(view: View) = lift(view)
    fun bump(view: View) = release(view)

    /** Touch feedback and glass deformation share this listener; neither replaces the other. */
    fun attachTo(view: View) {
        if (view is SeekBar || view is SeekBarView || view is CompoundButton ||
            view.getTag(R.id.control_owns_touch) == true ||
            view.getTag(R.id.haptics_attached) == true
        ) return
        view.setTag(R.id.haptics_attached, true)
        view.setOnTouchListener { touched, event ->
            val material = GlassInstaller.material(touched)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    material?.onTouchDown(event.rawX, event.rawY, event.x, event.y)
                    touch(touched)
                }
                MotionEvent.ACTION_MOVE -> {
                    material?.onTouchMove(event.rawX, event.rawY, event.x, event.y)
                }
                MotionEvent.ACTION_UP -> {
                    material?.onTouchUp(canceled = false)
                    if (event.x in 0f..touched.width.toFloat() && event.y in 0f..touched.height.toFloat()) {
                        release(touched)
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    material?.onTouchUp(canceled = true)
                }
            }
            false
        }
    }
}
