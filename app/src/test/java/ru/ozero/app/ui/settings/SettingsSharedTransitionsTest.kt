package ru.ozero.app.ui.settings

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSharedTransitionsTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun dropdownClosesOnSelectionAndDisablingClearsOpenMenu() {
        val selected = mutableStateOf("a")
        val enabled = mutableStateOf(true)
        val requests = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                SettingsDropdown("Choice", selected.value, listOf("a" to "Alpha", "b" to "Beta"), enabled.value) {
                    requests += it
                    selected.value = it
                }
            }
        }
        rule.onNodeWithText("Alpha").performClick()
        rule.onNodeWithText("Beta").performClick()
        rule.onNodeWithText("Alpha").assertDoesNotExist()
        rule.onNodeWithText("Beta").performClick()
        rule.onNodeWithText("Alpha").performClick()
        rule.onNodeWithText("Alpha").performClick()
        rule.runOnIdle { enabled.value = false }
        rule.onNodeWithText("Beta").assertDoesNotExist()
        rule.onNodeWithText("Alpha").assertIsNotEnabled()
        rule.runOnIdle { enabled.value = true }
        rule.onNodeWithText("Beta").assertDoesNotExist()
        rule.runOnIdle { assertEquals(listOf("b", "a"), requests) }
    }

    @Test
    fun languageSelectionAndSaveErrorFollowConfirmedState() {
        val selected = mutableStateOf<String?>(null)
        val error = mutableStateOf<String?>("Save failed")
        val requests = mutableListOf<String?>()
        rule.setContent {
            OzeroTheme {
                LanguageList(listOf(null to "System", "en" to "English"), selected.value, {
                    requests += it
                }, saveError = error.value)
            }
        }
        val system = rule.onNodeWithTag(LanguageScreenTestTags.rowTag(null))
        val english = rule.onNodeWithTag(LanguageScreenTestTags.rowTag("en"))
        system.assertIsSelected()
        english.performClick()
        system.assertIsSelected()
        english.assertIsNotSelected()
        rule.runOnIdle {
            selected.value = "en"
            error.value = null
        }
        english.assertIsSelected()
        rule.onNodeWithText("Save failed").assertDoesNotExist()
        system.performClick()
        rule.runOnIdle {
            selected.value = null
            error.value = "Save failed"
        }
        system.assertIsSelected()
        english.assertIsNotSelected()
        rule.onNodeWithText("Save failed").assertExists()
        rule.runOnIdle { assertEquals(listOf("en", null), requests) }
    }

    @Test
    fun optionalEngineAppearsAndDispatchesItsOwnActionAfterRecomposition() {
        val showMasque = mutableStateOf(false)
        val opened = mutableListOf<String>()
        fun link(name: String) = EngineSettingsLink(name, "summary", onOpen = { opened += name })
        rule.setContent {
            OzeroTheme {
                Column {
                    EngineSettingsList(
                        link("ByeDpi"), link("Urnetwork"), link("Warp"),
                        if (showMasque.value) link("Masque") else null,
                        link("Fptn"), link("Singbox"), link("Opera"), link("GfVpn"),
                    )
                }
            }
        }
        rule.onNodeWithTag("settings_masque_row").assertDoesNotExist()
        rule.onNodeWithTag("settings_warp_row").performClick()
        rule.runOnIdle { showMasque.value = true }
        rule.onNodeWithTag("settings_masque_row").performClick()
        rule.runOnIdle { showMasque.value = false }
        rule.onNodeWithTag("settings_masque_row").assertDoesNotExist()
        rule.runOnIdle { assertEquals(listOf("Warp", "Masque"), opened) }
    }
}
