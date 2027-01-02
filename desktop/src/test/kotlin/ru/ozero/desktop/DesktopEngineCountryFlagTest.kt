package ru.ozero.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.components.ExitNodeValue
import ru.ozero.app.ui.settings.engines.FptnServerRow
import ru.ozero.app.ui.settings.engines.GfVpnCountryCard
import ru.ozero.app.ui.settings.engines.UrnetworkLocationRow
import ru.ozero.app.ui.settings.engines.fptnCountryFlag
import ru.ozero.app.ui.settings.engines.gfVpnCountryItems
import ru.ozero.app.ui.theme.LocalCountryFlagFont
import ru.ozero.commonnet.CountryFlag
import ru.ozero.desktop.settings.desktopString

@OptIn(ExperimentalTestApi::class)
class DesktopEngineCountryFlagTest {
    @Test
    fun `the exit country is displayed as a colored flag`() = runComposeUiTest {
        val flag = CountryFlag.emoji("DE")
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Column { ExitNodeValue("192.0.2.7", "Example", "Town", flag, "Unknown") }
            }
        }
        onNodeWithText("192.0.2.7").assertIsDisplayed()
        onNodeWithText(flag).assertIsDisplayed().assertGermanFlagColors()
    }

    @Test
    fun `URnetwork shows the country flag alongside its selectable location`() = runComposeUiTest {
        val flag = CountryFlag.emoji("DE")
        val selected = mutableStateOf(false)
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                UrnetworkLocationRow("Berlin", flag, 3, selected.value, { selected.value = true })
            }
        }
        onNodeWithText(flag, useUnmergedTree = true).assertIsDisplayed().assertGermanFlagColors()
        onNodeWithText("Berlin").performClick().assertIsSelected()
        onNodeWithText("3", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun `FPTN country glyph has its colors and the server remains selectable`() = runComposeUiTest {
        val flag = fptnCountryFlag("DE")
        val selected = mutableStateOf(false)
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                FptnServerRow("Local test server", flag, selected.value, "server") { selected.value = true }
            }
        }
        onNodeWithText(flag, useUnmergedTree = true).assertIsDisplayed().assertGermanFlagColors()
        onNodeWithTag("server").performClick().assertIsSelected()
        onNodeWithText("Local test server").assertIsDisplayed()
    }

    @Test
    fun `GFVPN retains the entire localized label and styles only the flag`() = runComposeUiTest {
        val item = gfVpnCountryItems(listOf("DE" to listOf("node" to "Example")), Locale.ENGLISH).single()
        val selected = mutableStateOf("")
        var label = ""
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Column {
                    label = desktopString("gfvpn_country_entry", item.flag, item.name, item.choices.size)
                    GfVpnCountryCard(item, selected.value == item.code, true, label, { selected.value = it })
                }
            }
        }
        waitForIdle()
        onNodeWithText(label).performClick().assertIsSelected()
        onNodeWithText(label, useUnmergedTree = true).apply {
            assertGermanFlagColors()
            val text = fetchSemanticsNode().config[SemanticsProperties.Text].single()
            assertEquals(label, text.text)
            assertEquals(listOf(item.flag), text.spanStyles.map { label.substring(it.start, it.end) })
        }
        runOnIdle { assertEquals("DE", selected.value) }
    }

    @Test
    fun `without the desktop font GFVPN leaves all multilingual text unstyled`() = runComposeUiTest {
        val item = gfVpnCountryItems(listOf("DE" to emptyList()), Locale.FRENCH).single()
        val label = "${item.name} · ${item.flag}"
        setContent {
            OzeroDesktopTheme {
                CompositionLocalProvider(LocalCountryFlagFont provides null) {
                    GfVpnCountryCard(item, false, true, label, {})
                }
            }
        }
        val labelNode = onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode()
        val text = labelNode.config[SemanticsProperties.Text].single()
        assertEquals(label, text.text)
        assertTrue(text.spanStyles.isEmpty())
    }

    private fun SemanticsNodeInteraction.assertGermanFlagColors() {
        val image = captureToImage().toPixelMap()
        fun hasStripe(green: (Float) -> Boolean): Boolean = (0 until image.height).any { y ->
            (0 until image.width).any { x ->
                val color = image[x, y]
                color.red > 0.7f && color.blue < 0.3f && green(color.green)
            }
        }
        assertTrue(hasStripe { it < 0.3f }, "Missing red stripe")
        assertTrue(hasStripe { it > 0.45f }, "Missing gold stripe")
    }
}
