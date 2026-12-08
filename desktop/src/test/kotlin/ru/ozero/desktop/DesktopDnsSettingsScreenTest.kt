package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.DnsPresets

@OptIn(ExperimentalTestApi::class)
class DesktopDnsSettingsScreenTest {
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
        onNodeWithText("Не удалось сохранить DNS-сервер.").assertIsDisplayed()
        onNodeWithText("DNS-сервер").performClick()
        onNodeWithTag("desktop-dns-preset-google").assertIsSelected()
        onNodeWithText(DnsPresets.ALL.first { it.id == "adguard" }.name).performClick()

        assertEquals(listOf("adguard"), selectedPresets)
    }
}
