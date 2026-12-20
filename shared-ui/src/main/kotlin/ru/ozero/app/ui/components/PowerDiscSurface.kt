@file:Suppress("MatchingDeclarationName")

package ru.ozero.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun PowerDiscSurface(
    diameter: Dp,
    inset: Dp,
    haloColor: Color,
    edgeColor: Color,
    haloPulse: Float,
    breathScale: Float,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonModifier: Modifier = Modifier,
    enabled: Boolean = true,
    logo: @Composable (Modifier) -> Unit,
) {
    Box(
        modifier = modifier
            .size(diameter),
        contentAlignment = Alignment.Center,
    ) {
        if (haloColor != Color.Transparent) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .scale(haloPulse)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(haloColor, Color.Transparent),
                        ),
                    ),
            )
        }
        Box(
            modifier = Modifier
                .scale(breathScale)
                .padding(inset)
                .fillMaxSize()
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.18f),
                            Color.White.copy(alpha = 0.04f),
                            Color.Black.copy(alpha = 0.25f),
                        ),
                        radius = diameter.value * 1.2f,
                    ),
                )
                .background(
                    Brush.linearGradient(
                        colors = listOf(edgeColor, Color.Transparent),
                    ),
                )
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .semantics { this.contentDescription = contentDescription }
                .then(buttonModifier),
            contentAlignment = Alignment.Center,
        ) {
            logo(Modifier.size((diameter.value * LOGO_RATIO).toInt().dp))
        }
    }
}

private const val LOGO_RATIO: Float = 0.46f
