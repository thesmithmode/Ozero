package ru.ozero.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.font.FontFamily

internal val LocalCountryFlagFont = staticCompositionLocalOf<FontFamily?> { null }
internal val LocalOzeroMonospace = staticCompositionLocalOf<FontFamily> { FontFamily.Monospace }

private val LightColors =
    lightColorScheme(
        primary = OzeroPalette.Teal,
        onPrimary = OzeroPalette.Text,
        secondary = OzeroPalette.Aqua,
        background = OzeroPalette.Bg0,
        surface = OzeroPalette.Bg1,
        onSurface = OzeroPalette.Text,
        error = OzeroPalette.StateDanger,
    )

internal val OzeroDarkColors =
    darkColorScheme(
        primary = OzeroPalette.StateConnected,
        onPrimary = OzeroPalette.Ink,
        secondary = OzeroPalette.Aqua,
        background = OzeroPalette.Bg0,
        surface = OzeroPalette.Bg1,
        surfaceVariant = OzeroPalette.Ink2,
        onSurface = OzeroPalette.Text,
        onSurfaceVariant = OzeroPalette.Text2,
        error = OzeroPalette.StateDanger,
    )

@Composable
fun OzeroTheme(darkTheme: Boolean = true, content: @Composable () -> Unit) {
    OzeroTheme(
        colorScheme = if (darkTheme) OzeroDarkColors else LightColors,
        typography = MaterialTheme.typography,
        content = content,
    )
}

@Composable
internal fun OzeroTheme(colorScheme: ColorScheme, typography: Typography, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = colorScheme,
        typography = typography,
        content = content,
    )
}
