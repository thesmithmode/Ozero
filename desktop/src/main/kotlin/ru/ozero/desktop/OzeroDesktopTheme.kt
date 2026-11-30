package ru.ozero.desktop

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun OzeroDesktopTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = OzeroDesktopPalette.StateConnected,
            onPrimary = OzeroDesktopPalette.Ink,
            secondary = OzeroDesktopPalette.Aqua,
            background = OzeroDesktopPalette.Bg0,
            surface = OzeroDesktopPalette.Bg1,
            surfaceVariant = OzeroDesktopPalette.Ink2,
            onSurface = OzeroDesktopPalette.Text,
            onSurfaceVariant = OzeroDesktopPalette.Text2,
            error = OzeroDesktopPalette.StateDanger,
        ),
        content = content,
    )
}

internal object OzeroDesktopPalette {
    val Ink = Color(0xFF0A1220)
    val Ink2 = Color(0xFF131E34)
    val Bg0 = Color(0xFF061021)
    val Bg1 = Color(0xFF0D1C3A)
    val Bg2 = Color(0xFF1A2F5C)
    val Text = Color(0xFFF4F7FB)
    val Text2 = Color(0xB8F4F7FB)
    val Text3 = Color(0x7AF4F7FB)
    val Line = Color(0x1AFFFFFF)
    val Line2 = Color(0x2EFFFFFF)

    val StateOff = Color(0xFF6B7A93)
    val StateConnecting = Color(0xFFF0B75A)
    val StateConnected = Color(0xFF5FDCC1)
    val StateDanger = Color(0xFFFF6B6B)

    val Aqua = Color(0xFF5AD6FF)
    val Teal = Color(0xFF2FB4A8)
    val Violet = Color(0xFF8A6BFF)
    val Amber = Color(0xFFFFB86B)

    val LakeOffA = Color(0xFF1A2C52)
    val LakeOffB = Color(0xFF2A4878)
    val LakeConnectingA = Color(0xFFC97A2E)
    val LakeConnectingB = Color(0xFF7A4EC9)
    val LakeConnectedA = Color(0xFF1E6F9B)
    val LakeConnectedB = Color(0xFF2D9A8A)

    val GlassFill = Color(0x0BFFFFFF)
    val GlassFillStrong = Color(0x10FFFFFF)
    val GlassEdge = Color(0x1AFFFFFF)
    val GlassHighlight = Color(0x6BFFFFFF)
}

internal object OzeroDesktopShellPalette {
    val Panel = Color(0xFF13233F)
    val Muted = Color(0xB8F4F7FB)
    val GlassEdge = Color(0x2EFFFFFF)
}

internal object OzeroDesktopTokens {
    val MainHorizontalPadding: Dp = 16.dp
    val MainTopSpacing: Dp = 20.dp
    val MainBottomSpacing: Dp = 8.dp
    val PowerDiscDiameter: Dp = 256.dp
    val PowerDiscInset: Dp = 22.dp
    val DockRadius: Dp = 28.dp
    val DockButtonRadius: Dp = 22.dp
    val DockHorizontalPadding: Dp = 8.dp
    val DockVerticalPadding: Dp = 6.dp
    val DockGap: Dp = 2.dp
    val DockIconSize: Dp = 21.dp
    val DockButtonVerticalPadding: Dp = 8.dp
}

internal enum class OzeroDesktopBackdropState { Off, Connecting, Connected }

@Composable
internal fun OzeroDesktopBackground(
    state: OzeroDesktopBackdropState,
    content: @Composable () -> Unit,
) {
    val (auraA, auraB) = when (state) {
        OzeroDesktopBackdropState.Off ->
            OzeroDesktopPalette.LakeOffA to OzeroDesktopPalette.LakeOffB
        OzeroDesktopBackdropState.Connecting ->
            OzeroDesktopPalette.LakeConnectingA to OzeroDesktopPalette.LakeConnectingB
        OzeroDesktopBackdropState.Connected ->
            OzeroDesktopPalette.LakeConnectedA to OzeroDesktopPalette.LakeConnectedB
    }
    val transition = rememberInfiniteTransition(label = "desktop-lake-drift")
    val drift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 22_000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "desktop-drift",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(OzeroDesktopPalette.Bg2, OzeroDesktopPalette.Bg0),
                    radius = 1500f,
                ),
            ),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val width = size.width
            val height = size.height
            val firstCenter = Offset(width * (0.25f + drift * 0.06f), height * (0.30f + drift * 0.04f))
            val secondCenter = Offset(width * (0.78f - drift * 0.05f), height * (0.78f - drift * 0.04f))
            val firstRadius = width * 0.6f
            val secondRadius = width * 0.55f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(auraA.copy(alpha = 0.85f), Color.Transparent),
                    center = firstCenter,
                    radius = firstRadius,
                ),
                radius = firstRadius,
                center = firstCenter,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(auraB.copy(alpha = 0.7f), Color.Transparent),
                    center = secondCenter,
                    radius = secondRadius,
                ),
                radius = secondRadius,
                center = secondCenter,
            )
        }
        content()
    }
}

