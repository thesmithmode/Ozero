package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.UrnetworkDesktopTrafficHistory

@OptIn(ExperimentalTestApi::class)
internal class UrnetworkSharedTrafficNavigationTest : MainAppContentFixture() {
    @Test
    fun `offline shared traffic reads persisted daily history again after returning to the settings screen`() {
        val history = UrnetworkDesktopTrafficHistory()
        val today = LocalDate.now()
        history.record(500, today.minusDays(2))
        history.record(2_548, today.minusDays(1))
        content(configure = { navigationState.openTab(DesktopTab.Settings) }) { state ->
            val entry = "Расшаренный трафик"
            scrollSettingsPageToTarget(state.settingsScrollState, "settings_urnetwork_row")
            click(onNodeWithTag("settings_urnetwork_row"))
            onNodeWithTag("urnetwork_settings").assertExists()
            click(onNode(hasText(entry) and hasClickAction()))
            awaitMessage("Пиковый день: 2 КБ")
            val back = onNode(hasClickAction() and hasAnySibling(hasText(entry)))
            back.assertContentDescriptionEquals("Назад")
            click(back)
            onNodeWithTag("urnetwork_settings").assertExists()
            assertEquals(SettingsDestination.Urnetwork, state.settingsDestination)

            history.record(7_668, today)
            click(onNode(hasText(entry) and hasClickAction()))
            awaitMessage("Пиковый день: 5 КБ")
            onNodeWithText("Пиковый день: 2 КБ").assertDoesNotExist()
            click(back)
            click(onNodeWithTag("urnetwork_back").assertContentDescriptionEquals("Назад"))
            assertNull(state.settingsDestination)
            assertEquals(DesktopTab.Settings, state.selectedTab)
        }
    }
}
