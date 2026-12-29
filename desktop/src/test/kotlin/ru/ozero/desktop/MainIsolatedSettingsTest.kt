package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_SPLIT_TUNNEL_SCROLL_TAG
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class MainIsolatedSettingsTest : MainOrchestrationFixture() {
    @Test
    fun dnsMenuRetainsPreviousSelectionAcrossWriteFailureAndRetry() {
        val store = DesktopPreferencesStore()
        val previous = DesktopUserPreferences(manualEngineId = "FPTN", dnsPresetId = "quad9")
        store.save(previous)
        app {
            click(onNode(hasText("Настройки") and isSelectable()))
            onNodeWithTag("settings_screen").assertExists()
            onNodeWithTag(DesktopSettingsNavTestTags.SCROLL_CONTAINER).performScrollToIndex(4)
            onNodeWithText("DNS для TUN").assertDoesNotExist()
            click(onNodeWithText("Раздельное туннелирование"))
            scrollToTarget(
                renderedState.splitTunnelScrollState,
                DESKTOP_SPLIT_TUNNEL_SCROLL_TAG,
                onNodeWithText("DNS для TUN"),
            )
            click(onNodeWithText("DNS для TUN"))
            fun selectGoogle() {
                onNodeWithText("DNS-сервер").performClick()
                settle()
                onNodeWithTag("desktop-dns-preset-google").performClick()
                settle()
            }
            val error = "Не удалось сохранить DNS-сервер."
            blockWrites(DesktopPaths.current.preferences()) {
                selectGoogle()
                awaitMessage(error)
                onNodeWithText("Google · 8.8.8.8").assertDoesNotExist()
            }
            assertEquals(previous, store.load())
            selectGoogle()
            onNodeWithText(error).assertDoesNotExist()
            assertEquals(previous.copy(dnsPresetId = "google"), store.load())
            click(onNodeWithContentDescription("Назад"))
            onNodeWithText("DNS для TUN").assertExists()
            click(onNodeWithContentDescription("Назад"))
            onNodeWithTag("settings_screen").assertExists()
        }
    }
}
