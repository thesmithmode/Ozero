package ru.ozero.desktop

import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

internal data class DesktopControlColorPolicy(
    val containerColor: Color,
    val contentColor: Color,
)

internal fun desktopSurfaceButtonColorPolicy(palette: DesktopPaletteColors): DesktopControlColorPolicy =
    DesktopControlColorPolicy(
        containerColor = palette.Bg1,
        contentColor = palette.Text,
    )

@Composable
internal fun desktopSurfaceOutlinedButtonColors() =
    desktopSurfaceButtonColorPolicy(OzeroDesktopPalette).let { colors ->
        ButtonDefaults.outlinedButtonColors(
            containerColor = colors.containerColor,
            contentColor = colors.contentColor,
        )
    }

@Composable
internal fun desktopSurfaceTextButtonColors() =
    desktopSurfaceButtonColorPolicy(OzeroDesktopPalette).let { colors ->
        ButtonDefaults.textButtonColors(
            containerColor = colors.containerColor,
            contentColor = colors.contentColor,
        )
    }