internal enum class OzeroDesktopNavigationIcon { Home, Servers, SplitTunnel, Settings }

@Composable
internal fun OzeroDesktopNavigationIcon(
    icon: OzeroDesktopNavigationIcon,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val scale = minOf(size.width, size.height) / 24f
        when (icon) {
            OzeroDesktopNavigationIcon.Home -> drawHomeIcon(tint, scale)
            OzeroDesktopNavigationIcon.Servers -> drawLocationIcon(tint, scale)
            OzeroDesktopNavigationIcon.SplitTunnel -> drawSplitIcon(tint, scale)
            OzeroDesktopNavigationIcon.Settings -> drawSettingsIcon(tint, scale)
        }
    }
}

private fun DrawScope.drawHomeIcon(color: Color, scale: Float) {
    val path = Path().apply {
        moveTo(10f * scale, 20f * scale)
        lineTo(10f * scale, 14f * scale)
        lineTo(14f * scale, 14f * scale)
        lineTo(14f * scale, 20f * scale)
        lineTo(19f * scale, 20f * scale)
        lineTo(19f * scale, 11f * scale)
        lineTo(22f * scale, 11f * scale)
        lineTo(12f * scale, 3f * scale)
        lineTo(2f * scale, 11f * scale)
        lineTo(5f * scale, 11f * scale)
        lineTo(5f * scale, 20f * scale)
        close()
    }
    drawPath(path, color)
}

private fun DrawScope.drawLocationIcon(color: Color, scale: Float) {
    val path = Path().apply {
        fillType = PathFillType.EvenOdd
        moveTo(12f * scale, 2f * scale)
        cubicTo(8.13f * scale, 2f * scale, 5f * scale, 5.13f * scale, 5f * scale, 9f * scale)
        cubicTo(5f * scale, 14.25f * scale, 12f * scale, 22f * scale, 12f * scale, 22f * scale)
        cubicTo(12f * scale, 22f * scale, 19f * scale, 14.25f * scale, 19f * scale, 9f * scale)
        cubicTo(19f * scale, 5.13f * scale, 15.87f * scale, 2f * scale, 12f * scale, 2f * scale)
        close()
        addOval(Rect(9.5f * scale, 6.5f * scale, 14.5f * scale, 11.5f * scale))
    }
    drawPath(path, color)
}

private fun DrawScope.drawSplitIcon(color: Color, scale: Float) {
    val path = Path().apply {
        moveTo(14f * scale, 4f * scale)
        lineTo(16.29f * scale, 6.29f * scale)
        lineTo(13.41f * scale, 9.17f * scale)
        lineTo(14.83f * scale, 10.59f * scale)
        lineTo(17.71f * scale, 7.71f * scale)
        lineTo(20f * scale, 10f * scale)
        lineTo(20f * scale, 4f * scale)
        lineTo(14f * scale, 4f * scale)
        close()
        moveTo(10f * scale, 4f * scale)
        lineTo(4f * scale, 4f * scale)
        lineTo(4f * scale, 10f * scale)
        lineTo(6.29f * scale, 7.71f * scale)
        lineTo(11f * scale, 12.41f * scale)
        lineTo(11f * scale, 20f * scale)
        lineTo(13f * scale, 20f * scale)
        lineTo(13f * scale, 11.59f * scale)
        lineTo(7.71f * scale, 6.29f * scale)
        lineTo(10f * scale, 4f * scale)
        close()
    }
    drawPath(path, color)
}

private fun DrawScope.drawSettingsIcon(color: Color, scale: Float) {
    val path = Path().apply {
        fillType = PathFillType.EvenOdd
        val centerX = 12f * scale
        val centerY = 12f * scale
        val radii = floatArrayOf(10f, 10f, 8.6f, 8.6f)
        for (step in 0 until 32) {
            val angle = Math.toRadians((step * 11.25 - 90.0))
            val radius = radii[step % radii.size] * scale
            val x = centerX + kotlin.math.cos(angle).toFloat() * radius
            val y = centerY + kotlin.math.sin(angle).toFloat() * radius
            if (step == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
        addOval(Rect(8.5f * scale, 8.5f * scale, 15.5f * scale, 15.5f * scale))
    }
    drawPath(path, color)
}
