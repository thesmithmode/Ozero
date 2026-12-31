package ru.ozero.desktop

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.FontHinting
import androidx.compose.ui.text.FontSmoothing
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.text.platform.FontLoadResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.theme.OzeroDarkColors
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.desktop.settings.DesktopLanguageScreen

@OptIn(ExperimentalTestApi::class, ExperimentalTextApi::class)
class DesktopComparisonThemeTest {
    @Test
    fun `Roboto semibold resolves to the Android medium face while bold stays bold`() = runComposeUiTest {
        lateinit var resolver: FontFamily.Resolver
        lateinit var family: FontFamily
        setContent {
            OzeroDesktopTheme {
                resolver = LocalFontFamilyResolver.current
                family = requireNotNull(MaterialTheme.typography.headlineSmall.fontFamily)
            }
        }
        runOnIdle {
            fun resolvedWeight(weight: FontWeight): Int {
                val result = resolver.resolve(family, weight).value as FontLoadResult
                return requireNotNull(result.typeface).fontStyle.weight
            }

            assertEquals(FontWeight.Medium.weight, resolvedWeight(FontWeight.SemiBold))
            assertEquals(FontWeight.Bold.weight, resolvedWeight(FontWeight.Bold))
        }
    }

    @Test
    fun `settings language names use Android fonts independent of installed fonts`() = checkLanguageFonts {
        DesktopLanguageScreen(currentTag = null, onSelect = {})
    }

    @Test
    fun `first launch language names use the same Android fonts as settings`() = checkLanguageFonts {
        DesktopOnboardingScreen(importBusy = false, importMessage = null, onImport = {}, onComplete = { true })
    }

    private fun checkLanguageFonts(screen: @Composable () -> Unit) = runComposeUiTest {
        setContent { OzeroDesktopTheme(languageTag = "ru", content = screen) }

        fun familyOf(name: String): FontFamily? {
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText(name, useUnmergedTree = true).performScrollTo()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single().layoutInput.style.fontFamily
        }

        assertEquals(desktopTypography.bodyLarge.fontFamily, familyOf("Русский"))
        assertEquals(FontFamily(Font("fonts/NotoNaskhArabicUI-Regular.ttf")), familyOf("العربية"))
        assertEquals(FontFamily(Font("fonts/NotoSansDevanagariUI-Regular.ttf")), familyOf("हिन्दी"))
    }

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
