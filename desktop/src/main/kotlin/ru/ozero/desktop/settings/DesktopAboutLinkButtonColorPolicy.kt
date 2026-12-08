package ru.ozero.desktop.settings

import androidx.compose.ui.graphics.Color
import ru.ozero.desktop.DesktopPaletteColors

internal data class DesktopAboutLinkButtonColorPolicy(
    val containerColor: Color,
    val contentColor: Color,
    val disabledContainerColor: Color,
    val disabledContentColor: Color,
    val disabledBorderColor: Color,
)

internal fun desktopAboutLinkButtonColorPolicy(
    palette: DesktopPaletteColors,
): DesktopAboutLinkButtonColorPolicy = DesktopAboutLinkButtonColorPolicy(
    containerColor = palette.StateConnected,
    contentColor = palette.Ink,
    disabledContainerColor = palette.Bg1,
    disabledContentColor = palette.Text2,
    disabledBorderColor = palette.StateOff,
)
