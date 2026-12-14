package org.spatialplayer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import org.spatialplayer.media.HeadTrackingController
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Large interactive 360° spatial soundstage compass for the Head Tracking sheet.
 *
 * Head-up mental model:
 * - Center silhouette = your head facing 12 o'clock (Front), tilting subtly with head pitch.
 * - Glowing cyan orb & acoustic cone = live soundstage center around your head (`-relativeYawDeg`).
 * - Drag anywhere around the ring to manually aim the soundstage in real time; double-tap center
 *   to recenter straight ahead.
 */
class HeadTrackingDialView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var onStageAngleDragged: ((stageYawDeg: Float, commitAnchor: Boolean) -> Unit)? = null
    var onRecenterRequested: (() -> Unit)? = null

    private val density = resources.displayMetrics.density

    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x3AFFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }
    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1EFFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55FFFFFF
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.3f * density
    }
    private val cardinalTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.8f * density
    }
    private val sweepArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF38BDF8.toInt()
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3f * density
    }
    private val conePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val orbGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val orbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val orbRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF38BDF8.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
    }
    private val headFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x26FFFFFF
        style = Paint.Style.FILL
    }
    private val headStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDDFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.7f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val cardinalLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt()
        textSize = 9.5f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
    }
    private val readoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEEFFFFFF.toInt()
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x80FFFFFF.toInt()
        textSize = 10.5f * density
        textAlign = Paint.Align.CENTER
        typeface = UiTypography.body(context)
    }

    private val arcBounds = RectF()
    private val headBounds = RectF()
    private val conePath = Path()
    private val nosePath = Path()

    private var mode = HeadTrackingController.Mode.SYSTEM
    private var targetStageYawDeg = 0f
    private var displayStageYawDeg = 0f
    private var targetPitchDeg = 0f
    private var displayPitchDeg = 0f
    private var dragging = false
    private var lastTickBucket = Int.MIN_VALUE
    private var lastCenterTapMs = 0L

    private var dialCx = 0f
    private var dialCy = 0f
    private var dialR = 0f

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Interactive head tracking soundstage dial"
    }

    fun updateState(state: HeadTrackingController.State) {
        mode = state.mode
        targetPitchDeg = state.relativePitchDeg
        if (!dragging) {
            targetStageYawDeg = wrapSigned180(-state.relativeYawDeg)
        }
        if (isShown && windowVisibility == VISIBLE) {
            invalidate()
        } else {
            displayStageYawDeg = targetStageYawDeg
            displayPitchDeg = targetPitchDeg
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val desiredH = (212f * density).toInt()
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = 92f * density
        val r = minOf(62f * density, (w * 0.5f) - 42f * density)
        if (r <= 12f) return
        dialCx = cx
        dialCy = cy
        dialR = r

        // Smooth shortest-arc glide when following live head pose; 1:1 immediate while dragging.
        if (dragging) {
            displayStageYawDeg = targetStageYawDeg
            displayPitchDeg = targetPitchDeg
        } else {
            var dYaw = (targetStageYawDeg - displayStageYawDeg) % 360f
            if (dYaw > 180f) dYaw -= 360f
            if (dYaw < -180f) dYaw += 360f
            val dPitch = targetPitchDeg - displayPitchDeg
            if (abs(dYaw) > 0.25f || abs(dPitch) > 0.25f) {
                displayStageYawDeg = wrapSigned180(displayStageYawDeg + dYaw * 0.35f)
                displayPitchDeg += dPitch * 0.35f
                if (isShown && windowVisibility == VISIBLE) postInvalidateOnAnimation()
            } else {
                displayStageYawDeg = targetStageYawDeg
                displayPitchDeg = targetPitchDeg
            }
        }

        val accent = when (mode) {
            HeadTrackingController.Mode.LOCKED -> 0xFF38BDF8.toInt()
            HeadTrackingController.Mode.FOLLOW -> 0xFF7DD3FC.toInt()
            HeadTrackingController.Mode.SYSTEM -> 0xE6FFFFFF.toInt()
        }
        sweepArcPaint.color = accent
        orbRingPaint.color = accent

        // Concentric spatial rings.
        canvas.drawCircle(cx, cy, r, outerRingPaint)
        canvas.drawCircle(cx, cy, r * 0.58f, innerRingPaint)

        // 12 dial ticks (cardinal ticks slightly longer).
        for (i in 0 until 12) {
            val deg = i * 30f - 90f
            val rad = Math.toRadians(deg.toDouble())
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()
            val isCardinal = i % 3 == 0
            val inner = r - (if (isCardinal) 6f else 3.5f) * density
            val outer = r + (if (isCardinal) 2f else 0.5f) * density
            canvas.drawLine(
                cx + inner * cosA,
                cy + inner * sinA,
                cx + outer * cosA,
                cy + outer * sinA,
                if (isCardinal) cardinalTickPaint else tickPaint,
            )
        }

        // Cardinal labels.
        val labelOffset = r + 14f * density
        canvas.drawText("FRONT", cx, cy - labelOffset + 3.5f * density, cardinalLabelPaint)
        canvas.drawText("BACK", cx, cy + labelOffset + 3.5f * density, cardinalLabelPaint)
        canvas.drawText("L", cx - labelOffset, cy + 3.5f * density, cardinalLabelPaint)
        canvas.drawText("R", cx + labelOffset, cy + 3.5f * density, cardinalLabelPaint)

        // Soundstage acoustic cone from center toward orb.
        val orbAngleRad = Math.toRadians((displayStageYawDeg - 90f).toDouble())
        val orbX = cx + r * cos(orbAngleRad).toFloat()
        val orbY = cy + r * sin(orbAngleRad).toFloat()

        conePath.reset()
        conePath.moveTo(cx, cy)
        val halfConeRad = Math.toRadians(22.0)
        val c1x = cx + r * cos(orbAngleRad - halfConeRad).toFloat()
        val c1y = cy + r * sin(orbAngleRad - halfConeRad).toFloat()
        val c2x = cx + r * cos(orbAngleRad + halfConeRad).toFloat()
        val c2y = cy + r * sin(orbAngleRad + halfConeRad).toFloat()
        conePath.lineTo(c1x, c1y)
        arcBounds.set(cx - r, cy - r, cx + r, cy + r)
        conePath.arcTo(arcBounds, displayStageYawDeg - 90f - 22f, 44f)
        conePath.close()
        val coneAlpha = if (dragging) 0x44 else 0x2A
        val coneColor = (coneAlpha shl 24) or (accent and 0x00FFFFFF)
        conePaint.shader = RadialGradient(
            orbX,
            orbY,
            r * 1.05f,
            intArrayOf(coneColor, 0x00000000),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawPath(conePath, conePaint)
        conePaint.shader = null

        // Sweep arc from Front (12 o'clock) to soundstage orb.
        if (abs(displayStageYawDeg) > 1f) {
            canvas.drawArc(arcBounds, -90f, displayStageYawDeg, false, sweepArcPaint)
        }

        // Center head silhouette (facing 12 o'clock, subtle vertical parallax with pitch).
        val pitchShiftY = (displayPitchDeg.coerceIn(-45f, 45f) / 45f) * (4.5f * density)
        val hcy = cy + pitchShiftY
        val headRx = 11f * density
        val headRy = 13f * density
        headBounds.set(cx - headRx, hcy - headRy, cx + headRx, hcy + headRy)
        canvas.drawOval(headBounds, headFillPaint)
        canvas.drawOval(headBounds, headStrokePaint)
        // Left/right headphone ear-cup ticks.
        val earH = 5.5f * density
        val earX = headRx + 2.8f * density
        canvas.drawLine(cx - earX, hcy - earH, cx - earX, hcy + earH, headStrokePaint)
        canvas.drawLine(cx + earX, hcy - earH, cx + earX, hcy + earH, headStrokePaint)
        // Nose chevron facing 12 o'clock.
        nosePath.reset()
        nosePath.moveTo(cx - 3.5f * density, hcy - headRy - 1f * density)
        nosePath.lineTo(cx, hcy - headRy - 5.5f * density)
        nosePath.lineTo(cx + 3.5f * density, hcy - headRy - 1f * density)
        canvas.drawPath(nosePath, headStrokePaint)

        // Draggable glowing Soundstage orb on the ring.
        val orbRadius = (if (dragging) 9.5f else 7.5f) * density
        val glowRadius = orbRadius * 2.4f
        val glowColor = ((if (dragging) 0x66 else 0x44) shl 24) or (accent and 0x00FFFFFF)
        orbGlowPaint.shader = RadialGradient(
            orbX,
            orbY,
            glowRadius,
            intArrayOf(glowColor, 0x00000000),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(orbX, orbY, glowRadius, orbGlowPaint)
        orbGlowPaint.shader = null
        canvas.drawCircle(orbX, orbY, orbRadius, orbFillPaint)
        canvas.drawCircle(orbX, orbY, orbRadius, orbRingPaint)

        // Live degree readout & interaction hint beneath the dial.
        val roundedStage = displayStageYawDeg.roundToInt()
        val directionLabel = when {
            abs(roundedStage) <= 4 -> "Front"
            abs(roundedStage) >= 176 -> "Behind"
            roundedStage > 0 -> "Right"
            else -> "Left"
        }
        val readout = String.format(
            Locale.US,
            "Stage %s %+d° · Pitch %+.0f°",
            directionLabel,
            roundedStage,
            displayPitchDeg,
        )
        canvas.drawText(readout, cx, h - 22f * density, readoutPaint)
        canvas.drawText(
            if (dragging) "Release to lock soundstage center" else "Drag ring to aim · Double-tap center to recenter",
            cx,
            h - 6f * density,
            hintPaint,
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val dx = event.x - dialCx
        val dy = event.y - dialCy
        val dist = hypot(dx, dy)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Only engage on touches within the dial region.
                if (dist > dialR + 36f * density) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                if (dist < 28f * density) {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastCenterTapMs <= 340L) {
                        lastCenterTapMs = 0L
                        dragging = false
                        targetStageYawDeg = 0f
                        Haptics.touch(this)
                        onRecenterRequested?.invoke()
                        invalidate()
                        return true
                    }
                    lastCenterTapMs = now
                    return true
                }
                dragging = true
                lastTickBucket = Int.MIN_VALUE
                Haptics.touch(this)
                updateDraggedAngle(dx, dy, commit = false)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!dragging && dist >= 22f * density) {
                    dragging = true
                    lastTickBucket = Int.MIN_VALUE
                }
                if (dragging) {
                    updateDraggedAngle(dx, dy, commit = false)
                    return true
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (dragging) {
                    dragging = false
                    updateDraggedAngle(dx, dy, commit = true)
                    Haptics.release(this)
                    invalidate()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateDraggedAngle(dx: Float, dy: Float, commit: Boolean) {
        if (hypot(dx, dy) < 6f * density) return
        // Clockwise angle from 12 o'clock (Front = 0°, Right = +90°, Left = -90°, Back = ±180°).
        var deg = Math.toDegrees(atan2(dx.toDouble(), (-dy).toDouble())).toFloat()
        // Subtle magnetic detent within +-3° of cardinal axes (0°, +-90°, +-180°).
        val cardinals = floatArrayOf(0f, 90f, -90f, 180f, -180f)
        for (c in cardinals) {
            if (abs(deg - c) <= 3.0f) {
                deg = if (c == -180f) 180f else c
                break
            }
        }
        targetStageYawDeg = wrapSigned180(deg)
        val bucket = (targetStageYawDeg / 15f).roundToInt()
        if (bucket != lastTickBucket) {
            val prev = lastTickBucket
            lastTickBucket = bucket
            if (prev != Int.MIN_VALUE) {
                if (bucket % 6 == 0) Haptics.snap(this) else Haptics.tick(this)
            }
        }
        onStageAngleDragged?.invoke(targetStageYawDeg, commit)
        invalidate()
    }

    private fun wrapSigned180(deg: Float): Float {
        var wrapped = (deg + 180f) % 360f
        if (wrapped < 0f) wrapped += 360f
        return wrapped - 180f
    }
}
