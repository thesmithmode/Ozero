package ru.ozero.desktop

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class DesktopSingboxDnsSemanticsTest : MainAppContentFixture() {
    @Test
    fun `advanced DNS options expose the saved selection and the next selected choice`() {
        val store = DesktopPreferencesStore()
        store.save(DesktopUserPreferences(languageTag = "ru", dnsPresetId = "quad9"))
        content(SettingsDestination.Singbox) {
            click(onNodeWithTag("singbox_advanced_settings_button"))
            val role = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
            val quad = singboxText("Quad9")
            val google = singboxText("Google")
            quad.assertIsEnabled().assertIsSelected().assert(role)
            google.assertIsNotSelected().assert(role)
            click(google)
            google.assertIsSelected()
            quad.assertIsNotSelected()
            assertEquals("google", store.load().dnsPresetId)
        }
        content(SettingsDestination.Singbox) {
            click(onNodeWithTag("singbox_advanced_settings_button"))
            singboxText("Google").assertIsSelected()
            singboxText("Quad9").assertIsNotSelected()
        }
    }
}
