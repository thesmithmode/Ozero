package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class DesktopSavedPreviewReadRecoveryWitnessTest : MainAppContentFixture() {
    @Test
    fun aReopenedReadableSavedPreviewDoesNotRetainItsEarlierReadFailure() {
        val error = "Не удалось безопасно прочитать сохранённый локальный профиль."
        val saved = SingboxDesktopProfile.parse(
            """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
                "outbounds":[{"type":"shadowsocks",
                "server":"saved.example","server_port":443}]}""",
        )
        val preferences = DesktopUserPreferences(lastEngineId = "warp", languageTag = "ru", autoConnect = false)
        val store = DesktopSingboxProfileStore()
        DesktopPreferencesStore().save(preferences)
        store.save(saved)
        val path = DesktopPaths.current.singboxProfile().toAbsolutePath().normalize()
        assertTrue(path.startsWith(home.toAbsolutePath().normalize()))
        val parked = path.resolveSibling("saved-profile-parked")
        Files.move(path, parked)
        try {
            Files.createDirectory(path)
            content(SettingsDestination.Singbox) { state ->
                openSingboxMore("Локальный профиль")
                singboxText(error).assertIsDisplayed()
                runOnIdle { state.userPreferences = preferences.copy(languageTag = "en") }
                settle()
                singboxText("Could not safely read the saved local profile.").assertIsDisplayed()
                onNodeWithText(error).assertDoesNotExist()
                runOnIdle { state.userPreferences = preferences }
                settle()
                singboxText(error).assertIsDisplayed()
                assertNull(state.profile)
                assertEquals(preferences, state.userPreferences)
                closeSingboxDialog()
                click(onNodeWithTag("singbox_back_button"))
                assertTrue(state.navigationState.settingsDestinationState.value != SettingsDestination.Singbox)

                Files.delete(path)
                Files.move(parked, path)
                assertEquals(saved.sourceJson, store.load()?.sourceJson)
                runOnIdle { state.navigationState.openHomeDestination(SettingsDestination.Singbox) }
                settle()
                openSingboxMore("Локальный профиль")
                awaitMessage("Сохранить выбранный профиль")
                singboxText("Сохранить выбранный профиль").assertIsEnabled()
                assertNull(state.profile)
                assertEquals(preferences, state.userPreferences)
                assertEquals(preferences, DesktopPreferencesStore().load())
                assertEquals(saved.sourceJson, store.load()?.sourceJson)
                onNodeWithText(error).assertDoesNotExist()
            }
        } finally {
            if (Files.exists(parked)) {
                Files.deleteIfExists(path)
                Files.move(parked, path)
            }
        }
    }

    @Test
    fun failedFileImportSurvivesAnUnreadableAndThenReadableSavedPreview() {
        val error = "Не удалось прочитать JSON-файл профиля."
        val saved = SingboxDesktopProfile.parse(
            """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
                "outbounds":[{"type":"shadowsocks",
                "server":"saved.example","server_port":443}]}""",
        )
        val preferences = DesktopUserPreferences(lastEngineId = "warp", languageTag = "ru", autoConnect = false)
        val store = DesktopSingboxProfileStore()
        DesktopPreferencesStore().save(preferences)
        store.save(saved)
        val path = DesktopPaths.current.singboxProfile().toAbsolutePath().normalize()
        assertTrue(path.startsWith(home.toAbsolutePath().normalize()))
        val parked = path.resolveSibling("saved-profile-parked")
        val missing = home.resolve("missing-import.json").toFile()
        try {
            content(
                SettingsDestination.Singbox,
                configure = { ui = ui.copy(chooseSingboxProfileFile = { missing }) },
            ) { state ->
                openSingboxAdd("Загрузить из файла")
                awaitMessage(error)
                assertEquals(error, state.singboxImportError)
                closeSingboxDialog()
                click(onNodeWithTag("singbox_back_button"))
                assertTrue(state.navigationState.settingsDestinationState.value != SettingsDestination.Singbox)

                Files.move(path, parked)
                Files.createDirectory(path)
                runOnIdle { state.navigationState.openHomeDestination(SettingsDestination.Singbox) }
                settle()
                openSingboxMore("Локальный профиль")
                singboxText(error).assertIsDisplayed()
                assertEquals(error, state.singboxImportError)
                closeSingboxDialog()
                click(onNodeWithTag("singbox_back_button"))

                Files.delete(path)
                Files.move(parked, path)
                runOnIdle { state.navigationState.openHomeDestination(SettingsDestination.Singbox) }
                settle()
                openSingboxMore("Локальный профиль")
                awaitMessage("Сохранить выбранный профиль")
                singboxText("Сохранить выбранный профиль").assertIsEnabled()
                singboxText(error).assertIsDisplayed()
                assertEquals(error, state.singboxImportError)
                assertNull(state.profile)
                assertEquals(preferences, state.userPreferences)
                assertEquals(preferences, DesktopPreferencesStore().load())
                assertEquals(saved.sourceJson, store.load()?.sourceJson)
            }
        } finally {
            if (Files.exists(parked)) {
                Files.deleteIfExists(path)
                Files.move(parked, path)
            }
        }
    }
}
