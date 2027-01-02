package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.font.FontFamily
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.LocalCountryFlagFont
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GfVpnCountryFlagFontTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun localizedCountryLabelStylesOnlyItsFlagAndRemainsSelectable() {
        val item = gfVpnCountryItems(listOf("DE" to emptyList()), Locale.ENGLISH).single()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val label = app.getString(R.string.gfvpn_country_entry, item.flag, item.name, item.choices.size)
        val selected = mutableStateOf("")
        val flagFont = mutableStateOf<FontFamily?>(FontFamily.Serif)
        rule.setContent {
            OzeroTheme {
                CompositionLocalProvider(LocalCountryFlagFont provides flagFont.value) {
                    GfVpnCountryCard(item, selected.value == item.code, true, label, { selected.value = it })
                }
            }
        }
        val textNode = rule.onNodeWithText(label, useUnmergedTree = true)
        val styled = textNode.fetchSemanticsNode().config[SemanticsProperties.Text].single()
        assertEquals(label, styled.text)
        assertEquals(listOf(item.flag), styled.spanStyles.map { label.substring(it.start, it.end) })
        assertEquals(FontFamily.Serif, styled.spanStyles.single().item.fontFamily)
        rule.onNodeWithText(label).performClick().assertIsSelected()
        rule.runOnIdle {
            assertEquals("DE", selected.value)
            flagFont.value = null
        }
        val unstyled = textNode.fetchSemanticsNode().config[SemanticsProperties.Text].single()
        assertEquals(label, unstyled.text)
        assertTrue(unstyled.spanStyles.isEmpty())
    }

    @Test
    fun unavailableCountryKeepsItsEntirePlainLabelWhenThereIsNoFlagToStyle() {
        val country = gfVpnCountryItems(listOf("DE" to emptyList()), Locale.ENGLISH).single()
        val item = mutableStateOf(country)
        rule.setContent {
            OzeroTheme {
                CompositionLocalProvider(LocalCountryFlagFont provides FontFamily.Serif) {
                    GfVpnCountryCard(item.value, false, false, country.name, { error("Disabled country selected") })
                }
            }
        }

        fun assertPlainLabel() {
            rule.onNodeWithText(country.name).assertIsNotEnabled()
            val node = rule.onNodeWithText(country.name, useUnmergedTree = true).fetchSemanticsNode()
            val label = node.config[SemanticsProperties.Text].single()
            assertEquals(country.name, label.text)
            assertTrue(label.spanStyles.isEmpty())
        }
        assertPlainLabel()
        rule.runOnIdle { item.value = country.copy(flag = "") }
        assertPlainLabel()
    }
}
