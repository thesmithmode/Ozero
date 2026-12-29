@file:Suppress("MatchingDeclarationName")

package ru.ozero.app.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import ru.ozero.app.ui.theme.OzeroPalette

class LakeColors(
    val LakeOffA: Color = OzeroPalette.LakeOffA,
    val LakeOffB: Color = OzeroPalette.LakeOffB,
    val LakeConnectingA: Color = OzeroPalette.LakeConnectingA,
    val LakeConnectingB: Color = OzeroPalette.LakeConnectingB,
    val LakeConnectedA: Color = OzeroPalette.LakeConnectedA,
    val LakeConnectedB: Color = OzeroPalette.LakeConnectedB,
    val Bg2: Color = OzeroPalette.Bg2,
    val Bg0: Color = OzeroPalette.Bg0,
)

enum class OzeroBackgroundState { Off, Connecting, Connected }

@Composable
fun LayeredContent(
    modifier: Modifier = Modifier,
    base: @Composable () -> Unit,
    overlay: @Composable () -> Unit,
) {
    Box(modifier) {
        base()
        overlay()
    }
}

@Composable
fun OzeroBackground(
    state: OzeroBackgroundState,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
    colors: LakeColors = LakeColors(),
    content: @Composable () -> Unit,
) {
    val (auraA, auraB) = when (state) {
        OzeroBackgroundState.Off -> colors.LakeOffA to colors.LakeOffB
        OzeroBackgroundState.Connecting -> colors.LakeConnectingA to colors.LakeConnectingB
        OzeroBackgroundState.Connected -> colors.LakeConnectedA to colors.LakeConnectedB
    }
    val baseBrush = Brush.radialGradient(
        colors = listOf(colors.Bg2, colors.Bg0),
        radius = 1500f,
    )
    val animation = if (animate) rememberLakeDrift() else null
    LayeredContent(
        modifier = modifier.fillMaxSize().background(baseBrush),
        base = {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val drift = animation?.value ?: 0f
                val w = size.width
                val h = size.height
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(auraA.copy(alpha = 0.85f), Color.Transparent),
                        center = Offset(w * (0.25f + drift * 0.06f), h * (0.30f + drift * 0.04f)),
                        radius = w * 0.6f,
                    ),
                    radius = w * 0.6f,
                    center = Offset(w * (0.25f + drift * 0.06f), h * (0.30f + drift * 0.04f)),
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(auraB.copy(alpha = 0.7f), Color.Transparent),
                        center = Offset(w * (0.78f - drift * 0.05f), h * (0.78f - drift * 0.04f)),
                        radius = w * 0.55f,
                    ),
                    radius = w * 0.55f,
                    center = Offset(w * (0.78f - drift * 0.05f), h * (0.78f - drift * 0.04f)),
                )
            }
        },
        overlay = content,
    )
}

@Composable
private fun rememberLakeDrift(): State<Float> {
    val transition = rememberInfiniteTransition(label = "lake-drift")
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 22_000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "drift",
    )
}
