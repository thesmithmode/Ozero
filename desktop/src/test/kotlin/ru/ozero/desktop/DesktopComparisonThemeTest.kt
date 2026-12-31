package ru.ozero.desktop

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.FontHinting
import androidx.compose.ui.text.FontSmoothing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.theme.OzeroDarkColors
import ru.ozero.app.ui.theme.OzeroTheme

@OptIn(ExperimentalTestApi::class, ExperimentalTextApi::class)
class DesktopComparisonThemeTest {
    @Test
    fun `shared theme inherits desktop typography and uses the same dark palette`() = runComposeUiTest {
        lateinit var outerType: Typography
        lateinit var innerType: Typography
        lateinit var outerColors: ColorScheme
        lateinit var innerColors: ColorScheme
        setContent {
            OzeroDesktopTheme {
                outerType = MaterialTheme.typography
                outerColors = MaterialTheme.colorScheme
                OzeroTheme {
                    innerType = MaterialTheme.typography
                    innerColors = MaterialTheme.colorScheme
                }
            }
        }
        runOnIdle {
            val rasterization = requireNotNull(innerType.bodyLarge.platformStyle?.paragraphStyle)
                .fontRasterizationSettings
            val linux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
            assertEquals(if (linux) FontHinting.Slight else FontHinting.Normal, rasterization.hinting)
            assertEquals(false, rasterization.autoHintingForced)
            assertEquals(FontSmoothing.AntiAlias, rasterization.smoothing)
            assertEquals(false, rasterization.subpixelPositioning)
            assertEquals(desktopTypography.bodyMedium, outerType.bodyMedium)
            assertEquals(outerType.bodyMedium, innerType.bodyMedium)
            assertEquals(outerType.titleMedium, innerType.titleMedium)
            assertEquals(outerType.headlineSmall, innerType.headlineSmall)
            assertNotEquals(Typography().bodyMedium.fontFamily, innerType.bodyMedium.fontFamily)
            assertEquals(OzeroDarkColors, outerColors)
            assertEquals(outerColors, innerColors)
        }
    }
}
