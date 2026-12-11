package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class DesktopDnsSettingsScreenTest {
    @Test
    fun `preset picker stays reachable when a save error fills a short window`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(320.dp, 120.dp)) {
                DesktopDnsSettingsScreen(
                    settings = DesktopDnsSettings(selectedPresetId = "google", onPresetSelected = {}),
                    preferencesError = "Не удалось сохранить DNS-сервер. ".repeat(10),
                )
            }
        }

        onNodeWithText("DNS-сервер").performScrollTo().assertIsDisplayed().performClick()
        onNodeWithTag("desktop-dns-preset-google").assertIsSelected()
    }

    @Test
    fun `closing the preset picker leaves the current selection unchanged`() = runComposeUiTest {
        val selectedPresets = mutableListOf<String>()
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                DesktopDnsSettingsScreen(
                    settings = DesktopDnsSettings(
                        selectedPresetId = "google",
                        onPresetSelected = selectedPresets::add,
                    ),
                )
            }
        }

        onNodeWithText("DNS-сервер").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithTag("desktop-dns-preset-google").assertIsSelected()
        onNodeWithText("Закрыть").performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithTag("desktop-dns-preset-google").assertDoesNotExist()

        onNodeWithText("DNS-сервер").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithTag("desktop-dns-preset-google").assertIsSelected()
        onNodeWithText("Закрыть").performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithTag("desktop-dns-preset-google").assertDoesNotExist()

        runOnIdle { assertEquals(emptyList<String>(), selectedPresets) }
    }

    @Test
    fun `settings page preserves selected preset exposes save error and forwards selection`() = runComposeUiTest {
        val selectedPresetId = "google"
        val selectedPresets = mutableListOf<String>()

        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                DesktopDnsSettingsScreen(
                    settings = DesktopDnsSettings(
                        selectedPresetId = selectedPresetId,
                        onPresetSelected = selectedPresets::add,
                    ),
                    preferencesError = "Не удалось сохранить DNS-сервер.",
                )
            }
        }

        onNodeWithText("Google · 8.8.8.8").assertIsDisplayed()
        onNodeWithText("Не удалось сохранить DNS-сервер.").assertExists()
        onNodeWithText("DNS-сервер").performClick()
        onNodeWithTag("desktop-dns-preset-google").assertIsSelected()
        onNodeWithTag("desktop-dns-preset-adguard").performClick()

        assertEquals(listOf("adguard"), selectedPresets)
    }
}
