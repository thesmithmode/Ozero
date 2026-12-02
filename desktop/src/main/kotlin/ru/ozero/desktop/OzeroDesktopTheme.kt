package ru.ozero.desktop

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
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
import ru.ozero.desktop.settings.DesktopColorMode

@Composable
internal fun OzeroDesktopTheme(
    mode: DesktopColorMode = DesktopColorMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val dark = when (mode) {
        DesktopColorMode.SYSTEM -> isSystemInDarkTheme()
        DesktopColorMode.LIGHT -> false
        DesktopColorMode.DARK -> true
    }
    val palette = if (dark) DesktopPalette.Dark else DesktopPalette.Light
    val colorScheme = if (dark) {
        darkColorScheme(
            primary = palette.StateConnected,
            onPrimary = palette.Ink,
            secondary = palette.Aqua,
            onSecondary = palette.Ink,
            background = palette.Bg0,
            onBackground = palette.Text,
            surface = palette.Bg1,
            onSurface = palette.Text,
            surfaceVariant = palette.Ink2,
            onSurfaceVariant = palette.Text2,
            error = palette.StateDanger,
            onError = palette.Ink,
            outline = palette.Line2,
            outlineVariant = palette.Line,
        )
    } else {
        lightColorScheme(
            primary = palette.StateConnected,
            onPrimary = palette.Ink,
            secondary = palette.Aqua,
            onSecondary = palette.Ink,
            background = palette.Bg0,
            onBackground = palette.Text,
            surface = palette.Bg1,
            onSurface = palette.Text,
            surfaceVariant = palette.Ink2,
            onSurfaceVariant = palette.Text2,
            error = palette.StateDanger,
            onError = palette.Ink,
            outline = palette.Line2,
            outlineVariant = palette.Line,
        )
    }
    CompositionLocalProvider(LocalDesktopPalette provides palette) {
        MaterialTheme(colorScheme = colorScheme, content = content)
    }
}

internal data class DesktopPaletteColors(
    val Ink: Color,
    val Ink2: Color,
    val Bg0: Color,
    val Bg1: Color,
    val Bg2: Color,
    val Text: Color,
    val Text2: Color,
    val Text3: Color,
    val Line: Color,
    val Line2: Color,
    val StateOff: Color,
    val StateConnecting: Color,
    val StateConnected: Color,
    val StateDanger: Color,
    val Aqua: Color,
    val Teal: Color,
    val Violet: Color,
    val Amber: Color,
    val LakeOffA: Color,
    val LakeOffB: Color,
    val LakeConnectingA: Color,
    val LakeConnectingB: Color,
    val LakeConnectedA: Color,
    val LakeConnectedB: Color,
    val GlassFill: Color,
    val GlassFillStrong: Color,
    val GlassEdge: Color,
    val GlassHighlight: Color,
    val ShellPanel: Color,
    val ShellMuted: Color,
    val ShellGlassEdge: Color,
    val EngineChartColors: List<Color>,
)

private val LocalDesktopPalette = staticCompositionLocalOf { DesktopPalette.Dark }

internal val OzeroDesktopPalette: DesktopPaletteColors
    @Composable get() = LocalDesktopPalette.current

internal val OzeroDesktopShellPalette: DesktopPaletteColors
    @Composable get() = LocalDesktopPalette.current

internal object DesktopPalette {
    val Dark = DesktopPaletteColors(
        Ink = Color(0xFF0A1220),
        Ink2 = Color(0xFF131E34),
        Bg0 = Color(0xFF061021),
        Bg1 = Color(0xFF0D1C3A),
        Bg2 = Color(0xFF1A2F5C),
        Text = Color(0xFFF4F7FB),
        Text2 = Color(0xFFD6DFEC),
        Text3 = Color(0xFFB8C4D6),
        Line = Color(0x30FFFFFF),
        Line2 = Color(0x54FFFFFF),
        StateOff = Color(0xFF9AA8BC),
        StateConnecting = Color(0xFFF0B75A),
        StateConnected = Color(0xFF5FDCC1),
        StateDanger = Color(0xFFFF7777),
        Aqua = Color(0xFF5AD6FF),
        Teal = Color(0xFF2FB4A8),
        Violet = Color(0xFFB09AFF),
        Amber = Color(0xFFFFC078),
        LakeOffA = Color(0xFF1A2C52),
        LakeOffB = Color(0xFF2A4878),
        LakeConnectingA = Color(0xFFC97A2E),
        LakeConnectingB = Color(0xFF7A4EC9),
        LakeConnectedA = Color(0xFF1E6F9B),
        LakeConnectedB = Color(0xFF2D9A8A),
        GlassFill = Color(0x0BFFFFFF),
        GlassFillStrong = Color(0x10FFFFFF),
        GlassEdge = Color(0x30FFFFFF),
        GlassHighlight = Color(0x6BFFFFFF),
        ShellPanel = Color(0xFF13233F),
        ShellMuted = Color(0xFFD6DFEC),
        ShellGlassEdge = Color(0x54FFFFFF),
        EngineChartColors = listOf(
            Color(0xFF5AD6FF), Color(0xFFFFC078), Color(0xFFB09AFF),
            Color(0xFF2FB4A8), Color(0xFF5FDCC1), Color(0xFFFF7777),
        ),
    )

    val Light = DesktopPaletteColors(
        Ink = Color(0xFFFFFFFF),
        Ink2 = Color(0xFFF0F3F8),
        Bg0 = Color(0xFFF5F7FB),
        Bg1 = Color(0xFFFFFFFF),
        Bg2 = Color(0xFFE7ECF4),
        Text = Color(0xFF172033),
        Text2 = Color(0xFF3F4D62),
        Text3 = Color(0xFF56657A),
        Line = Color(0x24172033),
        Line2 = Color(0x48172033),
        StateOff = Color(0xFF5D6B80),
        StateConnecting = Color(0xFF865000),
        StateConnected = Color(0xFF006B59),
        StateDanger = Color(0xFFB3261E),
        Aqua = Color(0xFF00677F),
        Teal = Color(0xFF006C63),
        Violet = Color(0xFF6245B5),
        Amber = Color(0xFF8A4B00),
        LakeOffA = Color(0xFFDDE7F4),
        LakeOffB = Color(0xFFCFDCEC),
        LakeConnectingA = Color(0xFFE8C38F),
        LakeConnectingB = Color(0xFFD7C7EE),
        LakeConnectedA = Color(0xFFB8D9E9),
        LakeConnectedB = Color(0xFFB9DED5),
        GlassFill = Color(0x0A172033),
        GlassFillStrong = Color(0x10172033),
        GlassEdge = Color(0x24172033),
        GlassHighlight = Color(0x70FFFFFF),
        ShellPanel = Color(0xFFE8EDF5),
        ShellMuted = Color(0xFF45546A),
        ShellGlassEdge = Color(0x48172033),
        EngineChartColors = listOf(
            Color(0xFF00677F), Color(0xFF8A4B00), Color(0xFF6245B5),
            Color(0xFF006C63), Color(0xFF006B59), Color(0xFFB3261E),
        ),
    )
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
