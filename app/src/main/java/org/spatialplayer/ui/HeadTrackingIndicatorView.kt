package org.spatialplayer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import org.spatialplayer.media.HeadTrackingController
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Calm Apple-inspired circular glass header indicator for spatial head tracking.
 *
 * Shows a subtle spatial compass ring, an anchor tick at 12 o'clock representing the soundstage
 * center, a live orbiting dot & sweep arc tracking head yaw in real time, and a minimal center
 * glyph that shifts slightly with head pitch and reflects Locked / Follow / System mode.
 */
class HeadTrackingIndicatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val activeArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF5AC8FA.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.1f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val anchorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val headDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val centerGlyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEEFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val centerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEEFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val arcBounds = RectF()

    private var mode: HeadTrackingController.Mode = HeadTrackingController.Mode.SYSTEM
    private var targetYawDeg: Float = 0f
    private var targetPitchDeg: Float = 0f
    private var displayYawDeg: Float = 0f
    private var displayPitchDeg: Float = 0f
    private var rootActive: Boolean = false
    private var sensorConnected: Boolean = false
    private var spatialReady: Boolean = false

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Head tracking center"
    }

    fun update(state: HeadTrackingController.State) {
        val poseChanged = abs(state.relativeYawDeg - targetYawDeg) >= 0.4f ||
            abs(state.relativePitchDeg - targetPitchDeg) >= 0.6f
        val statusChanged = state.mode != mode ||
            state.rootActive != rootActive ||
            state.sensorAvailable != sensorConnected ||
            state.spatialHeadTrackerAvailable != spatialReady
        if (!poseChanged && !statusChanged) return
        mode = state.mode
        targetYawDeg = state.relativeYawDeg
        targetPitchDeg = state.relativePitchDeg
        rootActive = state.rootActive
        sensorConnected = state.sensorAvailable
        spatialReady = state.spatialHeadTrackerAvailable
        contentDescription = when (mode) {
            HeadTrackingController.Mode.LOCKED -> "Head tracking locked"
            HeadTrackingController.Mode.FOLLOW -> "Head tracking follow"
            HeadTrackingController.Mode.SYSTEM -> "Head tracking system"
        }
        if (isShown && windowVisibility == VISIBLE) {
            invalidate()
        } else {
            // Keep display angles synced silently while controls are hidden so revealing the HUD
            // lands instantaneously without waking ViewRootImpl at 30 Hz in the background.
            displayYawDeg = wrapSigned180(targetYawDeg)
            displayPitchDeg = targetPitchDeg
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = (minOf(width, height) * 0.5f) - 10.5f * density
        if (r <= 2f) return

        // Smooth shortest-arc frame-to-frame interpolation so 25 Hz pose updates glide at 120 Hz
        // and cross +-180 deg (6 o'clock) cleanly without whipping backwards.
        var dyaw = (targetYawDeg - displayYawDeg) % 360f
        if (dyaw > 180f) dyaw -= 360f
        if (dyaw < -180f) dyaw += 360f
        val dpitch = targetPitchDeg - displayPitchDeg
        if (abs(dyaw) > 0.25f || abs(dpitch) > 0.25f) {
            displayYawDeg = wrapSigned180(displayYawDeg + dyaw * 0.35f)
            displayPitchDeg += dpitch * 0.35f
            if (isShown && windowVisibility == VISIBLE) postInvalidateOnAnimation()
        } else {
            displayYawDeg = wrapSigned180(targetYawDeg)
            displayPitchDeg = targetPitchDeg
        }

        val live = sensorConnected || spatialReady || mode != HeadTrackingController.Mode.SYSTEM
        val activeScale = if (live) 1f else 0.62f
        ringPaint.alpha = (0x5A * activeScale).toInt()
        anchorTickPaint.alpha = (0xD0 * activeScale).toInt()
        centerGlyphPaint.alpha = (0xEE * activeScale).toInt()
        centerFillPaint.alpha = (0xEE * activeScale).toInt()

        // Outer spatial compass ring.
        arcBounds.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawCircle(cx, cy, r, ringPaint)

        // Anchor tick at 12 o'clock (soundstage center).
        val tickInner = r - 2.2f * density
        val tickOuter = r + 2.2f * density
        canvas.drawLine(cx, cy - tickOuter, cx, cy - tickInner, anchorTickPaint)

        // Colored sweep from anchor (12 o'clock) to live head yaw across the full +-180 deg circle.
        val sweepYaw = displayYawDeg
        if (abs(sweepYaw) > 1.2f) {
            activeArcPaint.color = when (mode) {
                HeadTrackingController.Mode.LOCKED -> 0xFF38BDF8.toInt()
                HeadTrackingController.Mode.FOLLOW -> 0xFF7DD3FC.toInt()
                HeadTrackingController.Mode.SYSTEM -> 0xCCFFFFFF.toInt()
            }
            canvas.drawArc(arcBounds, -90f, sweepYaw, false, activeArcPaint)
        }

        // Live head-direction dot orbiting smoothly around the entire 360 deg ring (including 6 o'clock).
        val rad = Math.toRadians((sweepYaw - 90f).toDouble())
        val dotX = cx + r * cos(rad).toFloat()
        val dotY = cy + r * sin(rad).toFloat()
        headDotPaint.color = if (mode == HeadTrackingController.Mode.SYSTEM && !sensorConnected) {
            0xD8FFFFFF.toInt()
        } else {
            Color.WHITE
        }
        headDotPaint.alpha = (headDotPaint.alpha * activeScale).toInt()
        canvas.drawCircle(dotX, dotY, 2.7f * density, headDotPaint)

        // Subtle vertical parallax with head pitch on the center glyph.
        val pitchShiftY = (displayPitchDeg.coerceIn(-45f, 45f) / 45f) * (2.2f * density)
        val gcy = cy + pitchShiftY

        when (mode) {
            HeadTrackingController.Mode.LOCKED -> {
                val s = 3.1f * density
                canvas.drawCircle(cx, gcy, s * 0.65f, centerFillPaint)
                canvas.drawCircle(cx, gcy, s * 1.35f, centerGlyphPaint)
            }
            HeadTrackingController.Mode.FOLLOW -> {
                val fr = 4.1f * density
                arcBounds.set(cx - fr, gcy - fr, cx + fr, gcy + fr)
                canvas.drawArc(arcBounds, -140f, 100f, false, centerGlyphPaint)
                canvas.drawCircle(cx, gcy + 1.4f * density, 1.8f * density, centerFillPaint)
            }
            HeadTrackingController.Mode.SYSTEM -> {
                canvas.drawCircle(cx, gcy, 2.2f * density, centerFillPaint)
            }
        }
    }

    private fun wrapSigned180(deg: Float): Float {
        var wrapped = (deg + 180f) % 360f
        if (wrapped < 0f) wrapped += 360f
        return wrapped - 180f
    }
}
