package ru.ozero.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlin.math.ceil
import ru.ozero.app.ui.components.LakeColors
import ru.ozero.app.ui.components.LocalChartLabelWidth
import ru.ozero.app.ui.components.LocalLanguageNameFonts
import ru.ozero.app.ui.components.OzeroBackground
import ru.ozero.app.ui.components.OzeroBackgroundState
import ru.ozero.app.ui.icons.OzeroIcons
import ru.ozero.app.ui.settings.engines.LocalImportMenuLabelWidth
import ru.ozero.app.ui.settings.engines.LocalSingboxDialogPresentation
import ru.ozero.app.ui.settings.engines.SingboxDialogPresentation
import ru.ozero.app.ui.theme.LocalCountryFlagFont
import ru.ozero.app.ui.theme.LocalOzeroMonospace
import ru.ozero.app.ui.theme.OzeroDarkColors
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.desktop.settings.DesktopColorMode
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.LocalDesktopLanguageTag

@OptIn(ExperimentalComposeUiApi::class)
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
        OzeroDarkColors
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
    val windowSize = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val compact = windowSize.width > 0 && with(density) { windowSize.width.toDp() < 480.dp }
    val dialogPresentation = if (compact) {
        SingboxDialogPresentation(
            modifier = Modifier.fillMaxWidth(),
            properties = DialogProperties(usePlatformDefaultWidth = false),
        )
    } else {
        SingboxDialogPresentation()
    }
    CompositionLocalProvider(
        LocalDesktopPalette provides palette,
        // Skia can report a fractional line end beyond the rounded intrinsic width.
        LocalChartLabelWidth provides { layout ->
            maxOf(layout.size.width, ceil(layout.getLineRight(0)).toInt())
        },
        // Android LayoutIntrinsics reserves half a pixel for nonzero letter spacing.
        LocalImportMenuLabelWidth provides { layout ->
            val spacing = layout.layoutInput.style.letterSpacing
            if (spacing != TextUnit.Unspecified && spacing.value != 0f) {
                ceil(layout.multiParagraph.maxIntrinsicWidth + 0.5f).toInt()
            } else {
                layout.size.width
            }
        },
        LocalOzeroMonospace provides desktopMonospace,
        LocalCountryFlagFont provides desktopCountryFlags,
        LocalLanguageNameFonts provides desktopLanguageNameFonts,
        LocalDesktopLanguageTag provides languageTag,
        LocalLayoutDirection provides
            if (DesktopStrings.resolveTag(languageTag) == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
        LocalSingboxDialogPresentation provides dialogPresentation,
    ) {
        OzeroTheme(colorScheme = colorScheme, typography = desktopTypography, content = content)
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
        Ink = OzeroPalette.Ink,
        Ink2 = OzeroPalette.Ink2,
        Bg0 = OzeroPalette.Bg0,
        Bg1 = OzeroPalette.Bg1,
        Bg2 = OzeroPalette.Bg2,
        Text = OzeroPalette.Text,
        Text2 = OzeroPalette.Text2,
        Text3 = OzeroPalette.Text3,
        Line = OzeroPalette.Line,
        Line2 = OzeroPalette.Line2,
        StateOff = OzeroPalette.StateOff,
        StateConnecting = OzeroPalette.StateConnecting,
        StateConnected = OzeroPalette.StateConnected,
        StateDanger = OzeroPalette.StateDanger,
        Aqua = OzeroPalette.Aqua,
        Teal = OzeroPalette.Teal,
        Violet = OzeroPalette.Violet,
        Amber = OzeroPalette.Amber,
        LakeOffA = OzeroPalette.LakeOffA,
        LakeOffB = OzeroPalette.LakeOffB,
        LakeConnectingA = OzeroPalette.LakeConnectingA,
        LakeConnectingB = OzeroPalette.LakeConnectingB,
        LakeConnectedA = OzeroPalette.LakeConnectedA,
        LakeConnectedB = OzeroPalette.LakeConnectedB,
        GlassFill = OzeroPalette.GlassFill,
        GlassFillStrong = OzeroPalette.GlassFillStrong,
        GlassEdge = OzeroPalette.GlassEdge,
        GlassHighlight = OzeroPalette.GlassHighlight,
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

internal typealias OzeroDesktopBackdropState = OzeroBackgroundState

@Composable
internal fun OzeroDesktopBackground(
    state: OzeroDesktopBackdropState,
    content: @Composable () -> Unit,
) {
    val palette = OzeroDesktopPalette
    OzeroBackground(
        state = state,
        animate = state == OzeroDesktopBackdropState.Connecting,
        colors = remember(palette) {
            with(palette) {
                LakeColors(
                    LakeOffA,
                    LakeOffB,
                    LakeConnectingA,
                    LakeConnectingB,
                    LakeConnectedA,
                    LakeConnectedB,
                    Bg2,
                    Bg0,
                )
            }
        },
        content = content,
    )
}

internal enum class OzeroDesktopNavigationIcon { Home, Servers, SplitTunnel, Settings }

@Composable
internal fun OzeroDesktopNavigationIcon(
    icon: OzeroDesktopNavigationIcon,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Icon(imageVector = icon.vector, contentDescription = null, modifier = modifier, tint = tint)
}

internal val OzeroDesktopNavigationIcon.vector: ImageVector
    get() = when (this) {
        OzeroDesktopNavigationIcon.Home -> Icons.Filled.Home
        OzeroDesktopNavigationIcon.Servers -> Icons.Filled.LocationOn
        OzeroDesktopNavigationIcon.SplitTunnel -> OzeroIcons.CallSplit
        OzeroDesktopNavigationIcon.Settings -> Icons.Filled.Settings
    }
