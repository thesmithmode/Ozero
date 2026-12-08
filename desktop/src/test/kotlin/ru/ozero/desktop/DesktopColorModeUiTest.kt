package ru.ozero.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import kotlin.math.pow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopColorMode
import ru.ozero.desktop.settings.DesktopColorModeSettingsScreen
import ru.ozero.desktop.settings.DesktopPreferencesStore

@OptIn(ExperimentalTestApi::class)
class DesktopColorModeUiTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `inline color mode choices persist system light and dark preferences`() = runComposeUiTest {
        val preferencesStore = DesktopPreferencesStore(temporaryDirectory.resolve("color-mode.properties"))
        var selectedMode by mutableStateOf(preferencesStore.load().colorMode)
        setContent {
            OzeroDesktopTheme(selectedMode) {
                DesktopColorModeSettingsScreen(
                    selectedMode = selectedMode,
                    onModeSelected = { mode ->
                        preferencesStore.save(preferencesStore.load().copy(colorMode = mode))
                        selectedMode = mode
                    },
                )
            }
        }

        listOf(DesktopColorMode.SYSTEM, DesktopColorMode.LIGHT, DesktopColorMode.DARK).forEach { mode ->
            onNodeWithText(mode.title).performClick()
            waitForIdle()

            assertEquals(mode, preferencesStore.load().colorMode)
        }
    }

    @Test
    fun `light appearance settings use legible foreground and button color pairs`() = runComposeUiTest {
        var ratios = emptyList<Double>()
        setContent {
            OzeroDesktopTheme(DesktopColorMode.LIGHT) {
                val palette = OzeroDesktopPalette
                val shellPalette = OzeroDesktopShellPalette
                val colorScheme = MaterialTheme.colorScheme
                SideEffect {
                    ratios = listOf(
                        contrastRatio(colorScheme.onSurface, colorScheme.surface),
                        contrastRatio(colorScheme.onSurfaceVariant, colorScheme.surfaceVariant),
                        // Default Button, OutlinedButton and TextButton foreground/background pairs.
                        contrastRatio(colorScheme.onPrimary, colorScheme.primary),
                        contrastRatio(colorScheme.primary, colorScheme.surface),
                        contrastRatio(colorScheme.secondary, colorScheme.surface),
                        contrastRatio(colorScheme.error, colorScheme.surface),
                        // Settings navigation uses an explicit ShellPanel container and Text foreground.
                        contrastRatio(palette.Text, shellPalette.ShellPanel),
                        contrastRatio(shellPalette.ShellMuted, shellPalette.ShellPanel),
                        // Profile save and active filter buttons use StateConnected with Ink text.
                        contrastRatio(palette.Ink, palette.StateConnected),
                        contrastRatio(palette.Text2, palette.Bg0),
                        contrastRatio(palette.Text2, palette.Bg1),
                        contrastRatio(palette.Text3, palette.Bg0),
                        contrastRatio(palette.Aqua, palette.Bg0),
                        contrastRatio(palette.StateDanger, palette.Bg0),
                    )
                }
                DesktopColorModeSettingsScreen(DesktopColorMode.LIGHT, {})
            }
        }

        waitForIdle()
        onNodeWithText("Светлая").assertIsDisplayed()
        assertTrue(ratios.all { it >= MINIMUM_TEXT_CONTRAST }, ratios.toString())
    }

    @Test
    fun `dark appearance settings use legible foreground and button color pairs`() = runComposeUiTest {
        var ratios = emptyList<Double>()
        setContent {
            OzeroDesktopTheme(DesktopColorMode.DARK) {
                val palette = OzeroDesktopPalette
                val shellPalette = OzeroDesktopShellPalette
                val colorScheme = MaterialTheme.colorScheme
                SideEffect {
                    ratios = listOf(
                        contrastRatio(colorScheme.onSurface, colorScheme.surface),
                        contrastRatio(colorScheme.onSurfaceVariant, colorScheme.surfaceVariant),
                        // Default Button, OutlinedButton and TextButton foreground/background pairs.
                        contrastRatio(colorScheme.onPrimary, colorScheme.primary),
                        contrastRatio(colorScheme.primary, colorScheme.surface),
                        contrastRatio(colorScheme.secondary, colorScheme.surface),
                        contrastRatio(colorScheme.error, colorScheme.surface),
                        // Settings navigation uses an explicit ShellPanel container and Text foreground.
                        contrastRatio(palette.Text, shellPalette.ShellPanel),
                        contrastRatio(shellPalette.ShellMuted, shellPalette.ShellPanel),
                        // Profile save and active filter buttons use StateConnected with Ink text.
                        contrastRatio(palette.Ink, palette.StateConnected),
                        contrastRatio(palette.Text2, palette.Bg0),
                        contrastRatio(palette.Text2, palette.Bg1),
                        contrastRatio(palette.Text3, palette.Bg0),
                        contrastRatio(palette.Aqua, palette.Bg0),
                        contrastRatio(palette.StateDanger, palette.Bg0),
                    )
                }
                DesktopColorModeSettingsScreen(DesktopColorMode.DARK, {})
            }
        }

        waitForIdle()
        onNodeWithText("Тёмная").assertIsDisplayed()
        assertTrue(ratios.all { it >= MINIMUM_TEXT_CONTRAST }, ratios.toString())
    }

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val first = relativeLuminance(foreground)
        val second = relativeLuminance(background)
        val lighter = maxOf(first, second)
        val darker = minOf(first, second)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(color: Color): Double {
        fun channel(value: Float): Double {
            val normalized = value.toDouble()
            return if (normalized <= 0.04045) normalized / 12.92 else ((normalized + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
    }

    private companion object {
        const val MINIMUM_TEXT_CONTRAST = 4.5
    }
}
