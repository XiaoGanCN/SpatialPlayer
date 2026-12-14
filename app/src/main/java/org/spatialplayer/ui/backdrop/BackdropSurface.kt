package org.spatialplayer.ui.backdrop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.highlight.HighlightStyle
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedRectangle
import org.spatialplayer.ui.GlassStyle
import org.spatialplayer.ui.components.InteractiveHighlight

@Composable
internal fun BackdropSurface(
    backdrop: Backdrop,
    style: GlassStyle,
    pressed: Boolean,
    density: Float,
    touch: () -> Offset,
    interactive: Boolean,
) {
    val shape: Shape = remember(style.cornerRadiusPx, density) {
        if (style.cornerRadiusPx > 500 * density) Capsule() else RoundedRectangle((style.cornerRadiusPx / density).dp)
    }
    val light = LocalGlassAngle.current
    val scope = rememberCoroutineScope()
    val interaction = if (interactive) remember(scope) { InteractiveHighlight(scope) } else null
    if (interaction != null) {
        var everPressed by remember(interaction) { mutableStateOf(false) }
        if (pressed || everPressed) {
            LaunchedEffect(pressed) {
                if (pressed) {
                    everPressed = true
                    interaction.pressAt(touch())
                } else if (everPressed) {
                    interaction.release()
                }
            }
        }
        if (pressed) {
            LaunchedEffect(interaction) {
                snapshotFlow { touch() }.collect { interaction.moveTo(it) }
            }
        }
    }
    // DrawBackdropNode already applies clip = true + shape on its offscreen layer wrapping
    // inner modifiers (including interaction.modifier), so no redundant outer Modifier.clip is needed.
    Box(
        Modifier
            .fillMaxSize()
            .drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    vibrancy()
                    blur((style.blurRadiusPx / density).coerceIn(2f, 10f).dp.toPx())
                    lens(12.dp.toPx(), (if (interactive) 24 else 20).dp.toPx(), chromaticAberration = true)
                },
                highlight = { Highlight.Default.copy(style = HighlightStyle.Default(angle = light()), alpha = .8f) },
                shadow = null,
                onDrawSurface = {
                    drawRect(Color(style.tint))
                    if (style.body != 0) drawRect(Color(style.body))
                    if (style.dimAmount > 0f) drawRect(Color.Black.copy(alpha = style.dimAmount))
                },
            )
            .then(interaction?.modifier ?: Modifier),
    )
}
