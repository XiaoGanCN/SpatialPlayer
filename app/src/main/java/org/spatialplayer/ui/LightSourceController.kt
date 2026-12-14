package org.spatialplayer.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * The specular highlight follows the device, because the light is fixed in the world.
 *
 * Uses `SENSOR_DELAY_UI` (~16–30 Hz) with a visible-change deadband (~0.85°) so genuine tilts glide
 * across every glass rim smoothly while stationary hand micro-tremor never triggers redundant
 * Compose re-recordings, and automatically unregisters the sensor whenever the app leaves the
 * foreground so background playback/idle costs zero battery.
 */
object LightSourceController : SensorEventListener {

    const val DEFAULT_X = 0.866f
    const val DEFAULT_Y = 0.5f
    const val DEFAULT_ANGLE_DEG = 30f

    /** Low-pass coefficient tuned for `SENSOR_DELAY_UI` (~20 Hz). */
    private const val SMOOTHING = 0.22f

    /** Direction change below ~0.85° is invisible on a rim light; skip redraw churn for tremor. */
    private const val NOTIFY_EPSILON = 0.015f

    /** Below this planar gravity the device is close enough to flat that the direction is noise. */
    private const val FLAT_THRESHOLD = 0.5f

    @Volatile private var lightX = DEFAULT_X
    @Volatile private var lightY = DEFAULT_Y
    @Volatile private var lightAngleDeg = DEFAULT_ANGLE_DEG

