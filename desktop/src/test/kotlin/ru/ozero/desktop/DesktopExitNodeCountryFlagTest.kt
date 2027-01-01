package ru.ozero.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.components.ExitNodeValue
import ru.ozero.commonnet.CountryFlag
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopExitNodeCountryFlagTest {
    @Test
    fun exitCountryIsAFlagRatherThanMonochromeRegionalLetters() = runComposeUiTest {
        val flag = CountryFlag.emoji("DE")
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Column { ExitNodeValue("192.0.2.7", "Example", "Town", flag, "Unknown") }
            }
        }
        onNodeWithText("192.0.2.7").assertIsDisplayed()
        val pixels = onNodeWithText(flag).assertIsDisplayed().captureToImage().toPixelMap()
        fun containsColor(predicate: (Color) -> Boolean) =
            (0 until pixels.height).any { y -> (0 until pixels.width).any { x -> predicate(pixels[x, y]) } }
        assertTrue(containsColor { it.red > 0.7f && it.green < 0.3f && it.blue < 0.3f }, "Missing red stripe")
        assertTrue(containsColor { it.red > 0.7f && it.green > 0.45f && it.blue < 0.3f }, "Missing gold stripe")
    }
}
