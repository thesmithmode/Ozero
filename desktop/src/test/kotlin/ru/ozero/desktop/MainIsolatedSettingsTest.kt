package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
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
        app(SettingsDestination.Dns) {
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
        }
    }

}
