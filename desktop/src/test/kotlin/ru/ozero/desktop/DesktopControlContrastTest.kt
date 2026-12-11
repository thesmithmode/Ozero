package ru.ozero.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopControlContrastTest {
    @Test
    fun `dark theme matches Android text glass and state colors`() {
        with(DesktopPalette.Dark) {
            assertEquals(Color(0xB8F4F7FB), Text2)
            assertEquals(Color(0x7AF4F7FB), Text3)
            assertEquals(Color(0x1AFFFFFF), Line)
            assertEquals(Color(0x2EFFFFFF), Line2)
            assertEquals(Line, GlassEdge)
            assertEquals(Color(0xFF6B7A93), StateOff)
            assertEquals(Color(0xFFFF6B6B), StateDanger)
            assertEquals(Color(0xFF8A6BFF), Violet)
            assertEquals(Color(0xFFFFB86B), Amber)
        }
    }

    @Test
    fun `explicit button and selected chip colors meet WCAG AA in both palettes`() {
        val darkButtonColors = desktopSurfaceButtonColorPolicy(DesktopPalette.Dark)
        val lightButtonColors = desktopSurfaceButtonColorPolicy(DesktopPalette.Light)
        assertEquals(DesktopPalette.Dark.Bg1, darkButtonColors.containerColor)
        assertEquals(DesktopPalette.Dark.Text, darkButtonColors.contentColor)
        assertEquals(DesktopPalette.Light.Bg1, lightButtonColors.containerColor)
        assertEquals(DesktopPalette.Light.Text, lightButtonColors.contentColor)

        val pairs = listOf(
            ContrastPair("dark outlined button", darkButtonColors.contentColor, darkButtonColors.containerColor),
            ContrastPair("light outlined button", lightButtonColors.contentColor, lightButtonColors.containerColor),
            ContrastPair("dark settings button", DesktopPalette.Dark.Text, DesktopPalette.Dark.ShellPanel),
            ContrastPair("light settings button", DesktopPalette.Light.Text, DesktopPalette.Light.ShellPanel),
            ContrastPair("dark settings chevron", DesktopPalette.Dark.Text2, DesktopPalette.Dark.ShellPanel),
            ContrastPair("light settings chevron", DesktopPalette.Light.Text2, DesktopPalette.Light.ShellPanel),
            ContrastPair("dark save button", DesktopPalette.Dark.Ink, DesktopPalette.Dark.StateConnected),
            ContrastPair("light save button", DesktopPalette.Light.Ink, DesktopPalette.Light.StateConnected),
            ContrastPair("dark selected engine chip", DesktopPalette.Dark.Ink, DesktopPalette.Dark.StateConnected),
            ContrastPair("light selected engine chip", DesktopPalette.Light.Ink, DesktopPalette.Light.StateConnected),
        )

        pairs.forEach { pair ->
            val contrast = contrastRatio(pair.foreground, pair.background)
            assertTrue(
                contrast >= MINIMUM_TEXT_CONTRAST,
                "${pair.name}: ${contrast.format()} : 1 " +
                    "(${pair.foreground.hex()} on ${pair.background.hex()}) is below 4.5 : 1",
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

    private fun Double.format(): String = "%.2f".format(this)

    private data class ContrastPair(val name: String, val foreground: Color, val background: Color)

    private companion object {
        const val MINIMUM_TEXT_CONTRAST = 4.5
    }
}
