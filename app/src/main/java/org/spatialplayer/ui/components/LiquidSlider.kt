// From Kyant0/AndroidLiquidGlass 1.0.6 (Apache-2.0). See assets/licenses/Backdrop-NOTICE.txt.
package org.spatialplayer.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastRoundToInt
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.Capsule
import kotlinx.coroutines.flow.collectLatest

@Composable
fun LiquidSlider(
    value: () -> Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    visibilityThreshold: Float,
    backdrop: Backdrop,
    modifier: Modifier = Modifier
) {
    val feedbackView = androidx.compose.ui.platform.LocalView.current
    fun update(newValue: Float) {
        val span = valueRange.endInclusive - valueRange.start
        if (span > 0f) {
            val previousStep = ((value() - valueRange.start) / span * 100).fastRoundToInt()
            val nextStep = ((newValue - valueRange.start) / span * 100).fastRoundToInt()
            if (nextStep != previousStep) org.spatialplayer.ui.Haptics.tick(feedbackView)
        }
        onValueChange(newValue)
    }
    val light = org.spatialplayer.ui.backdrop.LocalGlassAngle.current
    val isLightTheme = !isSystemInDarkTheme()
    val accentColor =
        if (isLightTheme) Color(0xFF0088FF)
        else Color(0xFF0091FF)
    val trackColor =
        if (isLightTheme) Color(0xFF787878).copy(0.2f)
        else Color(0xFF787880).copy(0.36f)

    val trackBackdrop = rememberLayerBackdrop()

    BoxWithConstraints(
        modifier.fillMaxWidth().semantics {
            progressBarRangeInfo = ProgressBarRangeInfo(value(),valueRange)
            setProgress { requested -> update(requested.coerceIn(valueRange)); true }
        },
        contentAlignment = Alignment.CenterStart
    ) {
        val trackWidth = constraints.maxWidth
        val thumbHitRadius=with(androidx.compose.ui.platform.LocalDensity.current) {30.dp.toPx()}
        val liveWidth by rememberUpdatedState(trackWidth)
        val liveRange by rememberUpdatedState(valueRange)
        val liveValue by rememberUpdatedState(value)
        val liveHitRadius by rememberUpdatedState(thumbHitRadius)
        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val liveIsLtr by rememberUpdatedState(isLtr)
        val change by rememberUpdatedState<(Float)->Unit> { update(it) }
        var dragValue by remember { mutableFloatStateOf(value()) }

        val animationScope = rememberCoroutineScope()
        var didDrag by remember { mutableStateOf(false) }
        val dampedDragAnimation = remember(animationScope,valueRange,visibilityThreshold) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = liveValue(),
                valueRange = valueRange,
                visibilityThreshold = visibilityThreshold,
                initialScale = 1f,
                pressedScale = 1.5f,
                onDragStarted = { position ->
                    dragValue=liveValue();didDrag=false
                    val fraction=(position.x/liveWidth.coerceAtLeast(1)).coerceIn(0f,1f)
                    val range=liveRange
                    val span=(range.endInclusive-range.start).takeIf { it > 0f } ?: 1f
                    val thumbX=(dragValue-range.start)/span*liveWidth
                    // Holding the thumb preserves its value; touching elsewhere grabs the track now.
                    if(kotlin.math.abs(position.x-(if(liveIsLtr)thumbX else liveWidth-thumbX))>liveHitRadius) {
                        dragValue=range.start+span*(if(liveIsLtr)fraction else 1-fraction)
                        change(dragValue)
                    }
                },
                onDragStopped = {
                    if (didDrag) {
                        change(dragValue)
                    }
                },
                onDrag = { _, dragAmount ->
                    if (!didDrag) {
                        didDrag = dragAmount.x != 0f
                    }
                    val range=liveRange
                    val delta=(range.endInclusive-range.start)*(dragAmount.x/liveWidth.coerceAtLeast(1))
                    dragValue=(if(liveIsLtr)dragValue+delta else dragValue-delta).coerceIn(range)
                    change(dragValue)
                }
            )
        }
        LaunchedEffect(dampedDragAnimation) {
            snapshotFlow { liveValue() }
                .collectLatest { value ->
                    if (dampedDragAnimation.targetValue != value) {
                        dampedDragAnimation.updateValue(value)
                    }
                }
        }

        Box(Modifier.fillMaxWidth().height(48.dp).then(playgroundHaptics()).then(dampedDragAnimation.modifier), contentAlignment=Alignment.CenterStart) {
        Box(Modifier.layerBackdrop(trackBackdrop)) {
            Box(
                Modifier
                    .clip(Capsule())
                    .background(trackColor)
                    .height(6f.dp)
                    .fillMaxWidth()
            )

            Box(
                Modifier
                    .clip(Capsule())
                    .height(6f.dp)
                    .fillMaxWidth()
                    .drawBehind {
                        val fillWidth = (size.width * dampedDragAnimation.progress).fastCoerceIn(0f, size.width)
                        if (fillWidth > 0f) {
                            val left = if (isLtr) 0f else size.width - fillWidth
                            drawRoundRect(
                                color = accentColor,
                                topLeft = Offset(left, 0f),
                                size = Size(fillWidth, size.height),
                                cornerRadius = CornerRadius(size.height / 2f, size.height / 2f),
                            )
                        }
                    }
            )
        }

        Box(
            Modifier
                .graphicsLayer {
                    translationX =
                        (-size.width / 2f + trackWidth * dampedDragAnimation.progress)
                            .fastCoerceIn(-size.width / 4f, trackWidth - size.width * 3f / 4f) * if (isLtr) 1f else -1f
                }
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(
                        backdrop,
                        rememberBackdrop(trackBackdrop) { drawBackdrop ->
                            val progress = dampedDragAnimation.pressProgress
                            val scaleX = lerp(2f / 3f, 1f, progress)
                            val scaleY = lerp(0f, 1f, progress)
                            scale(scaleX, scaleY) {
                                drawBackdrop()
                            }
                        }
                    ),
                    shape = { Capsule() },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        blur(8f.dp.toPx() * (1f - progress))
                        lens(
                            10f.dp.toPx() * progress,
                            14f.dp.toPx() * progress,
                            chromaticAberration = true
                        )
                    },
                    highlight = {
                        val progress = dampedDragAnimation.pressProgress
                        Highlight.Default.copy(
                            style = com.kyant.backdrop.highlight.HighlightStyle.Default(angle=light()),
                            width = Highlight.Ambient.width / 1.5f,
                            blurRadius = Highlight.Ambient.blurRadius / 1.5f,
                            alpha = progress
                        )
                    },
                    shadow = {
                        Shadow(
                            radius = 4f.dp,
                            color = Color.Black.copy(alpha = 0.05f)
                        )
                    },
                    innerShadow = {
                        val progress = dampedDragAnimation.pressProgress
                        InnerShadow(
                            radius = 4f.dp * progress,
                            alpha = progress
                        )
                    },
                    layerBlock = {
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                        val velocity = dampedDragAnimation.velocity / 10f
                        scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                        scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
                    },
                    onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        drawRect(Color.White.copy(alpha = 1f - progress))
                    }
                )
                .size(40f.dp, 24f.dp)
        )
        }
    }
}
