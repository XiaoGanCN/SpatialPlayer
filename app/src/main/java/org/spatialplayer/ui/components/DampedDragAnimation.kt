// From Kyant0/AndroidLiquidGlass 1.0.6 (Apache-2.0). See assets/licenses/Backdrop-NOTICE.txt.
package org.spatialplayer.ui.components

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.MutatorMutex
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs

class DampedDragAnimation(
    private val animationScope: CoroutineScope,
    val initialValue: Float,
    val valueRange: ClosedRange<Float>,
    val visibilityThreshold: Float,
    val initialScale: Float,
    val pressedScale: Float,
    val pressDelayMs: Long = 0L,
    val onDragCancelled: () -> Unit = {},
    val onDragStarted: DampedDragAnimation.(position: Offset) -> Unit,
    val onDragStopped: DampedDragAnimation.() -> Unit,
    val onDrag: DampedDragAnimation.(size: IntSize, dragAmount: Offset) -> Unit,
) {

    private val valueAnimationSpec =
        spring(1f, 1000f, visibilityThreshold)
    private val velocityAnimationSpec =
        spring(0.5f, 300f, visibilityThreshold * 10f)
    private val pressProgressAnimationSpec =
        spring(1f, 1000f, 0.001f)
    private val scaleXAnimationSpec =
        spring(0.6f, 250f, 0.001f)
    private val scaleYAnimationSpec =
        spring(0.7f, 250f, 0.001f)

    private val valueAnimation =
        Animatable(initialValue, visibilityThreshold)
    private val velocityAnimation =
        Animatable(0f, 5f)
    private val pressProgressAnimation =
        Animatable(0f, 0.001f)
    private val scaleXAnimation =
        Animatable(initialScale, 0.001f)
    private val scaleYAnimation =
        Animatable(initialScale, 0.001f)

    private val mutatorMutex = MutatorMutex()

    private val velocityTracker = VelocityTracker()
    private var pressDelayJob: Job? = null
    private var isPressedState = false
    private var releaseJob: Job? = null
    private var velocityJob: Job? = null

    val value: Float get() = valueAnimation.value
    val progress: Float
        get() {
            val span = valueRange.endInclusive - valueRange.start
            return if (span > 0f) (value - valueRange.start) / span else 0f
        }
    val targetValue: Float get() = valueAnimation.targetValue
    val pressProgress: Float get() = pressProgressAnimation.value
    val scaleX: Float get() = scaleXAnimation.value
    val scaleY: Float get() = scaleYAnimation.value
    val velocity: Float get() = velocityAnimation.value

    val modifier: Modifier = Modifier.pointerInput(Unit) {
        inspectDragGestures(
            onDragStart = { down ->
                onDragStarted(down.position)
                if (pressDelayMs > 0L) {
                    pressDelayJob?.cancel()
                    isPressedState = false
                    pressDelayJob = animationScope.launch {
                        delay(pressDelayMs)
                        press()
                    }
                } else {
                    press()
                }
            },
            onDragEnd = {
                pressDelayJob?.cancel()
                pressDelayJob = null
                onDragStopped()
                release()
            },
            onDragCancel = {
                pressDelayJob?.cancel()
                pressDelayJob = null
                onDragCancelled()
                release()
            }
        ) { change, dragAmount ->
            if (pressDelayMs > 0L && !isPressedState && (abs(dragAmount.x) > 1.5f || abs(dragAmount.y) > 1.5f)) {
                pressDelayJob?.cancel()
                pressDelayJob = null
                press()
            }
            onDrag(size, dragAmount)
        }
    }

    fun press() {
        pressDelayJob?.cancel()
        pressDelayJob = null
        isPressedState = true
        releaseJob?.cancel()
        releaseJob = null
        velocityTracker.resetTracking()
        animationScope.launch {
            launch { pressProgressAnimation.animateTo(1f, pressProgressAnimationSpec) }
            launch { scaleXAnimation.animateTo(pressedScale, scaleXAnimationSpec) }
            launch { scaleYAnimation.animateTo(pressedScale, scaleYAnimationSpec) }
        }
    }

    fun release() {
        pressDelayJob?.cancel()
        pressDelayJob = null
        val wasPressed = isPressedState
        isPressedState = false
        releaseJob?.cancel()
        if (!wasPressed && pressProgressAnimation.value < 0.002f) {
            releaseJob = null
            return
        }
        releaseJob = animationScope.launch {
            awaitFrame()
            if (value != targetValue) {
                val threshold = (valueRange.endInclusive - valueRange.start) * 0.025f
                if (threshold > 0f) {
                    snapshotFlow { valueAnimation.value }
                        .filter { abs(it - valueAnimation.targetValue) < threshold }
                        .first()
                }
            }
            launch { pressProgressAnimation.animateTo(0f, pressProgressAnimationSpec) }
            launch { scaleXAnimation.animateTo(initialScale, scaleXAnimationSpec) }
            launch { scaleYAnimation.animateTo(initialScale, scaleYAnimationSpec) }
            if (velocity != 0f) {
                velocityJob?.cancel()
                velocityJob = launch { velocityAnimation.animateTo(0f, velocityAnimationSpec) }
            }
        }
    }

    fun updateValue(value: Float) {
        val targetValue = value.coerceIn(valueRange)
        animationScope.launch {
            valueAnimation.animateTo(targetValue, valueAnimationSpec) { updateVelocity() }
        }
    }

    fun animateToValue(value: Float) {
        animationScope.launch {
            mutatorMutex.mutate {
                val targetValue = value.coerceIn(valueRange)
                if (pressDelayMs > 0L) {
                    // Programmatic/row-tap toggles glide cleanly without forcing the hold-only
                    // magnifying-glass expansion animation.
                    valueAnimation.animateTo(targetValue, valueAnimationSpec) { updateVelocity() }
                    if (velocity != 0f) {
                        velocityJob?.cancel()
                        velocityJob = launch { velocityAnimation.animateTo(0f, velocityAnimationSpec) }
                    }
                } else {
                    press()
                    launch { valueAnimation.animateTo(targetValue, valueAnimationSpec) }
                    if (velocity != 0f) {
                        velocityJob?.cancel()
                        velocityJob = launch { velocityAnimation.animateTo(0f, velocityAnimationSpec) }
                    }
                    release()
                }
            }
        }
    }

    private fun updateVelocity() {
        val span = valueRange.endInclusive - valueRange.start
        if (span <= 0f) return
        velocityTracker.addPosition(
            SystemClock.uptimeMillis(),
            Offset(value, 0f)
        )
        val targetVelocity = velocityTracker.calculateVelocity().x / span
        velocityJob?.cancel()
        velocityJob = animationScope.launch { velocityAnimation.animateTo(targetVelocity, velocityAnimationSpec) }
    }
}
