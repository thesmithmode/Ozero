@file:Suppress("MatchingDeclarationName")

package ru.ozero.app.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroPalette

enum class PowerDiscState { Off, Connecting, Switching, Connected }

val PowerDiscState.hasAnimatedHalo: Boolean
    get() = this == PowerDiscState.Connecting || this == PowerDiscState.Switching

data class PowerDiscColors(
    val connecting: Color = OzeroPalette.StateConnecting,
    val connected: Color = OzeroPalette.StateConnected,
    val amber: Color = OzeroPalette.Amber,
    val violet: Color = OzeroPalette.Violet,
    val glassEdge: Color = OzeroPalette.GlassEdge,
)

@Composable
fun SharedPowerDisc(
    state: PowerDiscState,
    onClick: () -> Unit,
    contentDescription: String,
    diameter: Dp,
    modifier: Modifier = Modifier,
    inset: Dp = 22.dp,
    enabled: Boolean = true,
    animateIdle: Boolean = true,
    neutral: Boolean = false,
    colors: PowerDiscColors = PowerDiscColors(),
    buttonModifier: Modifier = Modifier.testTag(POWER_DISC_TEST_TAG),
    animateHalo: Boolean = true,
    logo: @Composable (Modifier) -> Unit,
) {
    val haloColor = powerDiscHaloColor(state, neutral, colors)
    val edgeColor = powerDiscEdgeColor(state, neutral, colors)
    val breathing = animateIdle && state == PowerDiscState.Off
    val pulsing = animateHalo && state.hasAnimatedHalo
    var breathScale = 1f
    var haloPulse = 1f
    if (animateIdle || pulsing) {
        val transition = rememberInfiniteTransition(label = "power-disc")
        val breath by transition.animateFloat(
            initialValue = 1f,
            targetValue = if (breathing) 1.06f else 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(3600, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "breath",
        )
        val halo by transition.animateFloat(
            initialValue = 1f,
            targetValue = if (pulsing) 1.04f else 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(2200, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "halo",
        )
        breathScale = if (breathing) breath else 1f
        haloPulse = halo
    }
    PowerDiscSurface(
        diameter = diameter,
        inset = inset,
        haloColor = haloColor,
        edgeColor = edgeColor,
        haloPulse = haloPulse,
        breathScale = breathScale,
        contentDescription = contentDescription,
        onClick = onClick,
        modifier = modifier,
        buttonModifier = buttonModifier,
        enabled = enabled,
        logo = logo,
    )
}

private fun powerDiscHaloColor(state: PowerDiscState, neutral: Boolean, colors: PowerDiscColors): Color =
    when {
        neutral -> colors.violet.copy(alpha = 0.35f)
        else -> when (state) {
            PowerDiscState.Off -> Color.Transparent
            PowerDiscState.Connecting -> colors.connecting.copy(alpha = 0.50f)
            PowerDiscState.Switching -> colors.amber.copy(alpha = 0.60f)
            PowerDiscState.Connected -> colors.connected.copy(alpha = 0.55f)
        }
    }

private fun powerDiscEdgeColor(state: PowerDiscState, neutral: Boolean, colors: PowerDiscColors): Color =
    when {
        neutral -> colors.violet.copy(alpha = 0.45f)
        else -> when (state) {
            PowerDiscState.Off -> colors.glassEdge
            PowerDiscState.Connecting -> colors.connecting.copy(alpha = 0.40f)
            PowerDiscState.Switching -> colors.amber.copy(alpha = 0.50f)
            PowerDiscState.Connected -> colors.connected.copy(alpha = 0.45f)
        }
    }

const val POWER_DISC_TEST_TAG: String = "power_disc"
