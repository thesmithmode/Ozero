package ru.ozero.desktop.settings

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopPalette
import ru.ozero.desktop.desktopSurfaceButtonColorPolicy

class DesktopSettingsButtonContrastTest {
    @Test
    fun `settings action styles meet WCAG AA in dark and light palettes`() {
        val darkSurfaceButton = desktopSurfaceButtonColorPolicy(DesktopPalette.Dark)
        val lightSurfaceButton = desktopSurfaceButtonColorPolicy(DesktopPalette.Light)
        assertEquals(DesktopPalette.Dark.Bg1, darkSurfaceButton.containerColor)
        assertEquals(DesktopPalette.Dark.Text, darkSurfaceButton.contentColor)
        assertEquals(DesktopPalette.Light.Bg1, lightSurfaceButton.containerColor)
        assertEquals(DesktopPalette.Light.Text, lightSurfaceButton.contentColor)

        val pairs = listOf(
            ContrastPair(
                "dark settings outlined/text button",
                darkSurfaceButton.contentColor,
                darkSurfaceButton.containerColor,
            ),
            ContrastPair(
                "light settings outlined/text button",
                lightSurfaceButton.contentColor,
                lightSurfaceButton.containerColor,
            ),
            ContrastPair(
                "dark primary Button and selected chip",
                DesktopPalette.Dark.Ink,
                DesktopPalette.Dark.StateConnected,
            ),
            ContrastPair(
                "light primary Button and selected chip",
                DesktopPalette.Light.Ink,
                DesktopPalette.Light.StateConnected,
            ),
            ContrastPair(
                "dark default dialog outlined button",
                DesktopPalette.Dark.StateConnected,
                DesktopPalette.Dark.Bg1,
            ),
            ContrastPair(
                "light default dialog outlined button",
                DesktopPalette.Light.StateConnected,
                DesktopPalette.Light.Bg1,
            ),
            ContrastPair(
                "dark TextButton in confirmation dialog",
                DesktopPalette.Dark.StateConnected,
                DesktopPalette.Dark.Bg1,
            ),
            ContrastPair(
                "light TextButton in confirmation dialog",
                DesktopPalette.Light.StateConnected,
                DesktopPalette.Light.Bg1,
            ),
            ContrastPair(
                "dark destructive action on traffic card",
                DesktopPalette.Dark.StateDanger,
                DesktopPalette.Dark.Ink2,
            ),
            ContrastPair(
                "light destructive action on traffic card",
                DesktopPalette.Light.StateDanger,
                DesktopPalette.Light.Ink2,
            ),
            ContrastPair(
                "dark destructive action in dialog",
                DesktopPalette.Dark.StateDanger,
                DesktopPalette.Dark.Bg1,
            ),
            ContrastPair(
                "light destructive action in dialog",
                DesktopPalette.Light.StateDanger,
                DesktopPalette.Light.Bg1,
            ),
        )

        pairs.forEach { pair ->
            assertTrue(
                contrastRatio(pair.foreground, pair.background) >= MINIMUM_TEXT_CONTRAST,
                "${pair.name}: ${pair.foreground.hex()} on ${pair.background.hex()} is below 4.5:1",
            )
        }
    }

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val foregroundLuminance = relativeLuminance(foreground)
        val backgroundLuminance = relativeLuminance(background)
        val lighter = maxOf(foregroundLuminance, backgroundLuminance)
        val darker = minOf(foregroundLuminance, backgroundLuminance)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(color: Color): Double {
        val argb = color.toArgb()
        val red = linearize((argb shr 16 and 0xFF) / 255.0)
        val green = linearize((argb shr 8 and 0xFF) / 255.0)
        val blue = linearize((argb and 0xFF) / 255.0)
        return 0.2126 * red + 0.7152 * green + 0.0722 * blue
    }

    private fun linearize(channel: Double): Double = if (channel <= 0.04045) {
        channel / 12.92
    } else {
        ((channel + 0.055) / 1.055).let { it * it * it }
    }

    private fun Color.hex(): String = "#${toArgb().toUInt().toString(16).uppercase().takeLast(6)}"

    private data class ContrastPair(val name: String, val foreground: Color, val background: Color)

    private companion object {
        const val MINIMUM_TEXT_CONTRAST = 4.5
    }
}