    private val listeners = java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())
    private val detachListeners = java.util.WeakHashMap<View, View.OnAttachStateChangeListener>()
    private val notifyScratch = ArrayList<View>(32)
    private var appContext: Context? = null
    private var sensorManager: SensorManager? = null
    private var sensor: Sensor? = null
    @Volatile private var foreground = true
    @Volatile private var registered = false
    private var lastNotifiedX = DEFAULT_X
    private var lastNotifiedY = DEFAULT_Y
    private var lastLoggedAt = 0L
    internal var planarGravity = 0f
        private set

    /** The current direction, or `null` when this device cannot track the light. */
    fun lightDirection(): Pair<Float, Float>? {
        if (!registered) return null
        return lightX to lightY
    }

    /** The direction [view] should be lit from, falling back to [defaultX]/[defaultY]. */
    fun lightFor(view: View, defaultX: Float, defaultY: Float): Pair<Float, Float> {
        register(view)
        if (!registered) return defaultX to defaultY
        return lightX to lightY
    }

    /** Allocation-free angle in degrees for Compose highlight shaders. */
    fun lightAngleFor(view: View, defaultAngleDeg: Float = DEFAULT_ANGLE_DEG): Float {
        register(view)
        return if (registered) lightAngleDeg else defaultAngleDeg
    }

    /** Suspends the gravity sensor whenever all app activities stop, resuming cleanly on return. */
    fun setForeground(isForeground: Boolean) {
        if (foreground == isForeground) return
        foreground = isForeground
        synchronized(listeners) {
            if (!isForeground) {
                if (registered) {
                    sensorManager?.unregisterListener(this)
                    registered = false
                }
            } else if (listeners.isNotEmpty() && !registered) {
                val ctx = appContext ?: return
                if (!useless(ctx)) {
                    startSensorLocked(ctx)
                }
            }
        }
    }

    /** Registers [view] as needing a redraw when the light moves. Idempotent. */
    fun register(view: View) {
        if (!view.isAttachedToWindow) return
        if (synchronized(listeners) { listeners.contains(view) }) return
        if (useless(view.context)) return
        synchronized(listeners) {
            if (listeners.contains(view)) return
            appContext = view.context.applicationContext
            if (foreground && !registered) {
                if (!startSensorLocked(view.context.applicationContext)) return
            }
            listeners.add(view)
            val detachListener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    unregister(v)
                }
            }
            detachListeners[view] = detachListener
            view.addOnAttachStateChangeListener(detachListener)
        }
    }

    private fun startSensorLocked(ctx: Context): Boolean {
        val manager = sensorManager ?: (ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
        if (manager == null) {
            Log.w(TAG, "no SensorManager; the light will stay fixed")
            return false
        }
        val found = sensor ?: manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (found == null) {
            Log.w(TAG, "no gravity or accelerometer; the light will stay fixed")
            return false
        }
        manager.registerListener(this, found, SensorManager.SENSOR_DELAY_UI)
        sensorManager = manager
        sensor = found
        registered = true
        Log.i(TAG, "sensor light registered on ${found.name}")
        return true
    }

    /** One line for a log: whether the light is live, and how many panes are listening. */
    fun status(): String = synchronized(listeners) {
        if (!registered) {
            "off (${listeners.size} pane(s) waiting)"
        } else {
            "live on ${sensor?.name} for ${listeners.size} pane(s)"
        }
    }

    /** Drops [view]; the sensor is released with the last one, so an idle screen costs nothing. */
    fun unregister(view: View) {
        val removedListener: View.OnAttachStateChangeListener?
        synchronized(listeners) {
            listeners.remove(view)
            removedListener = detachListeners.remove(view)
            if (listeners.isEmpty() && registered) {
                sensorManager?.unregisterListener(this)
                sensorManager = null
                sensor = null
                registered = false
                lightX = DEFAULT_X
                lightY = DEFAULT_Y
                lightAngleDeg = DEFAULT_ANGLE_DEG
                lastNotifiedX = DEFAULT_X
                lastNotifiedY = DEFAULT_Y
            }
        }
        removedListener?.let { view.removeOnAttachStateChangeListener(it) }
    }

    /** True when tracking the light would cost more than it is worth. */
    private fun useless(context: Context): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (power?.isPowerSaveMode == true) return true
        return animationsDisabled(context)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!foreground || event.values.size < 2) return
        val gx = event.values[0]
        val gy = event.values[1]

        var rotation = Surface.ROTATION_0
        synchronized(listeners) {
            for (v in listeners) {
                if (v.isAttachedToWindow) {
                    val d = v.display
                    if (d != null) {
                        rotation = d.rotation
                        break
                    }
                }
            }
        }
        val ux: Float
        val uy: Float
        when (rotation) {
            Surface.ROTATION_90 -> {
                ux = -gy
                uy = gx
            }
            Surface.ROTATION_180 -> {
                ux = -gx
                uy = -gy
            }
            Surface.ROTATION_270 -> {
                ux = gy
                uy = -gx
            }
            else -> {
                ux = gx
                uy = gy
            }
        }

        val planar = sqrt(ux * ux + uy * uy)
        planarGravity = planar
        val tilt = (planar / SensorManager.GRAVITY_EARTH).coerceIn(0f, 1f)

        var tx = DEFAULT_X
        var ty = DEFAULT_Y
        if (planar > FLAT_THRESHOLD) {
            val inv = 1f / planar
            val sx = -ux * inv
            val sy = uy * inv
            tx = sx * tilt + DEFAULT_X * (1f - tilt)
            ty = sy * tilt + DEFAULT_Y * (1f - tilt)
        }
        val len = sqrt(tx * tx + ty * ty)
        if (len > 1e-4f) {
            tx /= len
            ty /= len
        }

        var nx = lightX + (tx - lightX) * SMOOTHING
        var ny = lightY + (ty - lightY) * SMOOTHING
        val normalised = sqrt(nx * nx + ny * ny)
        if (normalised > 1e-4f) {
            nx /= normalised
            ny /= normalised
        }
        lightX = nx
        lightY = ny
        lightAngleDeg = atan2(ny, nx) * (180f / Math.PI.toFloat())

        if (abs(nx - lastNotifiedX) <= NOTIFY_EPSILON && abs(ny - lastNotifiedY) <= NOTIFY_EPSILON) {
            return
        }
        lastNotifiedX = nx
        lastNotifiedY = ny
        val now = SystemClock.uptimeMillis()
        if (now - lastLoggedAt > 2_000L) {
            lastLoggedAt = now
            Log.i(TAG, "light dir ${"%.3f".format(nx)}, ${"%.3f".format(ny)} tilt=${"%.2f".format(tilt)}")
        }
        notifyScratch.clear()
        synchronized(listeners) {
            notifyScratch.addAll(listeners)
        }
        for (i in 0 until notifyScratch.size) {
            val view = notifyScratch[i]
            if (!view.isAttachedToWindow) {
                unregister(view)
                continue
            }
            if (view.windowVisibility == View.VISIBLE && view.isShown) {
                if (!org.spatialplayer.ui.backdrop.NativeBackdropRenderer.invalidateLight(view)) {
                    view.postInvalidateOnAnimation()
                }
            }
        }
        notifyScratch.clear()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private const val TAG = "LightSource"

    fun animationsDisabled(context: Context): Boolean = runCatching {
        android.provider.Settings.Global.getFloat(
            context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)
}
