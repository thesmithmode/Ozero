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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.settings.DesktopColorMode
import ru.ozero.desktop.settings.LocalDesktopLanguageTag

@Composable
internal fun OzeroDesktopTheme(
    mode: DesktopColorMode = DesktopColorMode.DARK,
    languageTag: String = "ru",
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
            background = palette.Bg0,
            surface = palette.Bg1,
            onSurface = palette.Text,
            surfaceVariant = palette.Ink2,
            onSurfaceVariant = palette.Text2,
            error = palette.StateDanger,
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
    CompositionLocalProvider(LocalDesktopPalette provides palette, LocalDesktopLanguageTag provides languageTag) {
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
        Text2 = Color(0xB8F4F7FB),
        Text3 = Color(0x7AF4F7FB),
        Line = Color(0x1AFFFFFF),
        Line2 = Color(0x2EFFFFFF),
        StateOff = Color(0xFF6B7A93),
        StateConnecting = Color(0xFFF0B75A),
        StateConnected = Color(0xFF5FDCC1),
        StateDanger = Color(0xFFFF6B6B),
        Aqua = Color(0xFF5AD6FF),
        Teal = Color(0xFF2FB4A8),
        Violet = Color(0xFF8A6BFF),
        Amber = Color(0xFFFFB86B),
        LakeOffA = Color(0xFF1A2C52),
        LakeOffB = Color(0xFF2A4878),
        LakeConnectingA = Color(0xFFC97A2E),
        LakeConnectingB = Color(0xFF7A4EC9),
        LakeConnectedA = Color(0xFF1E6F9B),
        LakeConnectedB = Color(0xFF2D9A8A),
        GlassFill = Color(0x0BFFFFFF),
        GlassFillStrong = Color(0x10FFFFFF),
        GlassEdge = Color(0x1AFFFFFF),
        GlassHighlight = Color(0x6BFFFFFF),
        ShellPanel = Color(0xFF13233F),
        ShellMuted = Color(0xB8F4F7FB),
        ShellGlassEdge = Color(0x2EFFFFFF),
        EngineChartColors = listOf(
            Color(0xFF5AD6FF), Color(0xFFFFB86B), Color(0xFF8A6BFF),
            Color(0xFF2FB4A8), Color(0xFF5FDCC1), Color(0xFFFF6B6B),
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
    val MainBottomSpacing: Dp = 16.dp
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
    val driftState = if (state == OzeroDesktopBackdropState.Connecting) rememberDesktopLakeDrift() else null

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
            val drift = driftState?.value ?: 0f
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

@Composable
private fun rememberDesktopLakeDrift(): State<Float> {
    val transition = rememberInfiniteTransition(label = "desktop-lake-drift")
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 22_000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "desktop-drift",
    )
}

internal enum class OzeroDesktopNavigationIcon { Home, Servers, SplitTunnel, Settings }

@Composable
internal fun OzeroDesktopNavigationIcon(
    icon: OzeroDesktopNavigationIcon,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val vector = when (icon) {
        OzeroDesktopNavigationIcon.Home -> Icons.Filled.Home
        OzeroDesktopNavigationIcon.Servers -> Icons.Filled.LocationOn
        OzeroDesktopNavigationIcon.SplitTunnel -> desktopCallSplit
        OzeroDesktopNavigationIcon.Settings -> Icons.Filled.Settings
    }
    Icon(imageVector = vector, contentDescription = null, modifier = modifier, tint = tint)
}

private val desktopCallSplit by lazy {
    ImageVector.Builder(
        name = "OzeroCallSplit",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).path(fill = SolidColor(Color.Black)) {
        moveTo(14f, 4f)
        lineToRelative(2.29f, 2.29f)
        lineToRelative(-2.88f, 2.88f)
        lineToRelative(1.42f, 1.42f)
        lineToRelative(2.88f, -2.88f)
        lineTo(20f, 10f)
        verticalLineTo(4f)
        horizontalLineTo(14f)
        close()
        moveTo(10f, 4f)
        horizontalLineTo(4f)
        verticalLineToRelative(6f)
        lineToRelative(2.29f, -2.29f)
        lineToRelative(4.71f, 4.7f)
        verticalLineTo(20f)
        horizontalLineToRelative(2f)
        verticalLineToRelative(-8.41f)
        lineToRelative(-5.29f, -5.3f)
        lineTo(10f, 4f)
        close()
    }.build()
}
